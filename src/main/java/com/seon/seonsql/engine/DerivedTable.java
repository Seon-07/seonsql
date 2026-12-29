package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** What FROM reads instead of a table. Its columns are known before its rows, so conditions on them can move into it. */
final class DerivedTable {
    /**
     * @param type null when there are only NULL literals
     * @param isExact false when values may have another type of the same kind, as INT in a DECIMAL column
     */
    record Column(String name, DataType type, boolean nullable, boolean isExact) {
    }

    /**
     * A condition that the reader of a derived table checks itself, so the rows that fail it need not be read.
     * @param expr has each column of the derived table as a BoundColumn of its place there
     * @param needsIndex true when only an index makes it cheaper than reading the rows once and keeping them
     * @param isJoinKey true when it is made from the rows to join, which a later run of the statement may not have
     */
    record Condition(Expr expr, boolean needsIndex, boolean isJoinKey) {
    }

    /**
     * @param isAnyRowEnough the reader only asks whether there is a row
     * @param lockWait to lock the rows with, null to only read them
     */
    record Request(List<Condition> conditions, boolean isAnyRowEnough, Statement.LockWait lockWait) {
        Request withConditions(List<Condition> others) {
            return new Request(others, isAnyRowEnough, lockWait);
        }
    }

    /** @param isReusable true when the next enclosing row gets the same rows */
    private record Rows(List<Value[]> values, boolean isReusable) {
    }

    private record Narrowed(Statement.SelectStmt select, boolean hasJoinKey) {
    }

    /**
     * Tables and derived tables of one SELECT, joined ones included.
     * @param tables null where there is a derived table, and the other way round
     * @param ends slot behind the last column of each
     */
    record FromItems(RowContext.SchemaLayout layout, TableMetadata[] tables, DerivedTable[] derived, int[] ends) {
        static FromItems of(Statement.SelectStmt select, ExprEvaluator evaluator) {
            int count = select.joins().size() + 1;
            FromItems items = new FromItems(new RowContext.SchemaLayout(), new TableMetadata[count], new DerivedTable[count], new int[count]);
            for (int i = 0; i < count; i++) {
                Statement.TableRef ref = refOf(select, i);
                TableMetadata temporary = ref.source() == null ? evaluator.executor().db.tempTables.find(ref.tableName()) : null;
                if (temporary != null) {
                    items.derived[i] = new DerivedTable(temporary);
                } else if (ref.source() == null) {
                    evaluator.lockForReading(ref.tableName());
                    items.tables[i] = evaluator.executor().db.getCatalog().getTable(ref.tableName());
                } else {
                    items.derived[i] = DerivedTable.of(ref.source(), evaluator);
                }
                items.addTo(items.layout, ref, i);
                items.ends[i] = items.layout.size();
            }
            return items;
        }

        static Statement.TableRef refOf(Statement.SelectStmt select, int item) {
            return item == 0 ? select.from() : select.joins().get(item - 1).table();
        }

        int startOf(int item) {
            return item == 0 ? 0 : ends[item - 1];
        }

