package com.seon.seonsql.engine;

import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Function;

/** Puts the rows of one SELECT into groups and gives the values of its aggregate functions for each group. */
final class Aggregation {
    private final ExprEvaluator evaluator;
    private final Expr[] keys;
    private final Expr having;
    private final List<Expr> items = new ArrayList<>();
    private final List<Expr> orderBy = new ArrayList<>();
    /** Without COUNT(*), which every group knows, and without two calls of the same function on the same column. */
    private final List<Expr.FunctionCall> calls = new ArrayList<>();
    /** Every call as written, compared by identity; a hash table would cost small statements more than a search. */
    private final List<WrittenCall> writtenCalls = new ArrayList<>();
    private int lastFound;
    private final boolean isAddSafe;
    /** False for LISTAGG and when an argument reads more than its row; then the groups keep their rows until somebody asks. */
    private boolean isAccumulating = true;
    /** In the order of their first rows; the key is a Value, or a list of them for several GROUP BY expressions. */
    private final Map<Object, Group> groups;
    private final Group whole;
    /** One for all rows, since a lambda in add would be an object for each of them. */
    private final Function<Object, Group> newGroup = key -> new Group();
    /** The column that each of calls reads, null when one of them or a key is more than a column. */
    private final int[] arguments;
    private long matches;

    private record WrittenCall(Expr.FunctionCall call, int index) {
    }

    /**
     * @param groupBy expressions behind GROUP BY, with select list positions and aliases replaced
     * @param items the select list without *
     */
    Aggregation(
            Statement.SelectStmt stmt,
            List<Expr> groupBy,
            List<Statement.SelectItem> items,
            RowContext.SchemaLayout layout,
            ExprEvaluator evaluator
    ) {
        this.evaluator = evaluator;
        ColumnBinder binder = new ColumnBinder(layout, evaluator);
        ErrorFreeCheck check = new ErrorFreeCheck(layout, layout.size(), evaluator);
        this.keys = new Expr[groupBy.size()];
        boolean isEveryKeySafe = true;
        for (int i = 0; i < keys.length; i++) {
            isEveryKeySafe &= check.typeOf(groupBy.get(i)) != null;
            keys[i] = binder.bind(groupBy.get(i));
        }
        this.isAddSafe = isEveryKeySafe;
        this.having = plan(stmt.having(), binder);
        for (Statement.SelectItem item : items) {
            this.items.add(plan(item.expr(), binder));
        }
        for (Statement.OrderByItem item : stmt.orderBy()) {
            this.orderBy.add(plan(item.expr(), binder));
        }
        this.groups = keys.length == 0 ? null : new LinkedHashMap<>();
        this.whole = keys.length == 0 ? new Group() : null;
        boolean isDirect = isAccumulating && !layout.endsWithRowId() && (keys.length == 0 || (keys.length == 1 && isColumn(keys[0])));
        int[] slots = new int[isDirect ? calls.size() : 0];
        for (int i = 0; i < slots.length; i++) {
            List<Expr> args = calls.get(i).args();
            isDirect &= args.size() == 1 && isColumn(args.get(0));
            slots[i] = isDirect ? ((Expr.BoundColumn) args.get(0)).slot() : -1;
        }
        this.arguments = isDirect ? slots : null;
    }

    private static boolean isColumn(Expr expr) {
        return expr instanceof Expr.BoundColumn c && c.slot() >= 0;
    }

    /** @return expr bound, with its aggregate calls known to this */
    private Expr plan(Expr expr, ColumnBinder binder) {
        Expr bound = binder.bind(expr);
        ExprEvaluator.forEachNode(bound, node -> {
            if (node instanceof Expr.FunctionCall call && call.isAggregate() && !isCountOfRows(call)) {
                addCall(call);
            }
        });
        return bound;
    }

    private static boolean isCountOfRows(Expr.FunctionCall call) {
        return call.star() && "COUNT".equals(call.name());
    }

    private void addCall(Expr.FunctionCall call) {
        int index = 0;
        while (index < calls.size() && !isSame(calls.get(index), call)) {
            index++;
        }
        if (index == calls.size()) {
            calls.add(call);
            isAccumulating &= !"LISTAGG".equals(call.name()) && !call.args().isEmpty() && readsOnlyItsRow(call.args().get(0));
        }
        writtenCalls.add(new WrittenCall(call, index));
    }

