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
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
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
    private static final int MAX_MEMO_ENTRIES = 4096;
    /** Result rows all correlated memos of one statement may hold; larger results are recomputed instead. */
    static final long MAX_MEMO_ROWS = 100_000;
    private static final int LIKE_ANY_ONE = -1;
    private static final int LIKE_ANY_MANY = -2;

    private final Map<LikeKey, int[]> likeCache = new HashMap<>();
    /** Group being aggregated; null outside evalAggregateExpr and while evaluating an aggregate's argument. */
    private AggregateFrame frame;
    /** COUNT(*) of the whole table when it was read without the rows, else -1. */
    private int tableRowCount = -1;

    private record AggregateFrame(List<RowContext> groupRows, IdentityHashMap<Expr.FunctionCall, Value> memo) {
    }

    private record LikeKey(String pattern, Character escape, boolean caseInsensitive) {
    }

    /** Subquery state shared by every evaluator of one top-level statement. */
    static final class StatementCache {
        private final IdentityHashMap<Statement.SelectStmt, QueryResult> uncorrelated = new IdentityHashMap<>();
        private long memoRows;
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
        List<String> key = memo == null || outer == null ? null : memo.keyFor(outer);
        QueryResult hit = key == null ? null : memo.results.get(key);
        if (hit != null) {
            return hit;
        }
        RowContext boundary = RowContext.boundary(outer);
        QueryResult result = executor.executeSelect(sub, tx, params, boundary, subqueryCache, isExistsOnly);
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
     * Same outer values for every column a run read means the run takes the same path and returns the same rows.
     * @implNote key parts are type plus text, so DECIMAL 1.0 and 1.00 stay apart
     */
    private record CorrelatedMemo(Set<List<String>> refs, Map<List<String>, QueryResult> results) {
        List<String> keyFor(RowContext outer) {
            List<String> key = new ArrayList<>(refs.size());
            for (List<String> ref : refs) {
                Value v = outer.get(ref.get(0), ref.get(1));
                key.add(v.isNull() ? null : v.getType() + ":" + v);
            }
            return key;
        }
    }

    public Value eval(Expr expr, RowContext row) {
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
            Value left = eval(inSub.expr(), row);
            QueryResult subResult = runSubquery(inSub.subquery(), row, false);
            // x IN (empty set) is FALSE even for a NULL x
            if (subResult.getRows().isEmpty()) {
                return Value.ofBoolean(inSub.negated());
            }
            if (left.isNull()) {
                return Value.NULL;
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
            Value v = Value.coerce(eval(cast.expr(), row), cast.targetType());
            if (v.isNull()) {
                return v;
            }
            if (cast.targetType() == DataType.VARCHAR && cast.length() > 0) {
                String s = v.asString();
                // CAST truncates silently, unlike store assignment
                boolean tooLong = s.length() > cast.length() && s.codePointCount(0, s.length()) > cast.length();
                return tooLong ? Value.ofVarchar(s.substring(0, s.offsetByCodePoints(0, cast.length()))) : v;
            }
            if (cast.targetType() == DataType.DECIMAL && cast.precision() > 0) {
                BigDecimal scaled = v.asBigDecimal().setScale(cast.scale(), RoundingMode.HALF_UP);
                if (scaled.precision() - scaled.scale() > cast.precision() - cast.scale()) {
                    throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE,
                            "Value out of range for DECIMAL(" + cast.precision() + "," + cast.scale() + ")");
                }
                return Value.ofDecimal(scaled);
            }
            return v;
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
        if (expr instanceof Expr.FunctionCall fn) {
            if (isAggregateFunction(fn.name())) {
                return evalAggregateCall(fn);
            }
            return evalScalarFunction(fn, row);
        }
        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unsupported expression: " + expr);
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

    /** Evaluates expr once for the group; aggregate calls inside it are computed lazily over groupRows. */
    public Value evalAggregateExpr(Expr expr, List<RowContext> groupRows) {
        AggregateFrame saved = frame;
        frame = new AggregateFrame(groupRows, new IdentityHashMap<>());
        try {
            return eval(expr, groupRows.isEmpty() ? null : groupRows.get(0));
        } finally {
            frame = saved;
        }
    }

    private Value evalAggregateCall(Expr.FunctionCall fn) {
        AggregateFrame current = frame;
        if (current == null) {
            throw new SeonSqlException(SqlState.GROUPING_ERROR, "Aggregate function " + fn.name() + " is not allowed here");
        }
        Value memoized = current.memo().get(fn);
        if (memoized != null) {
            return memoized;
        }
        frame = null;
        Value result;
        try {
            result = evalAggregateFunction(fn, current.groupRows());
        } finally {
            frame = current;
        }
        current.memo().put(fn, result);
        return result;
    }

    /** Visits expr and its sub-expressions in pre-order; subquery bodies are not entered. */
    public static void forEachNode(Expr expr, java.util.function.Consumer<Expr> visitor) {
        if (expr == null) {
            return;
        }
        visitor.accept(expr);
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
            default -> {
            }
        }
    }

    /** @return true when s or any subquery nested in it calls NEXT VALUE FOR */
    static boolean containsNextValue(Statement.SelectStmt s) {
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
        roots.add(s.limit());
        roots.add(s.offset());
        return roots.stream().anyMatch(ExprEvaluator::containsNextValue);
    }

    /** @return true when expr, which may be null, or any subquery nested in it calls NEXT VALUE FOR */
    static boolean containsNextValue(Expr expr) {
        boolean[] found = {false};
        forEachNode(expr, e -> {
            Statement.SelectStmt nested = switch (e) {
                case Expr.InSubquery in -> in.subquery();
                case Expr.ExistsSubquery ex -> ex.subquery();
                case Expr.ScalarSubquery sc -> sc.subquery();
                default -> null;
            };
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
            boolean forbidden = switch (e) {
                case Expr.InSubquery in -> true;
                case Expr.ExistsSubquery ex -> true;
                case Expr.ScalarSubquery sc -> true;
                case Expr.Parameter p -> true;
                case Expr.NextValueExpr n -> true;
                case Expr.DefaultExpr d -> true;
                case Expr.FunctionCall f -> isAggregateFunction(f.name());
                default -> false;
            };
            if (forbidden) {
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Not allowed in a CHECK constraint: " + e);
            }
        });
    }

    public static boolean isAggregateFunction(String name) {
        return switch (name.toUpperCase()) {
            case "COUNT", "SUM", "AVG", "MIN", "MAX" -> true;
            default -> false;
        };
    }

    public static boolean containsAggregate(Expr expr) {
        if (expr == null) {
            return false;
        }
        if (expr instanceof Expr.FunctionCall fn) {
            if (isAggregateFunction(fn.name())) {
                return true;
            }
            for (Expr arg : fn.args()) {
                if (containsAggregate(arg)) {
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
        return false;
    }

    StatementLimit limit() {
        return tx == null ? StatementLimit.NONE : tx.getLimit();
    }

    private Value evalAggregateFunction(Expr.FunctionCall fn, List<RowContext> groupRows) {
        String name = fn.name().toUpperCase();
        StatementLimit limit = limit();
        int rowsRead = 0;
        if ("COUNT".equals(name)) {
            if (fn.star()) {
                return Value.ofBigInt(tableRowCount >= 0 ? tableRowCount : groupRows.size());
            }
            Expr arg = fn.args().get(0);
            if (fn.distinct()) {
                Set<Value> seen = new HashSet<>();
                for (RowContext r : groupRows) {
                    limit.checkAt(++rowsRead);
                    Value v = eval(arg, r);
                    if (!v.isNull()) {
                        seen.add(v);
                    }
                }
                return Value.ofBigInt(seen.size());
            }
            long count = 0;
            for (RowContext r : groupRows) {
                limit.checkAt(++rowsRead);
                if (!eval(arg, r).isNull()) {
                    count++;
                }
            }
            return Value.ofBigInt(count);
        }
        Expr arg = fn.args().get(0);
        List<Value> nonNull = new java.util.ArrayList<>(groupRows.size());
        for (RowContext r : groupRows) {
            limit.checkAt(++rowsRead);
            Value v = eval(arg, r);
            if (!v.isNull()) {
                nonNull.add(v);
            }
        }
        java.util.Collection<Value> inputs = fn.distinct() ? new java.util.LinkedHashSet<>(nonNull) : nonNull;
        if ("SUM".equals(name)) {
            Value acc = null;
            for (Value v : inputs) {
                if (acc == null) {
                    acc = v.getType() == DataType.INT ? Value.ofBigInt(v.asLong()) : v;
                } else {
                    acc = Value.add(acc, v);
                }
            }
            return acc == null ? Value.NULL : acc;
        }
        if ("AVG".equals(name)) {
            if (inputs.isEmpty()) {
                return Value.NULL;
            }
            BigDecimal sum = BigDecimal.ZERO;
            for (Value v : inputs) {
                sum = sum.add(v.asBigDecimal());
            }
            return Value.ofDouble(sum.divide(BigDecimal.valueOf(inputs.size()), 10, RoundingMode.HALF_UP).doubleValue());
        }
        if ("MIN".equals(name)) {
            Value best = null;
            for (Value v : inputs) {
                if (best == null || v.compareTo(best) < 0) {
                    best = v;
                }
            }
            return best == null ? Value.NULL : best;
        }
        if ("MAX".equals(name)) {
            Value best = null;
            for (Value v : inputs) {
                if (best == null || v.compareTo(best) > 0) {
                    best = v;
                }
            }
            return best == null ? Value.NULL : best;
        }
        throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown aggregate: " + name);
    }

    private Value evalBinary(Expr.Binary b, RowContext row) {
        String op = b.op().toUpperCase();
        if ("AND".equals(op)) {
            Value left = eval(b.left(), row);
            if (!left.isNull() && !left.asBoolean()) {
                return Value.ofBoolean(false);
            }
            Value right = eval(b.right(), row);
            return combineLogical("AND", left, right);
        }
        if ("OR".equals(op)) {
            Value left = eval(b.left(), row);
            if (!left.isNull() && left.asBoolean()) {
                return Value.ofBoolean(true);
            }
            Value right = eval(b.right(), row);
            return combineLogical("OR", left, right);
        }
        Value left = eval(b.left(), row);
        Value right = eval(b.right(), row);
        return applyBinaryOp(op, left, right);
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
            return Value.NULL;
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
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown operator: " + op);
        };
    }

    private Value evalScalarFunction(Expr.FunctionCall fn, RowContext row) {
        String name = fn.name().toUpperCase();
        if ("COALESCE".equals(name)) {
            for (Expr arg : fn.args()) {
                Value v = eval(arg, row);
                if (!v.isNull()) {
                    return v;
                }
            }
            return Value.NULL;
        }
        List<Value> args = fn.args().stream().map(a -> eval(a, row)).toList();
        return applyScalarFunctionValues(name, args);
    }

    private Value applyScalarFunctionValues(String name, List<Value> args) {
        return switch (name.toUpperCase()) {
            case "CURRENT_TIMESTAMP", "NOW" -> Value.ofTimestamp(LocalDateTime.now());
            case "CURRENT_DATE" -> Value.ofDate(LocalDate.now());
            case "LOWER" -> args.get(0).isNull() ? Value.NULL : Value.ofVarchar(args.get(0).asString().toLowerCase());
            case "UPPER" -> args.get(0).isNull() ? Value.NULL : Value.ofVarchar(args.get(0).asString().toUpperCase());
            case "LENGTH", "CHAR_LENGTH", "CHARACTER_LENGTH" -> args.get(0).isNull() ? Value.NULL : Value.ofInt(args.get(0).asString().length());
            case "TRIM" -> args.get(0).isNull() ? Value.NULL : Value.ofVarchar(args.get(0).asString().trim());
            case "CONCAT" -> {
                StringBuilder sb = new StringBuilder();
                for (Value v : args) {
                    if (!v.isNull()) {
                        sb.append(v.asString());
                    }
                }
                yield Value.ofVarchar(sb.toString());
            }
            case "SUBSTRING", "SUBSTR" -> {
                if (args.stream().anyMatch(Value::isNull)) {
                    yield Value.NULL;
                }
                String s = args.get(0).asString();
                // standard window [start, start + len) clipped to [1, n]
                long start = args.get(1).asLong();
                long end = s.length() + 1L;
                if (args.size() >= 3) {
                    long len = args.get(2).asLong();
                    if (len < 0) {
                        throw new SeonSqlException(SqlState.SUBSTRING_ERROR, "Negative substring length: " + len);
                    }
                    end = Math.min(end, start > 0 && len > Long.MAX_VALUE - start ? Long.MAX_VALUE : start + len);
                }
                long from = Math.max(start, 1L);
                if (end <= from) {
                    yield Value.ofVarchar("");
                }
                yield Value.ofVarchar(s.substring((int) (from - 1), (int) (end - 1)));
            }
            case "ABS" -> {
                Value v = args.get(0);
                if (v.isNull()) {
                    yield Value.NULL;
                }
                yield switch (v.getType()) {
                    case INT, BIGINT -> Value.negate(v).compareTo(v) > 0 ? Value.negate(v) : v;
                    case DOUBLE -> Value.ofDouble(Math.abs(v.asDouble()));
                    case DECIMAL -> Value.ofDecimal(v.asBigDecimal().abs());
                    default -> throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "ABS requires numeric argument");
                };
            }
            case "COALESCE" -> {
                for (Value v : args) {
                    if (!v.isNull()) {
                        yield v;
                    }
                }
                yield Value.NULL;
            }
            case "NULLIF" -> {
                Value a = args.get(0);
                Value b = args.get(1);
                if (!a.isNull() && !b.isNull() && a.compareTo(b) == 0) {
                    yield Value.NULL;
                }
                yield a;
            }
            case "DATE_TRUNC", "TO_CHAR" -> {
                if (args.size() != 2) {
                    throw new SeonSqlException(SqlState.SYNTAX_ERROR, name + " takes 2 arguments, not " + args.size());
                }
                if (args.stream().anyMatch(Value::isNull)) {
                    yield Value.NULL;
                }
                boolean isFormat = "TO_CHAR".equals(name);
                Value date = args.get(isFormat ? 0 : 1);
                if (date.getType().isNumeric()) {
                    throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, name + " needs a date or timestamp, not a number");
                }
                LocalDateTime at = date.asLocalDateTime();
                yield isFormat ? Value.ofVarchar(DateFunctions.format(at, args.get(1).asString()))
                        : Value.ofTimestamp(DateFunctions.truncate(args.get(0).asString(), at));
            }
            case "VERSION" -> Value.ofVarchar("SeonSQL 2.0.0");
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown function: " + name);
        };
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
        int[] s = text.codePoints().toArray();
        int t = 0;
        int p = 0;
        int starP = -1;
        int starT = 0;
        while (t < s.length) {
            if (p < pat.length && pat[p] == LIKE_ANY_MANY) {
                starP = p++;
                starT = t;
                continue;
            }
            boolean same = p < pat.length && (pat[p] == LIKE_ANY_ONE || pat[p] == s[t] || caseInsensitive
                    && (Character.toLowerCase(pat[p]) == Character.toLowerCase(s[t])
                    || Character.toUpperCase(pat[p]) == Character.toUpperCase(s[t])));
            if (same) {
                p++;
                t++;
            } else if (starP >= 0) {
                p = starP + 1;
                t = ++starT;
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
        return java.util.Arrays.copyOf(out, n);
    }
}
