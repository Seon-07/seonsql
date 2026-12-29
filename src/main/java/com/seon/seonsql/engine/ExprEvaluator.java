package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ExprEvaluator {
    private final QueryExecutor executor;
    private final Transaction tx;
    private final List<Value> params;
    /** Boundary to the enclosing query's row when this evaluator runs a subquery; null at the top level. */
    private final RowContext scope;
    private final StatementCache subqueryCache;
    /** Correlated subquery results of this evaluator keyed by the outer values the runs read. */
    private final IdentityHashMap<Statement.SelectStmt, CorrelatedMemo> correlatedMemos = new IdentityHashMap<>();
    /** Columns of enclosing queries that were read; their rows stay the same as long as this evaluator is used. */
    private final IdentityHashMap<Expr.ColumnRef, Value> outerValues = new IdentityHashMap<>();
    private static final int MAX_MEMO_ENTRIES = 4096;
    /** Result rows all correlated memos of one statement may hold; larger results are recomputed instead. */
    static final long MAX_MEMO_ROWS = 100_000;
    /** Fewer rows of an IN subquery are compared one by one. */
    private static final int MIN_HASHED_ROWS = 8;
    /** Hashing a row takes about as long as comparing it so many times. */
    private static final int SEARCHES_BEFORE_HASH = 8;
    private static final int LIKE_ANY_ONE = -1;
    private static final int LIKE_ANY_MANY = -2;

    private final Map<LikeKey, int[]> likeCache = new HashMap<>();
    /** Group being aggregated; null outside evalAggregateExpr and while evaluating an aggregate's argument. */
    private Aggregation.Group aggregatedGroup;
    /** COUNT(*) of the whole table when it was read without the rows, else -1. */
    private int tableRowCount = -1;
    private boolean isHeapOrdered;

    private record LikeKey(String pattern, Character escape, boolean caseInsensitive) {
    }

    /** Subquery state shared by every evaluator of one top-level statement. */
    static final class StatementCache {
        static final long NO_LIMIT = Long.MAX_VALUE;
        private final IdentityHashMap<Statement.SelectStmt, QueryResult> uncorrelated;
        /** Null until the statement has a derived table. */
        private IdentityHashMap<Statement.QuerySource, DerivedTable> derivedTables;
        /** Null until the statement searches a large result of an uncorrelated IN subquery. */
        private IdentityHashMap<Statement.SelectStmt, InSet> inSets;
        private long memoRows;
        /** Memory that each list of rows may take when they go into a temporary table, else NO_LIMIT. */
        private final long maxListBytes;

        StatementCache() {
            this(NO_LIMIT);
        }

        StatementCache(long maxListBytes) {
            this(new IdentityHashMap<>(), maxListBytes);
        }

        private StatementCache(IdentityHashMap<Statement.SelectStmt, QueryResult> uncorrelated, long maxListBytes) {
            this.uncorrelated = uncorrelated;
            this.maxListBytes = maxListBytes;
        }

        DerivedTable derivedTable(Statement.QuerySource source) {
            return derivedTables == null ? null : derivedTables.get(source);
        }

        void keep(Statement.QuerySource source, DerivedTable table) {
            derivedTables = derivedTables == null ? new IdentityHashMap<>() : derivedTables;
            derivedTables.put(source, table);
        }

        /**
         * @param width number of columns IN compares
         * @return the rows of sub by value, null while comparing them one by one is as good or the only right way
         */
        private InSet inSet(Statement.SelectStmt sub, List<Value[]> rows, int width) {
            if (rows.size() < MIN_HASHED_ROWS) {
                return null;
            }
            InSet set = inSets == null ? null : inSets.get(sub);
            if (set == null) {
                if (!uncorrelated.containsKey(sub)) {
                    return null;
                }
                set = new InSet();
                inSets = inSets == null ? new IdentityHashMap<>() : inSets;
                inSets.put(sub, set);
            }
            if (++set.searches == SEARCHES_BEFORE_HASH) {
                set.fill(rows, width);
            }
            return set.types == null ? null : set;
        }
    }

    /** Rows of an uncorrelated IN subquery in a hash set, where equals finds just what compareTo finds. */
    static final class InSet {
        private int searches;
        /** One of the kind that all values of a column have; null while there is no set. */
        private DataType[] types;
        private Set<Object> values;
        private boolean hasNull;

        private void fill(List<Value[]> rows, int width) {
            DataType[] found = new DataType[width];
            Set<Object> keys = new HashSet<>(rows.size() * 2);
            for (Value[] row : rows) {
                if (width == 1 && row[0].isNull()) {
                    hasNull = true;
                    continue;
                }
                for (int i = 0; i < width; i++) {
                    found[i] = found[i] == null ? row[i].getType() : found[i];
                    if (!isHashable(row[i], found[i])) {
                        return;
                    }
                }
                keys.add(width == 1 ? row[0] : Arrays.asList(row));
            }
            values = keys;
            types = found;
        }

        /** @return false for NULL and for an infinite DOUBLE, which equals every DECIMAL too large for a DOUBLE */
        static boolean isHashable(Value v, DataType type) {
            return !v.isNull() && Value.sameFamily(v.getType(), type) && (v.getType() != DataType.DOUBLE || Double.isFinite(v.asDouble()));
        }

        /**
         * @param wanted in which a text becomes the bytes it is equal to when the rows have BINARY values
         * @return true when contains tells whether one of the rows is equal to wanted
         */
        private boolean covers(Value... wanted) {
            for (int i = 0; i < wanted.length; i++) {
                if (types[i] == DataType.BINARY) {
                    wanted[i] = wanted[i].textAsBytes();
                }
                if (!isHashable(wanted[i], types[i])) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Top-level evaluator; one instance per statement, so its subquery cache is statement-scoped. */
    public ExprEvaluator(QueryExecutor executor, Transaction tx, List<Value> params) {
        this(executor, tx, params, null, new StatementCache());
    }

    ExprEvaluator(
            QueryExecutor executor,
            Transaction tx,
            List<Value> params,
            RowContext scope,
            StatementCache subqueryCache
    ) {
        this.executor = executor;
        this.tx = tx;
        this.params = params;
        this.scope = scope;
        this.subqueryCache = subqueryCache;
    }

    RowContext scope() {
        return scope;
    }

    StatementCache cache() {
        return subqueryCache;
    }

    /** @return the limit for a list of rows that wide, null unless the statement fills a temporary table */
    TempTables.Budget budget(int width) {
        long maxBytes = subqueryCache.maxListBytes;
        return maxBytes == StatementCache.NO_LIMIT ? null : new TempTables.Budget(maxBytes, width);
    }

    /** @return the limit for rows read from a table, null also when no column in columns holds text or bytes */
    TempTables.Budget budget(RowContext.SchemaLayout layout, BitSet columns) {
        if (subqueryCache.maxListBytes != StatementCache.NO_LIMIT) {
            for (int i = columns.nextSetBit(0); i >= 0; i = columns.nextSetBit(i + 1)) {
                DataType type = layout.getSlots().get(i).type();
                if (type == DataType.VARCHAR || type == DataType.BINARY) {
                    return budget(layout.size());
                }
            }
        }
        return null;
    }

    /** @return true when an index must not change the order the rows of a table come in */
    boolean isHeapOrdered() {
        return isHeapOrdered;
    }

    void setHeapOrdered(boolean isHeapOrdered) {
        this.isHeapOrdered = isHeapOrdered;
    }

    /** @return null when a statement is only explained */
    Transaction transaction() {
        return tx;
    }

    QueryExecutor executor() {
        return executor;
    }

    void lockForReading(String tableName) {
        if (tx != null) {
            executor.db.acquireStatementReadLock(tx, tableName);
        }
    }

    /** @return an evaluator for the subqueries of a row of layout, to look at their columns only */
    ExprEvaluator within(RowContext.SchemaLayout layout) {
        return new ExprEvaluator(executor, tx, params, new RowContext(layout, new Value[0], scope), subqueryCache);
    }

    /**
     * Runs a SELECT behind FROM.
     * @param boundary the scope it sees, null when there is no enclosing query
     * @param hasJoinKey true when select has conditions of this run alone, so derived tables in it must not keep their rows
     */
    QueryResult runDerived(Statement.SelectStmt select, RowContext boundary, boolean isExistsOnly, boolean hasJoinKey) {
        return executor.executeSelect(select, tx, params, boundary,
                hasJoinKey ? new StatementCache(subqueryCache.uncorrelated, subqueryCache.maxListBytes) : subqueryCache,
                isExistsOnly ? QueryExecutor.Wanted.ANY_ROW : QueryExecutor.Wanted.ALL_IN_HEAP_ORDER);
    }

    /** @return true when ref is not a column of row's own layout but resolves in an enclosing query */
    boolean isOuterReference(Expr.ColumnRef ref, RowContext.SchemaLayout localLayout) {
        return scope != null
                && localLayout.tryResolve(ref.qualifier(), ref.columnName()) < 0
                && scope.canResolve(ref.qualifier(), ref.columnName());
    }

    /**
     * Runs a subquery against the enclosing row (row, or this evaluator's own scope when row is null).
     * The result is reused for the rest of the statement unless the run read an outer column or the
     * subquery calls NEXT VALUE FOR anywhere (sequences advance on every call).
     */
    private QueryResult runSubquery(Statement.SelectStmt sub, RowContext row, boolean isExistsOnly) {
        QueryResult cached = subqueryCache.uncorrelated.get(sub);
        if (cached != null) {
            return cached;
        }
        RowContext outer = row != null ? row : scope;
        CorrelatedMemo memo = correlatedMemos.get(sub);
        List<Object> key = memo == null || outer == null ? null : memo.keyFor(outer);
        QueryResult hit = key == null ? null : memo.results.get(key);
        if (hit != null) {
            return hit;
        }
        RowContext boundary = RowContext.boundary(outer);
        QueryResult result = executor.executeSelect(sub, tx, params, boundary, subqueryCache,
                isExistsOnly ? QueryExecutor.Wanted.ANY_ROW : QueryExecutor.Wanted.ALL);
        if (containsNextValue(sub)) {
            return result;
        }
        if (!boundary.wasOuterAccessed()) {
            subqueryCache.uncorrelated.put(sub, result);
            return result;
        }
        if (memo == null) {
            memo = new CorrelatedMemo(new LinkedHashSet<>(), new HashMap<>());
            correlatedMemos.put(sub, memo);
        }
        if (memo.refs.addAll(boundary.getOuterRefs())) {
            // entries keyed on fewer columns cannot tell rows apart on the new ones
            for (QueryResult dropped : memo.results.values()) {
                subqueryCache.memoRows -= dropped.getRows().size();
            }
            memo.results.clear();
            key = null;
        }
        if (key == null) {
            key = memo.keyFor(outer);
        }
        int rows = result.getRows().size();
        if (memo.results.size() < MAX_MEMO_ENTRIES && subqueryCache.memoRows + rows <= MAX_MEMO_ROWS) {
            memo.results.put(key, result);
            subqueryCache.memoRows += rows;
        }
        return result;
    }

    /**
     * Runs a subquery before a row of the table around it is read.
     * @param layout of that table
     * @return null when the result may differ between its rows, when running it does more than read, or when it fails
     */
    QueryResult runAhead(Statement.SelectStmt sub, RowContext.SchemaLayout layout) {
        if (correlatedMemos.containsKey(sub) || QueryExecutor.needsWriter(sub) || containsNextValue(sub)) {
            return null;
        }
        if (!subqueryCache.uncorrelated.containsKey(sub)) {
            Value[] anyRow = new Value[layout.size()];
            Arrays.fill(anyRow, Value.NULL);
            try {
                runSubquery(sub, new RowContext(layout, anyRow, scope), false);
            } catch (RuntimeException e) {
                // fails again when a row is read, if there is one
                return null;
            }
        }
        return subqueryCache.uncorrelated.get(sub);
    }

    /**
     * Same outer values for every column a run read means the run takes the same path and returns the same rows.
     * @implNote equal values that read differently stay apart: DECIMAL 1.0 and 1.00, DOUBLE 0.0 and -0.0
     */
    private record CorrelatedMemo(Set<List<String>> refs, Map<List<Object>, QueryResult> results) {
        List<Object> keyFor(RowContext outer) {
            List<Object> key = new ArrayList<>(refs.size());
            for (List<String> ref : refs) {
                Value v = outer.get(ref.get(0), ref.get(1));
                key.add(v.isNull() ? null : switch (v.getType()) {
                    case DECIMAL -> v.asBigDecimal();
                    case DOUBLE -> v.asDouble();
                    default -> v;
                });
            }
            return key;
        }
    }

    public Value eval(Expr expr, RowContext row) {
        if (expr instanceof Expr.BoundColumn col) {
            // an empty group has no row, and then the name may only mean an outer column
            return row == null ? eval(col.ref(), null) : col.slot() >= 0 ? row.getAt(col.slot())
                    : outerValues.computeIfAbsent(col.ref(), ref -> scope.get(ref.qualifier(), ref.columnName()));
        }
        if (expr instanceof Expr.Literal lit) {
            return lit.value();
        }
        if (expr instanceof Expr.Parameter p) {
            int idx = p.index() - 1;
            if (idx < 0 || idx >= params.size()) {
                throw new SeonSqlException(SqlState.INVALID_COLUMN_INDEX, "Missing parameter at index " + p.index());
            }
            return params.get(idx);
        }
        if (expr instanceof Expr.ColumnRef ref) {
            // no row: FROM-less select, VALUES, LIMIT/OFFSET, probe constant, or an empty group; only outer columns exist
            RowContext ctx = row != null ? row : scope;
            if (ctx == null) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column referenced without FROM clause: " + ref.columnName());
            }
            return ctx.get(ref.qualifier(), ref.columnName());
        }
        if (expr instanceof Expr.NextValueExpr nv) {
            long val = executor.nextSequenceValue(nv.sequenceName());
            return Value.ofBigInt(val);
        }
        if (expr instanceof Expr.Unary u) {
            Value v = eval(u.expr(), row);
            if ("NOT".equalsIgnoreCase(u.op())) {
                if (v.isNull()) {
                    return Value.NULL;
                }
                return Value.ofBoolean(!v.asBoolean());
            }
            if ("-".equals(u.op())) {
                return Value.negate(v);
            }
            return v;
        }
        if (expr instanceof Expr.Binary b) {
            return evalBinary(b, row);
        }
        if (expr instanceof Expr.IsNull isNull) {
            Value v = eval(isNull.expr(), row);
            boolean result = v.isNull();
            return Value.ofBoolean(isNull.negated() ? !result : result);
        }
        if (expr instanceof Expr.IsTruth truth) {
            Value v = eval(truth.expr(), row);
            if (v.isNull()) {
                return Value.ofBoolean(truth.negated());
            }
            return Value.ofBoolean((v.asBoolean() == truth.truthValue()) ^ truth.negated());
        }
        if (expr instanceof Expr.InList inList) {
            Value left = eval(inList.expr(), row);
            if (left.isNull()) {
                return Value.NULL;
            }
            boolean hasNull = false;
            for (Expr candidate : inList.values()) {
                Value rv = eval(candidate, row);
                if (rv.isNull()) {
                    hasNull = true;
                } else if (left.compareTo(rv) == 0) {
                    return Value.ofBoolean(!inList.negated());
                }
            }
            if (hasNull) {
                return Value.NULL;
            }
            return Value.ofBoolean(inList.negated());
        }
        if (expr instanceof Expr.InSubquery inSub) {
            return evalInSubquery(inSub, row);
        }
        if (expr instanceof Expr.ExistsSubquery ex) {
            QueryResult subResult = runSubquery(ex.subquery(), row, true);
            boolean exists = !subResult.getRows().isEmpty();
            return Value.ofBoolean(ex.negated() ? !exists : exists);
        }
        if (expr instanceof Expr.ScalarSubquery sc) {
            QueryResult subResult = runSubquery(sc.subquery(), row, false);
            if (subResult.getRows().isEmpty()) {
                return Value.NULL;
            }
            return subResult.getRows().get(0)[0];
        }
        if (expr instanceof Expr.Between bet) {
            Value v = eval(bet.expr(), row);
            Value ge = applyBinaryOp(">=", v, eval(bet.low(), row));
            Value le = applyBinaryOp("<=", v, eval(bet.high(), row));
            Value inRange = combineLogical("AND", ge, le);
            if (!bet.negated() || inRange.isNull()) {
                return inRange;
            }
            return Value.ofBoolean(!inRange.asBoolean());
        }
        if (expr instanceof Expr.Like like) {
            Value v = eval(like.expr(), row);
            Value pat = eval(like.pattern(), row);
            if (v.isNull() || pat.isNull()) {
                return Value.NULL;
            }
            Character esc = null;
            if (like.escape() != null) {
                Value ev = eval(like.escape(), row);
                if (!ev.isNull() && !ev.asString().isEmpty()) {
                    esc = ev.asString().charAt(0);
                }
            }
            boolean matched = matchLike(v.asString(), pat.asString(), esc, like.caseInsensitive());
            return Value.ofBoolean(like.negated() ? !matched : matched);
        }
        if (expr instanceof Expr.CastExpr cast) {
            return fitted(Value.coerce(eval(cast.expr(), row), cast.targetType()), cast);
        }
        if (expr instanceof Expr.CaseExpr c) {
            if (c.operand() != null) {
                Value opVal = eval(c.operand(), row);
                for (Expr.WhenClause wc : c.whenClauses()) {
                    Value wVal = eval(wc.condition(), row);
                    if (!opVal.isNull() && !wVal.isNull() && opVal.compareTo(wVal) == 0) {
                        return eval(wc.result(), row);
                    }
                }
            } else {
                for (Expr.WhenClause wc : c.whenClauses()) {
                    if (evalBoolean(wc.condition(), row)) {
                        return eval(wc.result(), row);
                    }
                }
            }
            return c.elseExpr() != null ? eval(c.elseExpr(), row) : Value.NULL;
        }
        if (expr instanceof Expr.BoundCall bound) {
            return evalScalarCall(bound, row);
        }
        if (expr instanceof Expr.FunctionCall fn) {
            if ("COALESCE".equals(fn.name()) && !fn.args().isEmpty()) {
                for (Expr arg : fn.args()) {
                    Value v = eval(arg, row);
                    if (!v.isNull()) {
                        return v;
                    }
                }
                return Value.NULL;
            }
            return fn.isAggregate() ? evalAggregateCall(fn, List.of()) : evalScalarCall(ScalarFunctions.bind(fn), row);
        }
        if (expr instanceof Expr.OrderedCall ordered) {
            return evalAggregateCall(ordered.call(), ordered.orderBy());
        }
        if (expr instanceof Expr.Quantified q) {
            return evalQuantified(q, row);
        }
        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unsupported expression: " + expr);
    }

    /**
     * Gives a converted value the length or scale of the CAST; what is too long is cut off, unlike in store assignment.
     * @implNote not part of eval, because its loop gets slower the larger eval is
     */
    private static Value fitted(Value v, Expr.CastExpr cast) {
        if (v.isNull()) {
            return v;
        }
        if (cast.targetType() == DataType.VARCHAR && cast.length() > 0) {
            String s = v.asString();
            boolean tooLong = s.length() > cast.length() && s.codePointCount(0, s.length()) > cast.length();
            return tooLong ? Value.ofVarchar(s.substring(0, s.offsetByCodePoints(0, cast.length()))) : v;
        }
        if (cast.targetType() == DataType.BINARY && cast.length() > 0) {
            byte[] bytes = v.asBytes();
            return bytes.length > cast.length() ? Value.ofOwnBytes(Arrays.copyOf(bytes, cast.length())) : v;
        }
        if (cast.targetType() == DataType.DECIMAL && cast.precision() > 0) {
            BigDecimal scaled = Value.rounded(v.asBigDecimal(), cast.scale());
            if (scaled.precision() - scaled.scale() > cast.precision() - cast.scale()) {
                throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE,
                        "Value out of range for DECIMAL(" + cast.precision() + "," + cast.scale() + ")");
            }
            return Value.ofDecimal(scaled);
        }
        return cast.targetType() == DataType.TIME ? v.roundedTime(cast.scale()) : v;
    }

    /** @implNote not part of eval, because its loop gets slower the larger eval is */
    private Value evalInSubquery(Expr.InSubquery inSub, RowContext row) {
        if (inSub.expr() instanceof Expr.Row items) {
            return evalRowInSubquery(items, inSub, row);
        }
        Value left = eval(inSub.expr(), row);
        QueryResult subResult = runSubquery(inSub.subquery(), row, false);
        // x IN (empty set) is FALSE even for a NULL x
        if (subResult.getRows().isEmpty()) {
            return Value.ofBoolean(inSub.negated());
        }
        if (left.isNull()) {
            return Value.NULL;
        }
        InSet set = subqueryCache.inSet(inSub.subquery(), subResult.getRows(), 1);
        Value[] wanted = set == null ? null : new Value[] {left};
        if (set != null && set.covers(wanted)) {
            boolean isFound = set.values.contains(wanted[0]);
            return !isFound && set.hasNull ? Value.NULL : Value.ofBoolean(isFound != inSub.negated());
        }
        boolean hasNull = false;
        for (Value[] subRow : subResult.getRows()) {
            Value rv = subRow[0];
            if (rv.isNull()) {
                hasNull = true;
            } else if (left.compareTo(rv) == 0) {
                return Value.ofBoolean(!inSub.negated());
            }
        }
        if (hasNull) {
            return Value.NULL;
        }
        return Value.ofBoolean(inSub.negated());
    }

    private Value evalQuantified(Expr.Quantified q, RowContext row) {
        Value left = eval(q.expr(), row);
        boolean isUnknown = false;
        for (Value[] subRow : runSubquery(q.subquery(), row, false).getRows()) {
            Value v = applyBinaryOp(q.op(), left, subRow[0]);
            if (v.isNull()) {
                isUnknown = true;
            } else if (v.asBoolean() != q.isAll()) {
                return v;
            }
        }
        return isUnknown ? Value.NULL : Value.ofBoolean(q.isAll());
    }

    private Value evalRowInSubquery(Expr.Row items, Expr.InSubquery in, RowContext row) {
        Value[] wanted = new Value[items.items().size()];
        for (int i = 0; i < wanted.length; i++) {
            wanted[i] = eval(items.items().get(i), row);
        }
        QueryResult found = runSubquery(in.subquery(), row, false);
        // the parser cannot count the columns of SELECT *
        if (found.getColumns().size() != wanted.length) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR,
                    "Subquery returns " + found.getColumns().size() + " columns, not " + wanted.length);
        }
        InSet set = subqueryCache.inSet(in.subquery(), found.getRows(), wanted.length);
        if (set != null && set.covers(wanted)) {
            return Value.ofBoolean(set.values.contains(Arrays.asList(wanted)) != in.negated());
        }
        boolean isUnknown = false;
        for (Value[] subRow : found.getRows()) {
            boolean hasNull = false;
            boolean isDifferent = false;
            for (int i = 0; i < wanted.length && !isDifferent; i++) {
                if (wanted[i].isNull() || subRow[i].isNull()) {
                    hasNull = true;
                } else {
                    isDifferent = wanted[i].compareTo(subRow[i]) != 0;
                }
            }
            if (!isDifferent && !hasNull) {
                return Value.ofBoolean(!in.negated());
            }
            isUnknown |= !isDifferent;
        }
        return isUnknown ? Value.NULL : Value.ofBoolean(in.negated());
    }

    public boolean evalBoolean(Expr expr, RowContext row) {
        if (expr == null) {
            return true;
        }
        Value v = eval(expr, row);
        return !v.isNull() && v.asBoolean();
    }

    /** Makes every COUNT(*) of this evaluator return count, whatever rows it is given. */
    void setTableRowCount(int count) {
        this.tableRowCount = count;
    }

    /** @param expr one of the expressions of the Aggregation that group belongs to */
    Value evalAggregateExpr(Expr expr, Aggregation.Group group) {
        Aggregation.Group saved = aggregatedGroup;
        aggregatedGroup = group;
        try {
            return eval(expr, group.first());
        } finally {
            aggregatedGroup = saved;
        }
    }

    private Value evalAggregateCall(Expr.FunctionCall fn, List<Statement.OrderByItem> orderBy) {
        Aggregation.Group group = aggregatedGroup;
        if (group == null) {
            throw new SeonSqlException(SqlState.GROUPING_ERROR, "Aggregate function " + fn.name() + " is not allowed here");
        }
        if (tableRowCount >= 0 && fn.star() && "COUNT".equals(fn.name())) {
            return Value.ofBigInt(tableRowCount);
        }
        aggregatedGroup = null;
        try {
            return group.valueOf(fn, orderBy);
        } finally {
            aggregatedGroup = group;
        }
    }

    /** Visits expr and its sub-expressions in pre-order; subquery bodies are not entered. */
    public static void forEachNode(Expr expr, java.util.function.Consumer<Expr> visitor) {
        if (expr == null) {
            return;
        }
        visitor.accept(expr);
        if (expr instanceof Expr.ColumnRef || expr instanceof Expr.BoundColumn || expr instanceof Expr.Literal) {
            return;
        }
        switch (expr) {
            case Expr.Binary b -> {
                forEachNode(b.left(), visitor);
                forEachNode(b.right(), visitor);
            }
            case Expr.Unary u -> forEachNode(u.expr(), visitor);
            case Expr.IsNull n -> forEachNode(n.expr(), visitor);
            case Expr.IsTruth t -> forEachNode(t.expr(), visitor);
            case Expr.InList in -> {
                forEachNode(in.expr(), visitor);
                in.values().forEach(v -> forEachNode(v, visitor));
            }
            case Expr.InSubquery in -> forEachNode(in.expr(), visitor);
            case Expr.Between b -> {
                forEachNode(b.expr(), visitor);
                forEachNode(b.low(), visitor);
                forEachNode(b.high(), visitor);
            }
            case Expr.Like l -> {
                forEachNode(l.expr(), visitor);
                forEachNode(l.pattern(), visitor);
                forEachNode(l.escape(), visitor);
            }
            case Expr.FunctionCall f -> f.args().forEach(a -> forEachNode(a, visitor));
            case Expr.CastExpr c -> forEachNode(c.expr(), visitor);
            case Expr.CaseExpr c -> {
                forEachNode(c.operand(), visitor);
                for (Expr.WhenClause wc : c.whenClauses()) {
                    forEachNode(wc.condition(), visitor);
                    forEachNode(wc.result(), visitor);
                }
                forEachNode(c.elseExpr(), visitor);
            }
            case Expr.BoundCall b -> forEachNode(b.call(), visitor);
            case Expr.OrderedCall o -> {
                forEachNode(o.call(), visitor);
                o.orderBy().forEach(item -> forEachNode(item.expr(), visitor));
            }
            // its call is no aggregate of the SELECT
            case Expr.WindowCall w -> w.inputs().forEach(e -> forEachNode(e, visitor));
            case Expr.Quantified q -> forEachNode(q.expr(), visitor);
            case Expr.Row r -> r.items().forEach(item -> forEachNode(item, visitor));
            case Expr.ExistsSubquery e -> {
            }
            case Expr.ScalarSubquery e -> {
            }
            case Expr.Parameter p -> {
            }
            case Expr.NextValueExpr n -> {
            }
            case Expr.DefaultExpr d -> {
            }
            case Expr.ColumnRef c -> {
            }
            case Expr.BoundColumn c -> {
            }
            case Expr.Literal l -> {
            }
        }
    }

    /** @return the subquery that expr itself runs, which forEachNode does not enter, or null */
    static Statement.SelectStmt subqueryOf(Expr expr) {
        return expr instanceof Expr.InSubquery in ? in.subquery()
                : expr instanceof Expr.ExistsSubquery ex ? ex.subquery()
                : expr instanceof Expr.ScalarSubquery sc ? sc.subquery()
                : expr instanceof Expr.Quantified q ? q.subquery() : null;
    }

    /** @return the expressions of s that see its rows, null elements included; LIMIT and OFFSET do not */
    static List<Expr> rowExpressions(Statement.SelectStmt s) {
        List<Expr> roots = new java.util.ArrayList<>();
        s.items().forEach(item -> roots.add(item.expr()));
        s.joins().forEach(join -> roots.add(join.onCondition()));
        roots.add(s.where());
        if (s.groupBy() != null) {
            roots.addAll(s.groupBy());
        }
        roots.add(s.having());
        if (s.orderBy() != null) {
            s.orderBy().forEach(o -> roots.add(o.expr()));
        }
        return roots;
    }

    /** @return true when s or any subquery nested in it calls NEXT VALUE FOR */
    static boolean containsNextValue(Statement.SelectStmt s) {
        if (containsNextValue(s.limit()) || containsNextValue(s.offset())
                || rowExpressions(s).stream().anyMatch(ExprEvaluator::containsNextValue)) {
            return true;
        }
        return s.hasDerivedTable() && (callsNextValue(s.from().source())
                || s.joins().stream().anyMatch(join -> callsNextValue(join.table().source())));
    }

    /** Same as containsNextValue for what a derived table reads; null is a table. */
    static boolean callsNextValue(Statement.QuerySource source) {
        return switch (source) {
            case null -> false;
            case Statement.SelectStmt s -> containsNextValue(s);
            case Statement.SetOperation o -> o.inputs().stream().anyMatch(ExprEvaluator::callsNextValue);
            case Statement.RowValues v -> v.rows().stream().anyMatch(row -> row.stream().anyMatch(ExprEvaluator::containsNextValue));
        };
    }

    /** @return true when expr, which may be null, or any subquery nested in it calls NEXT VALUE FOR */
    static boolean containsNextValue(Expr expr) {
        boolean[] found = {false};
        forEachNode(expr, e -> {
            Statement.SelectStmt nested = subqueryOf(e);
            if (e instanceof Expr.NextValueExpr || (nested != null && containsNextValue(nested))) {
                found[0] = true;
            }
        });
        return found[0];
    }

    public static List<Expr.ColumnRef> collectColumnRefs(Expr expr) {
        List<Expr.ColumnRef> refs = new java.util.ArrayList<>();
        forEachNode(expr, e -> {
            if (e instanceof Expr.ColumnRef ref) {
                refs.add(ref);
            }
        });
        return refs;
    }

    /** @throws SeonSqlException 0A000 when a CHECK uses a subquery, aggregate, parameter, DEFAULT or NEXT VALUE FOR */
    public static void validateCheckExpression(Expr expr) {
        forEachNode(expr, e -> {
            boolean forbidden = subqueryOf(e) != null || e instanceof Expr.Parameter || e instanceof Expr.NextValueExpr
                    || e instanceof Expr.DefaultExpr || (e instanceof Expr.FunctionCall f && f.isAggregate());
            if (forbidden) {
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Not allowed in a CHECK constraint: " + e);
            }
        });
    }

    public static boolean containsAggregate(Expr expr) {
        if (expr == null) {
            return false;
        }
        if (expr instanceof Expr.FunctionCall fn) {
            if (fn.isAggregate()) {
                return true;
            }
            // no iterator: runs for each SELECT CURRENT_TIMESTAMP
            for (int i = 0; i < fn.args().size(); i++) {
                if (containsAggregate(fn.args().get(i))) {
                    return true;
                }
            }
            return false;
        }
        if (expr instanceof Expr.Binary b) {
            return containsAggregate(b.left()) || containsAggregate(b.right());
        }
        if (expr instanceof Expr.Unary u) {
            return containsAggregate(u.expr());
        }
        if (expr instanceof Expr.CastExpr c) {
            return containsAggregate(c.expr());
        }
        if (expr instanceof Expr.IsNull n) {
            return containsAggregate(n.expr());
        }
        if (expr instanceof Expr.IsTruth t) {
            return containsAggregate(t.expr());
        }
        if (expr instanceof Expr.Between b) {
            return containsAggregate(b.expr()) || containsAggregate(b.low()) || containsAggregate(b.high());
        }
        if (expr instanceof Expr.InList in) {
            return containsAggregate(in.expr()) || in.values().stream().anyMatch(ExprEvaluator::containsAggregate);
        }
        if (expr instanceof Expr.Like l) {
            return containsAggregate(l.expr()) || containsAggregate(l.pattern()) || containsAggregate(l.escape());
        }
        if (expr instanceof Expr.InSubquery in) {
            return containsAggregate(in.expr());
        }
        if (expr instanceof Expr.CaseExpr c) {
            if (containsAggregate(c.operand()) || containsAggregate(c.elseExpr())) {
                return true;
            }
            for (Expr.WhenClause wc : c.whenClauses()) {
                if (containsAggregate(wc.condition()) || containsAggregate(wc.result())) {
                    return true;
                }
            }
            return false;
        }
        if (expr instanceof Expr.BoundCall b) {
            return containsAggregate(b.call());
        }
        if (expr instanceof Expr.Quantified q) {
            return containsAggregate(q.expr());
        }
        if (expr instanceof Expr.Row r) {
            return r.items().stream().anyMatch(ExprEvaluator::containsAggregate);
        }
        if (expr instanceof Expr.WindowCall w) {
            return w.inputs().stream().anyMatch(ExprEvaluator::containsAggregate);
        }
        return expr instanceof Expr.OrderedCall;
    }

    StatementLimit limit() {
        return tx == null ? StatementLimit.NONE : tx.getLimit();
    }

    private Value evalBinary(Expr.Binary b, RowContext row) {
        String op = b.op();
        Value left = eval(b.left(), row);
        if ("AND".equals(op)) {
            return !left.isNull() && !left.asBoolean() ? Value.ofBoolean(false) : combineLogical("AND", left, eval(b.right(), row));
        }
        if ("OR".equals(op)) {
            return !left.isNull() && left.asBoolean() ? Value.ofBoolean(true) : combineLogical("OR", left, eval(b.right(), row));
        }
        return applyBinaryOp(op, left, eval(b.right(), row));
    }

    private Value combineLogical(String op, Value left, Value right) {
        if ("AND".equalsIgnoreCase(op)) {
            if ((!left.isNull() && !left.asBoolean()) || (!right.isNull() && !right.asBoolean())) {
                return Value.ofBoolean(false);
            }
            if (left.isNull() || right.isNull()) {
                return Value.NULL;
            }
            return Value.ofBoolean(true);
        }
        if ((!left.isNull() && left.asBoolean()) || (!right.isNull() && right.asBoolean())) {
            return Value.ofBoolean(true);
        }
        if (left.isNull() || right.isNull()) {
            return Value.NULL;
        }
        return Value.ofBoolean(false);
    }

    private Value applyBinaryOp(String op, Value left, Value right) {
        if ("||".equals(op)) {
            if (left.isNull() || right.isNull()) {
                return Value.NULL;
            }
            return Value.ofVarchar(left.asString() + right.asString());
        }
        if (left.isNull() || right.isNull()) {
            return op.startsWith("IS") ? compareWithNull(op, left, right) : Value.NULL;
        }
        return switch (op) {
            case "=" -> Value.ofBoolean(left.compareTo(right) == 0);
            case "!=", "<>" -> Value.ofBoolean(left.compareTo(right) != 0);
            case "<" -> Value.ofBoolean(left.compareTo(right) < 0);
            case "<=" -> Value.ofBoolean(left.compareTo(right) <= 0);
            case ">" -> Value.ofBoolean(left.compareTo(right) > 0);
            case ">=" -> Value.ofBoolean(left.compareTo(right) >= 0);
            case "+" -> Value.add(left, right);
            case "-" -> Value.subtract(left, right);
            case "*" -> Value.multiply(left, right);
            case "/" -> Value.divide(left, right);
            case "%" -> Value.modulo(left, right);
            default -> {
                if (op.startsWith("IS")) {
                    yield compareWithNull(op, left, right);
                }
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown operator: " + op);
            }
        };
    }

    /** IS [NOT] DISTINCT FROM, where NULL equals NULL and nothing else. */
    private static Value compareWithNull(String op, Value left, Value right) {
        boolean isSame = left.isNull() || right.isNull() ? left.isNull() == right.isNull() : left.compareTo(right) == 0;
        return Value.ofBoolean(isSame == "IS NOT DISTINCT FROM".equals(op));
    }

    private Value evalScalarCall(Expr.BoundCall bound, RowContext row) {
        List<Expr> args = bound.call().args();
        Value[] values = new Value[args.size()];
        boolean hasNull = false;
        for (int i = 0; i < values.length; i++) {
            values[i] = eval(args.get(i), row);
            hasNull |= values[i].isNull();
        }
        return hasNull && bound.isStrict() ? Value.NULL : bound.body().apply(values);
    }

    /**
     * Wildcard match with one backtrack point (the latest %), O(len(text) x len(pattern)) in the worst case.
     * @implNote no regex: java.util.regex backtracks exponentially on patterns like %a%a%a...%b
     */
    private boolean matchLike(String text, String pattern, Character escape, boolean caseInsensitive) {
        LikeKey key = new LikeKey(pattern, escape, caseInsensitive);
        int[] pat = likeCache.get(key);
        if (pat == null) {
            if (likeCache.size() >= 64) {
                likeCache.clear();
            }
            pat = compileLike(pattern, escape);
            likeCache.put(key, pat);
        }
        return matchesCompiled(text, pat, caseInsensitive);
    }

    /** @param pat from {@link #compileLike} */
    static boolean matchesCompiled(String text, int[] pat, boolean caseInsensitive) {
        int t = 0;
        int p = 0;
        int starP = -1;
        int starT = 0;
        while (t < text.length()) {
            if (p < pat.length && pat[p] == LIKE_ANY_MANY) {
                starP = p++;
                if (p == pat.length) {
                    return true;
                }
                starT = t;
                continue;
            }
            int c = text.codePointAt(t);
            boolean same = p < pat.length && (pat[p] == LIKE_ANY_ONE || pat[p] == c || caseInsensitive
                    && (Character.toLowerCase(pat[p]) == Character.toLowerCase(c)
                    || Character.toUpperCase(pat[p]) == Character.toUpperCase(c)));
            if (same) {
                p++;
                t += Character.charCount(c);
            } else if (starP >= 0) {
                p = starP + 1;
                starT += Character.charCount(text.codePointAt(starT));
                t = starT;
            } else {
                return false;
            }
        }
        while (p < pat.length && pat[p] == LIKE_ANY_MANY) {
            p++;
        }
        return p == pat.length;
    }

    /** @return code points, with LIKE_ANY_ONE for _ and LIKE_ANY_MANY for a run of % */
    static int[] compileLike(String pattern, Character escape) {
        int[] cps = pattern.codePoints().toArray();
        int[] out = new int[cps.length];
        int n = 0;
        for (int i = 0; i < cps.length; i++) {
            int c = cps[i];
            if (escape != null && c == escape && i + 1 < cps.length) {
                out[n++] = cps[++i];
            } else if (c == '%') {
                if (n == 0 || out[n - 1] != LIKE_ANY_MANY) {
                    out[n++] = LIKE_ANY_MANY;
                }
            } else if (c == '_') {
                out[n++] = LIKE_ANY_ONE;
            } else {
                out[n++] = c;
            }
        }
        return Arrays.copyOf(out, n);
    }
}
