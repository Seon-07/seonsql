package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/** Runs a SELECT with window functions: an inner SELECT without them reads the rows and leaves a column free for each. */
final class WindowSelect {
    private final Statement.SelectStmt stmt;
    private final ExprEvaluator evaluator;
    private final StatementLimit limit;
    private final List<Statement.SelectItem> items;
    /** Every function once, each for the column of its index. */
    private final List<Expr.WindowCall> calls = new ArrayList<>();
    /** Columns of inner: a NULL for each of calls, then what the rest of the SELECT reads. */
    private final List<Statement.SelectItem> inputs = new ArrayList<>();
    /** The select list and ORDER BY in terms of inputs. */
    private final List<Expr> projections = new ArrayList<>();
    private final List<Expr> sortKeys = new ArrayList<>();
    private final Statement.SelectStmt inner;
    private int steps;

    WindowSelect(Statement.SelectStmt stmt, ExprEvaluator evaluator) {
        if (stmt.lockWait().isSkipLocked() || DerivedTable.isSequences(stmt.from(), evaluator.executor().db)) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Window functions are not supported with "
                    + (stmt.lockWait().isSkipLocked() ? "SKIP LOCKED" : "the table sequences"));
        }
        this.stmt = stmt;
        this.evaluator = evaluator;
        this.limit = evaluator.limit();
        this.items = stmt.items().stream().noneMatch(Statement.SelectItem::allColumns) ? stmt.items()
                : QueryExecutor.expandSelectItems(stmt.items(), stmt.from() == null ? new RowContext.SchemaLayout()
                        : DerivedTable.FromItems.of(stmt, evaluator).layout());
        List<Expr> roots = new ArrayList<>(items.stream().map(Statement.SelectItem::expr).toList());
        stmt.orderBy().forEach(item -> roots.add(item.expr()));
        roots.stream().flatMap(root -> windowsIn(root).stream()).distinct().forEach(calls::add);
        calls.forEach(call -> inputs.add(new Statement.SelectItem(new Expr.Literal(Value.NULL), null, false, null)));
        for (int i = 0; i < items.size(); i++) {
            Statement.SelectItem item = items.get(i);
            if (!windowsIn(item.expr()).isEmpty()) {
                projections.add(DerivedTable.replace(item.expr(), this::move));
                continue;
            }
            projections.add(new Expr.BoundColumn(null, inputs.size()));
            // a label made up from the position in the select list has to be kept
            boolean isNamed = item.expr() instanceof Expr.ColumnRef;
            inputs.add(isNamed ? item : new Statement.SelectItem(item.expr(), labelOf(i), false, null));
        }
        for (Statement.OrderByItem item : stmt.orderBy()) {
            Expr key = item.expr();
            boolean isSelected = QueryExecutor.orderByPosition(key) != null || key instanceof Expr.ColumnRef ref && ref.qualifier() == null
                    && IntStream.range(0, items.size()).anyMatch(i -> labelOf(i).equalsIgnoreCase(ref.columnName()));
            sortKeys.add(isSelected ? key : windowsIn(key).isEmpty() ? input(key) : DerivedTable.replace(key, this::move));
        }
        // constants tell no rows apart
        calls.replaceAll(call -> {
            Expr.WindowCall moved = call.map(this::input);
            return new Expr.WindowCall(moved.call(), moved.listOrder(),
                    moved.partitionBy().stream().filter(Expr.BoundColumn.class::isInstance).toList(),
                    moved.orderBy().stream().filter(key -> key.expr() instanceof Expr.BoundColumn).toList(), moved.frame());
        });
        this.inner = new Statement.SelectStmt(false, inputs, stmt.from(), stmt.joins(), stmt.where(),
                stmt.groupBy().stream().map(this::groupKey).toList(), stmt.having(), List.of(), null, null, stmt.forUpdate(), stmt.lockWait());
    }

    private static List<Expr.WindowCall> windowsIn(Expr expr) {
        List<Expr.WindowCall> found = new ArrayList<>();
        ExprEvaluator.forEachNode(expr, e -> {
            if (e instanceof Expr.WindowCall w) {
                found.add(w);
            }
        });
        return found;
    }

    private String labelOf(int item) {
        String alias = items.get(item).alias();
        return alias != null ? alias : QueryExecutor.inferLabel(items.get(item).expr(), item);
    }

    /** @return the column of a part that only inner can evaluate; the rest stays, as CASE may leave out what would fail */
    private Expr move(Expr e) {
        if (e instanceof Expr.WindowCall w) {
            return new Expr.BoundColumn(null, calls.indexOf(w));
        }
        boolean isRead = e instanceof Expr.ColumnRef || e instanceof Expr.BoundColumn || e instanceof Expr.OrderedCall
                || e instanceof Expr.NextValueExpr || e instanceof Expr.FunctionCall f && f.isAggregate() || ExprEvaluator.subqueryOf(e) != null;
        return isRead ? input(e) : e;
    }

    /** @return the column that has the value of expr, or expr itself when it is a constant */
    private Expr input(Expr expr) {
        if (expr instanceof Expr.Literal || expr instanceof Expr.Parameter) {
            return expr;
        }
        int slot = calls.size();
        while (slot < inputs.size() && !inputs.get(slot).expr().equals(expr)) {
            slot++;
        }
        if (slot == inputs.size()) {
            inputs.add(new Statement.SelectItem(expr, null, false, null));
        }
        return new Expr.BoundColumn(null, slot);
    }

    private Expr groupKey(Expr key) {
        Long position = QueryExecutor.orderByPosition(key);
        if (position == null) {
            return key;
        }
        if (position < 1 || position > items.size()) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, "GROUP BY position " + position + " is not in select list");
        }
        if (!(projections.get((int) (position - 1)) instanceof Expr.BoundColumn c) || c.slot() < calls.size()) {
            throw new SeonSqlException(SqlState.GROUPING_ERROR, "GROUP BY position " + position + " refers to a window function");
        }
        return new Expr.Literal(Value.ofInt(c.slot() + 1));
    }

    Statement.SelectStmt inner() {
        return inner;
    }

    List<Expr.WindowCall> calls() {
        return calls;
    }

    /** @param isExistsOnly the caller only tests for emptiness */
    QueryResult execute(Transaction tx, boolean isExistsOnly) {
        boolean isAnyRowEnough = isExistsOnly && stmt.limit() == null && stmt.offset() == null;
        QueryResult read = evaluator.runDerived(inner, evaluator.scope(), isAnyRowEnough, false);
        List<Value[]> rows = read.getRows();
        long maxBytes = QueryExecutor.JoinOutput.maxBytes();
        if (rows.size() > maxBytes / QueryExecutor.JoinOutput.rowBytes(inputs.size())) {
            throw new SeonSqlException(SqlState.OUT_OF_MEMORY, "Rows of a window function are larger than the limit of "
                    + (maxBytes >> 20) + " MB; narrow the conditions or raise -Dseonsql.maxJoinMb");
        }
        compute(rows);

        QueryExecutor executor = evaluator.executor();
        RowContext.SchemaLayout untyped = new RowContext.SchemaLayout();
        read.getColumns().forEach(column -> untyped.addDerivedColumn(null, "", column.type(), true));
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        for (int i = 0; i < inputs.size(); i++) {
            DataType type = i < calls.size() ? executor.inferExprType(calls.get(i), untyped) : read.getColumns().get(i).type();
            layout.addDerivedColumn(null, "", type, true);
        }
        List<QueryResult.ResultColumn> columns = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            Expr projection = projections.get(i);
            columns.add(projection instanceof Expr.BoundColumn c && c.slot() >= calls.size() ? read.getColumns().get(c.slot())
                    : new QueryResult.ResultColumn("", labelOf(i), labelOf(i), executor.inferExprType(projection, layout), true));
        }
        List<RowContext> contexts = new ArrayList<>(rows.size());
        for (Value[] row : rows) {
            contexts.add(new RowContext(layout, row, evaluator.scope()));
        }
        List<Statement.SelectItem> selected = projections.stream().map(p -> new Statement.SelectItem(p, null, false, null)).toList();
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        return executor.finishProjected(stmt, columns, QueryExecutor.project(selected, layout, contexts, evaluator, tx),
                sortKeys.stream().map(binder::bind).toList(), evaluator, tx);
    }

    private void compute(List<Value[]> rows) {
        Map<List<Expr>, Collection<List<Value[]>>> partitionings = new HashMap<>();
        boolean[] isDone = new boolean[calls.size()];
        for (int i = 0; i < isDone.length; i++) {
            if (isDone[i]) {
                continue;
            }
            Expr.WindowCall window = calls.get(i);
            int[] sameWindow = IntStream.range(i, isDone.length).filter(k -> calls.get(k).partitionBy().equals(window.partitionBy())
                    && calls.get(k).orderBy().equals(window.orderBy())).toArray();
            for (List<Value[]> partition : partitionings.computeIfAbsent(window.partitionBy(), by -> partition(rows, by))) {
                Partition sorted = new Partition(partition, window.orderBy());
                for (int k : sameWindow) {
                    fill(calls.get(k), k, sorted);
                }
            }
            for (int k : sameWindow) {
                isDone[k] = true;
            }
        }
    }

    private Collection<List<Value[]>> partition(List<Value[]> rows, List<Expr> by) {
        if (by.isEmpty()) {
            return List.of(rows);
        }
        Map<Object, List<Value[]>> partitions = new HashMap<>();
        for (Value[] row : rows) {
            limit.checkAt(++steps);
            Object key = valueOf(by.get(0), row);
            if (by.size() > 1) {
                Value[] values = new Value[by.size()];
                Arrays.setAll(values, i -> valueOf(by.get(i), row));
                key = Arrays.asList(values);
            }
            partitions.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        return partitions.values();
    }

    private Value valueOf(Expr input, Value[] row) {
        return input instanceof Expr.BoundColumn c ? row[c.slot()] : evaluator.eval(input, null);
    }

    /** The rows of one partition in the order of one window. */
    private final class Partition {
        private final Value[][] rows;
        /** For each row the first of the rows that tie with it, and the end of them. */
        private final int[] tieStarts;
        private final int[] tieEnds;

        private Partition(List<Value[]> unsorted, List<Statement.OrderByItem> orderBy) {
            this.rows = unsorted.toArray(new Value[0][]);
            this.tieStarts = new int[rows.length];
            this.tieEnds = new int[rows.length];
            int[] slots = orderBy.stream().mapToInt(key -> ((Expr.BoundColumn) key.expr()).slot()).toArray();
            Comparator<Value[]> order = (a, b) -> {
                for (int i = 0; i < slots.length; i++) {
                    int compared = Aggregation.compareKey(a[slots[i]], b[slots[i]], orderBy.get(i));
                    if (compared != 0) {
                        return compared;
                    }
                }
                return 0;
            };
            if (slots.length > 0) {
                limit.check();
                Arrays.sort(rows, order);
                limit.check();
            }
            for (int start = 0, end; start < rows.length; start = end) {
                end = slots.length == 0 ? rows.length : start + 1;
                while (end < rows.length && order.compare(rows[start], rows[end]) == 0) {
                    end++;
                }
                Arrays.fill(tieStarts, start, end, start);
                Arrays.fill(tieEnds, start, end, end);
            }
        }

        private int frameStart(Expr.Frame frame, int row) {
            int side = frame.start().side();
            return side == -2 ? 0 : side != 0 ? clamp(row + side * distance(frame.start(), row)) : frame.isRows() ? row : tieStarts[row];
        }

        private int frameEnd(Expr.Frame frame, int row) {
            int side = frame.end().side();
            return side == 2 ? rows.length : side != 0 ? clamp(row + 1 + side * distance(frame.end(), row))
                    : frame.isRows() ? row + 1 : tieEnds[row];
        }

        private long distance(Expr.FrameBound bound, int row) {
            return Math.min(rows.length, number(bound.offset(), rows[row], 0));
        }

        private int clamp(long index) {
            return (int) Math.max(0, Math.min(rows.length, index));
        }
    }

    /** @throws SeonSqlException HY024 for NULL and for a number below least */
    private long number(Expr input, Value[] row, int least) {
        Value v = valueOf(input, row);
        long number = v.isNull() ? -1 : Value.coerce(v, DataType.BIGINT).asLong();
        if (number < least) {
            throw new SeonSqlException(SqlState.INVALID_ARGUMENT,
                    "Not a valid number of rows for a window function: " + (v.isNull() ? "NULL" : v.asString()));
        }
        return number;
    }

    /** Computes call for every row of partition. */
    private void fill(Expr.WindowCall call, int slot, Partition partition) {
        Value[][] rows = partition.rows;
        List<Expr> args = call.call().args();
        String name = call.call().name();
        if (call.call().isAggregate()) {
            aggregate(call, slot, partition);
            return;
        }
        long groups = 0;
        for (int i = 0; i < rows.length; i++) {
            limit.checkAt(++steps);
            Value[] row = rows[i];
            int tieStart = partition.tieStarts[i];
            row[slot] = switch (name) {
                case "ROW_NUMBER" -> Value.ofBigInt(i + 1);
                case "RANK" -> Value.ofBigInt(tieStart + 1);
                case "DENSE_RANK" -> Value.ofBigInt(tieStart == i ? ++groups : groups);
                case "PERCENT_RANK" -> Value.ofDouble(rows.length == 1 ? 0 : tieStart / (rows.length - 1.0));
                case "CUME_DIST" -> Value.ofDouble(partition.tieEnds[i] / (double) rows.length);
                case "NTILE" -> {
                    long tiles = number(args.get(0), row, 1);
                    long size = rows.length / tiles;
                    // the first tiles take one of the rows that are left over
                    long inLarger = rows.length % tiles * (size + 1);
                    yield Value.ofBigInt(1 + (i < inLarger ? i / (size + 1) : rows.length % tiles + (i - inLarger) / size));
                }
                case "LAG", "LEAD" -> {
                    long distance = args.size() == 1 ? 1 : number(args.get(1), row, 0);
                    long other = "LAG".equals(name) ? i - distance : i + distance;
                    if (other >= 0 && other < rows.length) {
                        yield valueOf(args.get(0), rows[(int) other]);
                    }
                    Value missing = args.size() < 3 ? Value.NULL : valueOf(args.get(2), row);
                    DataType type = valueOf(args.get(0), row).getType();
                    yield type == null || missing.isNull() ? missing : Value.coerce(missing, type);
                }
                default -> {
                    int start = partition.frameStart(call.frame(), i);
                    int end = partition.frameEnd(call.frame(), i);
                    long chosen = "FIRST_VALUE".equals(name) ? start : "LAST_VALUE".equals(name) ? end - 1L
                            : start + number(args.get(1), row, 1) - 1;
                    yield chosen >= start && chosen < end ? valueOf(args.get(0), rows[(int) chosen]) : Value.NULL;
                }
            };
        }
    }

    /** A frame that only grows from one row to the next adds the new rows; any other one starts again. */
    private void aggregate(Expr.WindowCall window, int slot, Partition partition) {
        Value[][] rows = partition.rows;
        Expr.FunctionCall call = window.call();
        boolean isFromEnd = window.frame().end().side() == 2 && window.frame().start().side() != -2;
        Accumulator running = null;
        Value result = null;
        int from = 0;
        int to = 0;
        for (int k = 0; k < rows.length; k++) {
            limit.checkAt(++steps);
            int i = isFromEnd ? rows.length - 1 - k : k;
            int start = partition.frameStart(window.frame(), i);
            int end = Math.max(start, partition.frameEnd(window.frame(), i));
            if (call.star()) {
                rows[i][slot] = Value.ofBigInt(end - start);
                continue;
            }
            if (result == null || start != from || end != to) {
                if ("LISTAGG".equals(call.name())) {
                    from = start;
                    to = end;
                    result = list(window, rows, start, end);
                } else {
                    if (running == null || (isFromEnd ? start > from : start != from || end < to)) {
                        running = Accumulator.of(call.name(), call.distinct());
                        from = isFromEnd ? end : start;
                        to = from;
                    }
                    while (to < end) {
                        limit.checkAt(++steps);
                        running.add(valueOf(call.args().get(0), rows[to++]));
                    }
                    while (from > start) {
                        limit.checkAt(++steps);
                        running.add(valueOf(call.args().get(0), rows[--from]));
                    }
                    result = running.result();
                }
            }
            rows[i][slot] = result;
        }
    }

    private Value list(Expr.WindowCall window, Value[][] rows, int start, int end) {
        Expr.FunctionCall call = window.call();
        Set<Value> seen = new HashSet<>();
        List<Value[]> entries = new ArrayList<>();
        for (int i = start; i < end; i++) {
            limit.checkAt(++steps);
            Value v = valueOf(call.args().get(0), rows[i]);
            if (v.isNull() || call.distinct() && !seen.add(v)) {
                continue;
            }
            Value[] entry = new Value[1 + window.listOrder().size()];
            entry[0] = v;
            for (int k = 1; k < entry.length; k++) {
                entry[k] = valueOf(window.listOrder().get(k - 1).expr(), rows[i]);
            }
            entries.add(entry);
        }
        return entries.isEmpty() ? Value.NULL : Aggregation.join(entries, call.distinct() && window.listOrder().isEmpty(),
                window.listOrder(), valueOf(call.args().get(1), rows[start]));
    }
}