        void addTo(RowContext.SchemaLayout target, Statement.TableRef ref, int item) {
            TableMetadata table = derived[item] == null ? tables[item] : derived[item].temporary;
            if (table != null) {
                target.addTable(table, ref.alias(), ref.hasRowId() && derived[item] == null);
                return;
            }
            List<Column> columns = derived[item].columns;
            List<String> names = ref.columnAliases().isEmpty() ? columns.stream().map(Column::name).toList() : ref.columnAliases();
            if (names.size() != columns.size()) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, "Derived table " + ref.alias() + " has " + columns.size()
                        + " columns, not " + names.size());
            }
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < names.size(); i++) {
                // the SELECT * around a UNION has no alias, and needs no names
                if (ref.alias() != null && !seen.add(names.get(i).toLowerCase())) {
                    throw new SeonSqlException(SqlState.DUPLICATE_COLUMN, "Derived table " + ref.alias() + " has two columns " + names.get(i));
                }
                DataType type = columns.get(i).type();
                target.addDerivedColumn(ref.alias(), names.get(i), type == null ? DataType.VARCHAR : type, columns.get(i).nullable());
            }
        }
    }

    /** Null for a global temporary table. */
    private final Statement.QuerySource source;
    private final TableMetadata temporary;
    private final List<Column> columns = new ArrayList<>();
    /** Of a set operation. */
    private final List<DerivedTable> inputs = new ArrayList<>();
    /** Of a SELECT, one for each column. */
    private List<Statement.SelectItem> items = List.of();
    private FromItems from;
    /** False when conditions have to stay outside of a SELECT, as they would change what it counts. */
    private boolean isNarrowable;
    private List<Value[]> kept;

    private DerivedTable(Statement.QuerySource source) {
        this.source = source;
        this.temporary = null;
    }

    private DerivedTable(TableMetadata temporary) {
        this.source = null;
        this.temporary = temporary;
        temporary.getColumns().forEach(c -> columns.add(new Column(c.getName(), c.getType(), c.isNullable(), true)));
    }

    /** @throws SeonSqlException 42000 when the numbers of columns do not match */
    static DerivedTable of(Statement.QuerySource source, ExprEvaluator evaluator) {
        DerivedTable known = evaluator.cache().derivedTable(source);
        if (known != null) {
            return known;
        }
        DerivedTable table = new DerivedTable(source);
        switch (source) {
            case Statement.SelectStmt select -> table.describe(select, evaluator);
            case Statement.SetOperation operation -> table.describe(operation, evaluator);
            case Statement.RowValues values -> table.describe(values, evaluator);
        }
        evaluator.cache().keep(source, table);
        return table;
    }

    private void describe(Statement.SelectStmt select, ExprEvaluator evaluator) {
        QueryExecutor executor = evaluator.executor();
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        if (isSequences(select.from(), executor.db)) {
            executor.executeVirtualSequencesQuery().getColumns()
                    .forEach(c -> columns.add(new Column(c.label(), c.type(), c.nullable(), true)));
            return;
        }
        if (select.from() != null) {
            from = FromItems.of(select, evaluator);
            layout = from.layout();
        }
        items = QueryExecutor.expandSelectItems(select.items(), layout);
        for (int i = 0; i < items.size(); i++) {
            Expr expr = items.get(i).expr();
            int slot = expr instanceof Expr.BoundColumn c ? c.slot()
                    : expr instanceof Expr.ColumnRef ref ? layout.tryResolve(ref.qualifier(), ref.columnName()) : -1;
            String alias = items.get(i).alias();
            if (slot >= 0) {
                RowContext.ColumnSlot column = layout.getSlots().get(slot);
                DerivedTable nested = from.derived()[itemOf(slot)];
                Column known = nested == null ? null : nested.columns.get(slot - from.startOf(itemOf(slot)));
                columns.add(new Column(alias != null ? alias : column.columnName(), known == null ? column.type() : known.type(),
                        column.nullable(), known == null || known.isExact()));
            } else {
                columns.add(new Column(alias != null ? alias : QueryExecutor.inferLabel(expr, i), typeOf(expr, layout, evaluator), true, false));
            }
        }
        isNarrowable = from != null && !select.hasWindow() && !QueryExecutor.hasAggregate(select) && !select.distinct() && select.limit() == null
                && select.offset() == null && !select.forUpdate() && !ExprEvaluator.containsNextValue(select);
    }

    private void describe(Statement.SetOperation operation, ExprEvaluator evaluator) {
        for (Statement.QuerySource input : operation.inputs()) {
            DerivedTable table = of(input, evaluator);
            inputs.add(table);
            if (columns.isEmpty()) {
                table.columns.forEach(c -> columns.add(new Column(c.name(), c.type(), c.nullable(), true)));
                continue;
            }
            if (table.columns.size() != columns.size()) {
                throw new SeonSqlException(SqlState.SYNTAX_ERROR, operation.operator().name().replace('_', ' ') + " of "
                        + columns.size() + " and " + table.columns.size() + " columns");
            }
            for (int i = 0; i < columns.size(); i++) {
                Column a = columns.get(i);
                Column b = table.columns.get(i);
                columns.set(i, new Column(a.name(), commonType(a.type(), b.type()), a.nullable() || b.nullable(), true));
            }
        }
    }

    private void describe(Statement.RowValues values, ExprEvaluator evaluator) {
        RowContext.SchemaLayout noColumns = new RowContext.SchemaLayout();
        for (int i = 0; i < values.rows().get(0).size(); i++) {
            DataType type = null;
            for (List<Expr> row : values.rows()) {
                type = commonType(type, typeOf(row.get(i), noColumns, evaluator));
            }
            columns.add(new Column("C" + (i + 1), type, true, true));
        }
    }

    private static DataType commonType(DataType a, DataType b) {
        return a == null ? b : b == null ? a : ScalarFunctions.commonType(a, b);
    }

    /** @return null for a NULL literal */
    private static DataType typeOf(Expr expr, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        // what QueryExecutor.inferExprType cannot see becomes a constant of its type
        Expr known = replace(expr, e -> switch (e) {
            case Expr.Parameter p -> {
                try {
                    yield new Expr.Literal(evaluator.eval(p, null));
                } catch (SeonSqlException notSet) {
                    yield p;
                }
            }
            case Expr.ColumnRef ref when layout.tryResolve(ref.qualifier(), ref.columnName()) < 0 -> {
                DataType type = evaluator.scope() == null ? null : evaluator.scope().typeOf(ref.qualifier(), ref.columnName());
                if (type == null) {
                    layout.resolve(ref.qualifier(), ref.columnName());
                }
                yield constantOf(type);
            }
            case Expr.ScalarSubquery sub -> constantOf(of(sub.subquery(), evaluator.within(layout)).columns.get(0).type());
            default -> e;
        });
        return known instanceof Expr.Literal lit && lit.value().isNull() ? null : evaluator.executor().inferExprType(known, layout);
    }

    private static Expr constantOf(DataType type) {
        Expr.Literal none = new Expr.Literal(Value.NULL);
        return type == null ? none : new Expr.CastExpr(none, type, 0, 0, 0);
    }

    /** @param by returns its argument to look into it, anything else to take its place */
    static Expr replace(Expr expr, UnaryOperator<Expr> by) {
        Expr replaced = expr == null ? null : by.apply(expr);
        if (replaced != expr) {
            return replaced;
        }
        return switch (expr) {
            case Expr.Binary b -> new Expr.Binary(b.op(), replace(b.left(), by), replace(b.right(), by));
            case Expr.Unary u -> new Expr.Unary(u.op(), replace(u.expr(), by));
            case Expr.CastExpr c -> new Expr.CastExpr(replace(c.expr(), by), c.targetType(), c.length(), c.precision(), c.scale());
            case Expr.IsNull n -> new Expr.IsNull(replace(n.expr(), by), n.negated());
            case Expr.IsTruth t -> new Expr.IsTruth(replace(t.expr(), by), t.truthValue(), t.negated());
            case Expr.InList in -> new Expr.InList(replace(in.expr(), by), replaceAll(in.values(), by), in.negated());
            case Expr.Between b -> new Expr.Between(replace(b.expr(), by), replace(b.low(), by), replace(b.high(), by), b.negated());
            case Expr.Like l ->
                    new Expr.Like(replace(l.expr(), by), replace(l.pattern(), by), replace(l.escape(), by), l.negated(), l.caseInsensitive());
            case Expr.FunctionCall f -> new Expr.FunctionCall(f.name(), replaceAll(f.args(), by), f.distinct(), f.star());
            // its arguments are to be bound again
            case Expr.BoundCall c -> replace(c.call(), by);
            case Expr.CaseExpr c -> new Expr.CaseExpr(replace(c.operand(), by), c.whenClauses().stream()
                    .map(w -> new Expr.WhenClause(replace(w.condition(), by), replace(w.result(), by))).toList(), replace(c.elseExpr(), by));
            case Expr.WindowCall w -> w.map(e -> replace(e, by));
            case null, default -> expr;
        };
    }

    private static List<Expr> replaceAll(List<Expr> exprs, UnaryOperator<Expr> by) {
        return exprs.stream().map(e -> replace(e, by)).toList();
    }

    static boolean isSequences(Statement.TableRef ref, SeonDatabase db) {
        return ref != null && ref.source() == null && "sequences".equalsIgnoreCase(ref.tableName()) && !db.getCatalog().hasTable(ref.tableName());
    }

    /** @return null for a global temporary table */
    Statement.QuerySource source() {
        return source;
    }

    List<Column> columns() {
        return columns;
    }

    List<DerivedTable> inputs() {
        return inputs;
    }

    private int itemOf(int slot) {
        int item = 0;
        while (from.ends()[item] <= slot) {
            item++;
        }
        return item;
    }

    /** @return true when "column = value" finds the rows of at least one SELECT by an index */
    boolean isIndexed(int column) {
        if (source instanceof Statement.SetOperation) {
            return inputs.stream().anyMatch(input -> input.columns.get(column).type() == columns.get(column).type() && input.isIndexed(column));
        }
        if (!isNarrowable || !((Statement.SelectStmt) source).orderBy().isEmpty()
                || !(items.get(column).expr() instanceof Expr.ColumnRef ref)) {
            return false;
        }
        int slot = from.layout().tryResolve(ref.qualifier(), ref.columnName());
        if (slot < 0 || slot >= from.ends()[0] || from.layout().isRowId(slot)) {
            return false;
        }
        TableMetadata table = from.tables()[0];
        return table == null ? from.derived()[0].isIndexed(slot) : table.getPrimaryKeyColumns().stream().findFirst()
                .filter(ref.columnName()::equalsIgnoreCase).isPresent() || table.getColumns().get(slot).isUnique()
                || table.getIndexes().stream().anyMatch(index -> index.getColumns().get(0).equalsIgnoreCase(ref.columnName()));
    }

    /** @return about how many rows the first tables of the SELECTs have, 0 for those without an index */
    long countRows(QueryExecutor executor) {
        if (source instanceof Statement.SetOperation) {
            return inputs.stream().mapToLong(input -> input.countRows(executor)).sum();
        }
        return from == null ? 0 : from.derived()[0] != null ? from.derived()[0].countRows(executor)
                : Math.max(0, executor.indexPlanner.countEntries(from.tables()[0]));
    }

    /** @return rows that the caller may keep but not change, in an order that conditions do not change */
    List<Value[]> read(Request request, ExprEvaluator evaluator) {
        return readRows(request, evaluator).values();
    }

    private Rows readRows(Request request, ExprEvaluator evaluator) {
        if (kept != null) {
            return new Rows(kept, true);
        }
        Rows rows = switch (source) {
            case null -> new Rows(TempTables.read(temporary, request.conditions(), evaluator), false);
            case Statement.SelectStmt select -> readSelect(select, request, evaluator);
            case Statement.SetOperation operation -> combine(operation.operator(), request, evaluator);
            case Statement.RowValues values -> new Rows(evaluate(values, evaluator), false);
        };
        if (rows.isReusable() && evaluator.scope() != null && !request.isAnyRowEnough()) {
            kept = rows.values();
        }
        return rows;
    }

    private Rows readSelect(Statement.SelectStmt select, Request request, ExprEvaluator evaluator) {
        Narrowed narrowed = narrow(select, request.conditions(), evaluator);
        if (narrowed == null) {
            return new Rows(List.of(), request.conditions().stream().noneMatch(Condition::needsIndex));
        }
        Statement.SelectStmt run = request.lockWait() == null ? narrowed.select() : narrowed.select().withForUpdate(request.lockWait());
        RowContext boundary = evaluator.scope() == null ? null : RowContext.boundary(evaluator.scope());
        QueryResult result = evaluator.runDerived(run, boundary, request.isAnyRowEnough(), narrowed.hasJoinKey());
        boolean isReusable = boundary != null && !boundary.wasOuterAccessed() && !narrowed.hasJoinKey()
                && !ExprEvaluator.containsNextValue(select);
        return new Rows(converted(result.getRows(), columns, false), isReusable);
    }

    /** @return the SELECT to run for conditions, or null when one of them holds for no row */
    Statement.SelectStmt narrowed(List<Condition> conditions, ExprEvaluator evaluator) {
        Narrowed narrowed = narrow((Statement.SelectStmt) source, conditions, evaluator);
        return narrowed == null ? null : narrowed.select();
    }

    private Narrowed narrow(Statement.SelectStmt select, List<Condition> conditions, ExprEvaluator evaluator) {
        Expr where = select.where();
        boolean hasJoinKey = false;
        for (Condition condition : conditions) {
            Expr inner = innerOf(condition, evaluator);
            if (inner == null) {
                continue;
            }
            boolean[] hasColumn = {false};
            ExprEvaluator.forEachNode(inner, e -> hasColumn[0] |= e instanceof Expr.ColumnRef || e instanceof Expr.BoundColumn c && c.slot() >= 0);
            if (hasColumn[0]) {
                where = QueryExecutor.and(where, inner);
                hasJoinKey |= condition.isJoinKey();
            } else if (!evaluator.evalBoolean(inner, null)) {
                return null;
            }
        }
        return new Narrowed(where == select.where() ? select : select.withWhere(where), hasJoinKey);
    }

    /** @return condition on the columns this SELECT reads, or null when it cannot or should not move into its WHERE */
    private Expr innerOf(Condition condition, ExprEvaluator evaluator) {
        if (!isNarrowable || condition.needsIndex() && !isLookup(condition.expr())) {
            return null;
        }
        ErrorFreeCheck check = new ErrorFreeCheck(from.layout(), from.layout().size(), evaluator);
        boolean[] isMovable = {true};
        Expr inner = replace(condition.expr(), e -> {
            if (!(e instanceof Expr.BoundColumn column) || column.slot() < 0) {
                return e;
            }
            Expr item = items.get(column.slot()).expr();
            DataType type = columns.get(column.slot()).type();
            isMovable[0] &= type == null || check.typeOf(item) == type;
            return item;
        });
        return isMovable[0] ? inner : null;
    }

    private boolean isLookup(Expr condition) {
        Expr side = condition instanceof Expr.InList in && !in.negated() ? in.expr()
                : !(condition instanceof Expr.Binary b) || !"=".equals(b.op()) ? null
                : b.left() instanceof Expr.BoundColumn c && c.slot() >= 0 ? c : b.right();
        return side instanceof Expr.BoundColumn c && c.slot() >= 0
                && (items.get(c.slot()).expr() instanceof Expr.Literal lit && lit.value().isNull() || isIndexed(c.slot()));
    }

    /** @return those of conditions on this set operation that mean the same on input */
    List<Condition> conditionsFor(DerivedTable input, List<Condition> conditions) {
        boolean isDistinct = ((Statement.SetOperation) source).operator() != Statement.SetOperator.UNION_ALL;
        List<Condition> found = new ArrayList<>(conditions.size());
        for (Condition condition : conditions) {
            boolean[] isSame = {true};
            boolean[] isText = {false};
            boolean[] hasScale = {false};
            ExprEvaluator.forEachNode(condition.expr(), e -> {
                isText[0] |= e instanceof Expr.Like || e instanceof Expr.FunctionCall || e instanceof Expr.Binary b && "||".equals(b.op());
                if (e instanceof Expr.BoundColumn c && c.slot() >= 0) {
                    DataType type = input.columns.get(c.slot()).type();
                    isSame[0] &= type == null || type == columns.get(c.slot()).type();
                    hasScale[0] |= type == DataType.DECIMAL || type == DataType.DOUBLE;
                }
            });
            // 1.0 and 1.00 are one row of a UNION, and only the first of them may decide about its text
            if (isSame[0] && !(isDistinct && isText[0] && hasScale[0])) {
                found.add(condition);
            }
        }
        return found;
    }

    /** @return true when the rows are rows of tables, and every condition can choose them there */
    boolean isLockable(List<Condition> conditions, Statement.LockWait wait, ExprEvaluator evaluator) {
        if (temporary != null) {
            // no other transaction sees its rows
            return true;
        }
        if (source instanceof Statement.SetOperation operation) {
            return operation.operator() == Statement.SetOperator.UNION_ALL && inputs.stream().allMatch(input -> {
                List<Condition> moved = conditionsFor(input, conditions);
                return moved.size() == conditions.size() && input.isLockable(moved, wait, evaluator);
            });
        }
        return isNarrowable && !((Statement.SelectStmt) source).hasDerivedTable()
                && (!wait.isSkipLocked() || ((Statement.SelectStmt) source).joins().isEmpty())
                && conditions.stream().allMatch(condition -> innerOf(condition, evaluator) != null);
    }

    private Rows combine(Statement.SetOperator operator, Request request, ExprEvaluator evaluator) {
        boolean isUnion = operator == Statement.SetOperator.UNION || operator == Statement.SetOperator.UNION_ALL;
        long maxBytes = QueryExecutor.JoinOutput.maxBytes();
        long maxRows = maxBytes / QueryExecutor.JoinOutput.rowBytes(columns.size());
        TempTables.Budget budget = evaluator.budget(columns.size());
        List<Value[]> combined = new ArrayList<>();
        Set<List<Value>> seen = new HashSet<>();
        boolean isReusable = true;
        int checked = 0;
        for (int i = 0; i < inputs.size(); i++) {
            DerivedTable input = inputs.get(i);
            Request part = new Request(conditionsFor(input, request.conditions()), isUnion && request.isAnyRowEnough(), request.lockWait());
            Rows rows = input.readRows(part, evaluator);
            isReusable &= rows.isReusable();
            List<Value[]> values = input.converted(rows.values(), columns, true);
            if (operator == Statement.SetOperator.UNION_ALL) {
                if (budget != null) {
                    values.forEach(budget::add);
                }
                combined.addAll(values);
            } else if (operator == Statement.SetOperator.UNION || i == 0) {
                for (Value[] row : values) {
                    evaluator.limit().checkAt(++checked);
                    if (seen.add(Arrays.asList(row))) {
                        if (budget != null) {
                            budget.add(row);
                        }
                        combined.add(row);
                    }
                }
            } else {
                Set<List<Value>> others = new HashSet<>();
                for (Value[] row : values) {
                    evaluator.limit().checkAt(++checked);
                    others.add(Arrays.asList(row));
                }
                combined.removeIf(row -> others.contains(Arrays.asList(row)) != (operator == Statement.SetOperator.INTERSECT));
            }
            if (combined.size() > maxRows) {
                throw new SeonSqlException(SqlState.OUT_OF_MEMORY, "UNION result is larger than the limit of " + (maxBytes >> 20)
                        + " MB; narrow the conditions or raise -Dseonsql.maxJoinMb");
            }
            if (part.isAnyRowEnough() && !combined.isEmpty()) {
                break;
            }
        }
        return new Rows(combined, isReusable);
    }

    private List<Value[]> evaluate(Statement.RowValues values, ExprEvaluator evaluator) {
        List<Value[]> rows = new ArrayList<>(values.rows().size());
        for (List<Expr> exprs : values.rows()) {
            evaluator.limit().checkAt(rows.size());
            Value[] row = new Value[exprs.size()];
            for (int i = 0; i < row.length; i++) {
                Value v = evaluator.eval(exprs.get(i), null);
                row[i] = v.isNull() || v.getType() == columns.get(i).type() ? v : Value.coerce(v, columns.get(i).type());
            }
            rows.add(row);
        }
        return rows;
    }

    /** @param isExact false to leave numbers of another type as they are */
    private List<Value[]> converted(List<Value[]> rows, List<Column> target, boolean isExact) {
        int[] open = new int[columns.size()];
        int count = 0;
        for (int i = 0; i < open.length; i++) {
            Column column = columns.get(i);
            if (column.type() != null && (!column.isExact() || column.type() != target.get(i).type())) {
                open[count++] = i;
            }
        }
        if (count == 0) {
            return rows;
        }
        List<Value[]> converted = new ArrayList<>(rows.size());
        for (Value[] row : rows) {
            Value[] out = row;
            for (int i = 0; i < count; i++) {
                Value v = row[open[i]];
                DataType type = target.get(open[i]).type();
                if (!v.isNull() && v.getType() != type && (isExact || !Value.sameFamily(v.getType(), type))) {
                    out = out == row ? row.clone() : out;
                    out[open[i]] = Value.coerce(v, type);
                }
            }
            converted.add(out);
        }
        return converted;
    }
}