    /** Other arguments count as different, because constants such as 1.0 and 1.00 are equal but give different sums. */
    private static boolean isSame(Expr.FunctionCall a, Expr.FunctionCall b) {
        return a.name().equals(b.name()) && a.distinct() == b.distinct()
                && a.args().size() == 1 && b.args().size() == 1 && a.args().get(0) instanceof Expr.BoundColumn x
                && b.args().get(0) instanceof Expr.BoundColumn y && x.slot() >= 0 && x.slot() == y.slot();
    }

    /** @return the index in calls; every group is asked in about the same order, so a search goes on where it ended */
    private int indexOf(Expr.FunctionCall call) {
        for (int i = 0; i < writtenCalls.size(); i++) {
            if (writtenCalls.get(lastFound).call() == call) {
                return writtenCalls.get(lastFound).index();
            }
            lastFound = lastFound + 1 < writtenCalls.size() ? lastFound + 1 : 0;
        }
        throw new IllegalStateException("Not a call of this SELECT: " + call);
    }

    /** @return false when evaluating expr may wait, time out or move a sequence, so that it must not run unasked */
    private static boolean readsOnlyItsRow(Expr expr) {
        boolean[] isRowOnly = {true};
        ExprEvaluator.forEachNode(expr, node ->
                isRowOnly[0] &= ExprEvaluator.subqueryOf(node) == null && !(node instanceof Expr.NextValueExpr));
        return isRowOnly[0];
    }

    /** @return true when add raises no error, so that it may run while the rows are still being read */
    boolean isAddSafe() {
        return isAddSafe;
    }

    Expr having() {
        return having;
    }

    List<Expr> items() {
        return items;
    }

    List<Expr> orderBy() {
        return orderBy;
    }

    /** @return the groups so far; exactly one without GROUP BY, even when it has no row */
    Collection<Group> groups() {
        return whole != null ? List.of(whole) : groups.values();
    }

    /** @return true when add takes a match, because its key and all arguments are plain columns */
    boolean isDirect() {
        return arguments != null;
    }

    /** Same as add of the row of a match, but without an object for most rows. */
    void add(MatchReader match) {
        if (whole != null) {
            whole.add(match);
        } else if (2L * groups.size() > ++matches) {
            // a group keeps its first row, so while most rows start one they are better read at once
            add(match.row());
        } else {
            groups.computeIfAbsent(match.value(((Expr.BoundColumn) keys[0]).slot()), newGroup).add(match);
        }
    }

    void add(RowContext row) {
        if (whole != null) {
            whole.add(row);
            return;
        }
        Object key;
        if (keys.length == 1) {
            key = evaluator.eval(keys[0], row);
        } else {
            List<Value> values = new ArrayList<>(keys.length);
            for (Expr expr : keys) {
                values.add(evaluator.eval(expr, row));
            }
            key = values;
        }
        groups.computeIfAbsent(key, k -> new Group()).add(row);
    }

    final class Group {
        private RowContext first;
        private long count;
        /** Every row once there are two, unless they are accumulated. */
        private List<RowContext> rows;
        /**
         * For each call its Accumulator, the first error of its argument, or its Value once asked for.
         * Null until the second row or the first question.
         */
        private Object[] results;

        /** @return the row that columns outside of aggregates are read from, or null when the group is empty */
        RowContext first() {
            return first;
        }

        private void add(RowContext row) {
            count++;
            if (count == 1) {
                first = row;
            } else if (!isAccumulating) {
                if (rows == null) {
                    rows = new ArrayList<>();
                    rows.add(first);
                }
                rows.add(row);
            } else if (!calls.isEmpty()) {
                if (results == null) {
                    startResults();
                    accumulate(first);
                }
                accumulate(row);
            }
        }

        private void add(MatchReader match) {
            count++;
            if (count == 1) {
                first = match.row();
                return;
            }
            if (results == null) {
                startResults();
                for (int i = 0; i < arguments.length; i++) {
                    Value v = first.getValues()[arguments[i]];
                    BigDecimal d = v.getType() == DataType.DECIMAL && !v.isNull() ? v.asBigDecimal() : null;
                    if (d != null && d.unscaledValue().bitLength() < 64) {
                        // a sum that starts with the object would need one for every row
                        ((Accumulator) results[i]).addDecimal(d.unscaledValue().longValue(), d.scale());
                    } else {
                        ((Accumulator) results[i]).add(v);
                    }
                }
            }
            for (int i = 0; i < arguments.length; i++) {
                match.addTo((Accumulator) results[i], arguments[i]);
            }
        }

