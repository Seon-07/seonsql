package com.seonsql.engine;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.sql.ast.Expr;
import com.seonsql.tx.Transaction;
import com.seonsql.type.DataType;
import com.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class ExprEvaluator {
    private final QueryExecutor executor;
    private final Transaction tx;
    private final List<Value> params;

    public ExprEvaluator(QueryExecutor executor, Transaction tx, List<Value> params) {
        this.executor = executor;
        this.tx = tx;
        this.params = params;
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
            if (row == null) {
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column referenced without FROM clause: " + ref.columnName());
            }
            return row.get(ref.qualifier(), ref.columnName());
        }
        if (expr instanceof Expr.NextValueExpr nv) {
            long val = executor.nextSequenceValue(nv.sequenceName(), tx);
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
            if (left.isNull()) {
                return Value.NULL;
            }
            QueryResult subResult = executor.executeSelect(inSub.subquery(), tx, params);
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
            QueryResult subResult = executor.executeSelect(ex.subquery(), tx, params);
            boolean exists = !subResult.getRows().isEmpty();
            return Value.ofBoolean(ex.negated() ? !exists : exists);
        }
        if (expr instanceof Expr.ScalarSubquery sc) {
            QueryResult subResult = executor.executeSelect(sc.subquery(), tx, params);
            if (subResult.getRows().isEmpty()) {
                return Value.NULL;
            }
            return subResult.getRows().get(0)[0];
        }
        if (expr instanceof Expr.Between bet) {
            Value v = eval(bet.expr(), row);
            Value lo = eval(bet.low(), row);
            Value hi = eval(bet.high(), row);
            if (v.isNull() || lo.isNull() || hi.isNull()) {
                return Value.NULL;
            }
            boolean inRange = v.compareTo(lo) >= 0 && v.compareTo(hi) <= 0;
            return Value.ofBoolean(bet.negated() ? !inRange : inRange);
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
            Value v = eval(cast.expr(), row);
            return Value.coerce(v, cast.targetType());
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

    public Value evalAggregateExpr(Expr expr, List<RowContext> groupRows) {
        if (expr instanceof Expr.FunctionCall fn && isAggregateFunction(fn.name())) {
            return evalAggregateFunction(fn, groupRows);
        }
        if (expr instanceof Expr.Binary b) {
            if ("AND".equalsIgnoreCase(b.op()) || "OR".equalsIgnoreCase(b.op())) {
                Value left = evalAggregateExpr(b.left(), groupRows);
                Value right = evalAggregateExpr(b.right(), groupRows);
                return combineLogical(b.op(), left, right);
            }
            Value left = evalAggregateExpr(b.left(), groupRows);
            Value right = evalAggregateExpr(b.right(), groupRows);
            return applyBinaryOp(b.op(), left, right);
        }
        if (expr instanceof Expr.Unary u) {
            Value v = evalAggregateExpr(u.expr(), groupRows);
            if ("NOT".equalsIgnoreCase(u.op())) {
                return v.isNull() ? Value.NULL : Value.ofBoolean(!v.asBoolean());
            }
            if ("-".equals(u.op())) {
                return Value.negate(v);
            }
            return v;
        }
        if (expr instanceof Expr.CastExpr cast) {
            return Value.coerce(evalAggregateExpr(cast.expr(), groupRows), cast.targetType());
        }
        if (expr instanceof Expr.FunctionCall fn) {
            RowContext sample = groupRows.isEmpty() ? null : groupRows.get(0);
            if (containsAggregate(expr)) {
                List<Value> evalArgs = fn.args().stream().map(a -> evalAggregateExpr(a, groupRows)).toList();
                return applyScalarFunctionValues(fn.name(), evalArgs);
            }
            return eval(expr, sample);
        }
        RowContext sample = groupRows.isEmpty() ? null : groupRows.get(0);
        return eval(expr, sample);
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

    private Value evalAggregateFunction(Expr.FunctionCall fn, List<RowContext> groupRows) {
        String name = fn.name().toUpperCase();
        if ("COUNT".equals(name)) {
            if (fn.star()) {
                return Value.ofBigInt(groupRows.size());
            }
            Expr arg = fn.args().get(0);
            if (fn.distinct()) {
                Set<Value> seen = new HashSet<>();
                for (RowContext r : groupRows) {
                    Value v = eval(arg, r);
                    if (!v.isNull()) {
                        seen.add(v);
                    }
                }
                return Value.ofBigInt(seen.size());
            }
            long count = 0;
            for (RowContext r : groupRows) {
                if (!eval(arg, r).isNull()) {
                    count++;
                }
            }
            return Value.ofBigInt(count);
        }
        Expr arg = fn.args().get(0);
        if ("SUM".equals(name)) {
            Value acc = null;
            for (RowContext r : groupRows) {
                Value v = eval(arg, r);
                if (v.isNull()) {
                    continue;
                }
                if (acc == null) {
                    acc = v.getType() == DataType.INT ? Value.ofBigInt(v.asLong()) : v;
                } else {
                    acc = Value.add(acc, v);
                }
            }
            return acc == null ? Value.NULL : acc;
        }
        if ("AVG".equals(name)) {
            BigDecimal sum = BigDecimal.ZERO;
            long count = 0;
            for (RowContext r : groupRows) {
                Value v = eval(arg, r);
                if (!v.isNull()) {
                    sum = sum.add(v.asBigDecimal());
                    count++;
                }
            }
            if (count == 0) {
                return Value.NULL;
            }
            return Value.ofDouble(sum.divide(BigDecimal.valueOf(count), 10, RoundingMode.HALF_UP).doubleValue());
        }
        if ("MIN".equals(name)) {
            Value best = null;
            for (RowContext r : groupRows) {
                Value v = eval(arg, r);
                if (v.isNull()) {
                    continue;
                }
                if (best == null || v.compareTo(best) < 0) {
                    best = v;
                }
            }
            return best == null ? Value.NULL : best;
        }
        if ("MAX".equals(name)) {
            Value best = null;
            for (RowContext r : groupRows) {
                Value v = eval(arg, r);
                if (v.isNull()) {
                    continue;
                }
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
            case "CURRENT_TIMESTAMP", "NOW" -> Value.ofTimestamp(Timestamp.from(Instant.now()));
            case "CURRENT_DATE" -> Value.ofDate(Date.valueOf(LocalDate.now()));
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
                if (args.get(0).isNull()) {
                    yield Value.NULL;
                }
                String s = args.get(0).asString();
                int start = Math.max(0, args.get(1).asInt() - 1);
                if (start >= s.length()) {
                    yield Value.ofVarchar("");
                }
                if (args.size() >= 3) {
                    int len = args.get(2).asInt();
                    yield Value.ofVarchar(s.substring(start, Math.min(s.length(), start + len)));
                }
                yield Value.ofVarchar(s.substring(start));
            }
            case "ABS" -> {
                Value v = args.get(0);
                if (v.isNull()) {
                    yield Value.NULL;
                }
                yield switch (v.getType()) {
                    case INT -> Value.ofInt(Math.abs(v.asInt()));
                    case BIGINT -> Value.ofBigInt(Math.abs(v.asLong()));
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
            case "VERSION" -> Value.ofVarchar("SeonSQL 1.0.0");
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown function: " + name);
        };
    }

    private boolean matchLike(String text, String pattern, Character escape, boolean caseInsensitive) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (escape != null && c == escape && i + 1 < pattern.length()) {
                regex.append(Pattern.quote(String.valueOf(pattern.charAt(++i))));
            } else if (c == '%') {
                regex.append(".*");
            } else if (c == '_') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        regex.append('$');
        int flags = Pattern.DOTALL | (caseInsensitive ? Pattern.CASE_INSENSITIVE : 0);
        return Pattern.compile(regex.toString(), flags).matcher(text).matches();
    }
}