        private void startResults() {
            results = new Object[calls.size()];
            for (int i = 0; i < results.length; i++) {
                results[i] = Accumulator.of(calls.get(i).name(), calls.get(i).distinct());
            }
        }

        private void accumulate(RowContext row) {
            for (int i = 0; i < results.length; i++) {
                if (results[i] instanceof Accumulator accumulator) {
                    try {
                        accumulator.add(evaluator.eval(calls.get(i).args().get(0), row));
                    } catch (RuntimeException e) {
                        // add keeps its own errors, and an error of an argument comes before them even from a later row
                        results[i] = e;
                    }
                }
            }
        }

        /**
         * No row may be added afterwards.
         * @param call from having, items or orderBy
         * @param orderBy order of the rows for LISTAGG, empty for none
         */
        Value valueOf(Expr.FunctionCall call, List<Statement.OrderByItem> orderBy) {
            if (isCountOfRows(call)) {
                return Value.ofBigInt(count);
            }
            int index = indexOf(call);
            if (results == null) {
                results = new Object[calls.size()];
            }
            if (results[index] instanceof Value known) {
                return known;
            }
            if (results[index] instanceof RuntimeException failure) {
                throw failure;
            }
            if ("LISTAGG".equals(call.name())) {
                Value list = listOf(call, orderBy);
                results[index] = list;
                return list;
            }
            Accumulator accumulator = (Accumulator) results[index];
            if (accumulator == null) {
                accumulator = Accumulator.of(call.name(), call.distinct());
                Expr argument = call.args().get(0);
                if (rows != null) {
                    int rowsRead = 0;
                    for (RowContext row : rows) {
                        evaluator.limit().checkAt(++rowsRead);
                        accumulator.add(evaluator.eval(argument, row));
                    }
                } else if (first != null) {
                    accumulator.add(evaluator.eval(argument, first));
                }
            }
            Value value = accumulator.result();
            results[index] = value;
            return value;
        }

        /** Joins the values that are not NULL; DISTINCT keeps the first of equal ones and without an order sorts them. */
        private Value listOf(Expr.FunctionCall call, List<Statement.OrderByItem> orderBy) {
            boolean isSorted = call.distinct() && orderBy.isEmpty();
            Set<Value> seen = call.distinct() ? new HashSet<>() : null;
            List<Value[]> entries = new ArrayList<>();
            int rowsRead = 0;
            for (RowContext row : rows != null ? rows : first != null ? List.of(first) : List.<RowContext>of()) {
                evaluator.limit().checkAt(++rowsRead);
                Value v = evaluator.eval(call.args().get(0), row);
                if (v.isNull() || (seen != null && !seen.add(v))) {
                    continue;
                }
                Value[] entry = new Value[1 + orderBy.size()];
                entry[0] = v;
                for (int i = 1; i < entry.length; i++) {
                    entry[i] = evaluator.eval(orderBy.get(i - 1).expr(), row);
                }
                entries.add(entry);
            }
            if (entries.isEmpty()) {
                return Value.NULL;
            }
            return join(entries, isSorted, orderBy, evaluator.eval(call.args().get(1), first));
        }
    }

    /**
     * @param entries what LISTAGG lists, each value followed by its keys for orderBy
     * @param isSorted true to list the values in their own order
     */
    static Value join(List<Value[]> entries, boolean isSorted, List<Statement.OrderByItem> orderBy, Value separator) {
        entries.sort((a, b) -> isSorted ? a[0].compareTo(b[0]) : compareKeys(a, b, orderBy));
        StringJoiner list = new StringJoiner(separator.isNull() ? "" : separator.asString());
        entries.forEach(entry -> list.add(entry[0].asString()));
        return Value.ofVarchar(list.toString());
    }

    /** @param a a value to list followed by its sort keys */
    private static int compareKeys(Value[] a, Value[] b, List<Statement.OrderByItem> orderBy) {
        for (int i = 1; i < a.length; i++) {
            int order = compareKey(a[i], b[i], orderBy.get(i - 1));
            if (order != 0) {
                return order;
            }
        }
        return 0;
    }

    /** NULL sorts below every other key, as in ORDER BY of a SELECT. */
    static int compareKey(Value a, Value b, Statement.OrderByItem item) {
        if (a.isNull() || b.isNull()) {
            boolean isNullFirst = item.nullsFirst() != null ? item.nullsFirst() : item.ascending();
            return a.isNull() && b.isNull() ? 0 : a.isNull() == isNullFirst ? -1 : 1;
        }
        return item.ascending() ? a.compareTo(b) : b.compareTo(a);
    }
}
