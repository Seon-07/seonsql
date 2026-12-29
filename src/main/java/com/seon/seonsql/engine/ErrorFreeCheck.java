package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.List;

/** Finds expressions that raise no error on any row, so evaluating them on fewer rows or earlier changes nothing. */
final class ErrorFreeCheck {
    private final RowContext.SchemaLayout layout;
    private final int slotLimit;
    private final ExprEvaluator evaluator;

    /** @param slotLimit columns of layout at or past this slot count as not readable */
    ErrorFreeCheck(RowContext.SchemaLayout layout, int slotLimit, ExprEvaluator evaluator) {
        this.layout = layout;
        this.slotLimit = slotLimit;
        this.evaluator = evaluator;
    }

    boolean isCondition(Expr expr) {
        return typeOf(expr) == DataType.BOOLEAN;
    }

    /** @return the type of expr, null when it might fail or is of a kind not known to be safe */
    DataType typeOf(Expr expr) {
        return switch (expr) {
            case Expr.Literal lit -> lit.value().getType();
            case Expr.Parameter p -> constantType(p);
            case Expr.ColumnRef ref -> {
                int idx = layout.tryResolve(ref.qualifier(), ref.columnName());
                if (idx >= 0) {
                    yield idx < slotLimit ? layout.getSlots().get(idx).type() : null;
                }
                yield evaluator.isOuterReference(ref, layout) ? constantType(ref) : null;
            }
            case Expr.BoundColumn c when c.slot() < 0 -> constantType(c);
            case Expr.BoundColumn c -> c.slot() < slotLimit ? layout.getSlots().get(c.slot()).type() : null;
            case Expr.Unary u when "NOT".equalsIgnoreCase(u.op()) -> booleanIf(isCondition(u.expr()));
            case Expr.Unary u -> u.expr() instanceof Expr.Literal || u.expr() instanceof Expr.Parameter ? constantType(u) : null;
            case Expr.CastExpr c -> c.expr() instanceof Expr.Literal || c.expr() instanceof Expr.Parameter ? constantType(c) : null;
            case Expr.Binary b -> switch (b.op().toUpperCase()) {
                case "AND", "OR" -> booleanIf(isCondition(b.left()) && isCondition(b.right()));
                case "=", "!=", "<>", "<", "<=", ">", ">=", "IS DISTINCT FROM", "IS NOT DISTINCT FROM" ->
                        booleanIf(isComparable(b.left(), List.of(b.right())));
                case "||" -> typeOf(b.left()) != null && typeOf(b.right()) != null ? DataType.VARCHAR : null;
                default -> null;
            };
            case Expr.IsNull n -> booleanIf(typeOf(n.expr()) != null);
            case Expr.IsTruth t -> booleanIf(isCondition(t.expr()));
            case Expr.InList in -> booleanIf(isComparable(in.expr(), in.values()));
            case Expr.Between b -> booleanIf(isComparable(b.expr(), List.of(b.low(), b.high())));
            case Expr.Like l -> booleanIf(typeOf(l.expr()) != null && typeOf(l.pattern()) != null
                    && (l.escape() == null || typeOf(l.escape()) != null));
            case Expr.FunctionCall f when f.args().size() == 1 && List.of("LOWER", "UPPER").contains(f.name().toUpperCase()) ->
                    typeOf(f.args().get(0)) != null ? DataType.VARCHAR : null;
            case Expr.BoundCall c when "IN".equals(c.call().name()) -> booleanIf(c.call().args().stream().allMatch(arg -> typeOf(arg) != null));
            case Expr.BoundCall c -> typeOf(c.call());
            default -> null;
        };
    }

    private boolean isComparable(Expr expr, List<Expr> others) {
        DataType type = typeOf(expr);
        return type != null && others.stream().allMatch(other -> {
            DataType t = typeOf(other);
            return t != null ? Value.sameFamily(type, t) : isNull(other);
        });
    }

    /** @return true for a NULL without a type, which compares with anything */
    private boolean isNull(Expr expr) {
        Value v = expr instanceof Expr.Literal || expr instanceof Expr.Parameter ? constant(expr) : null;
        return v != null && v.isNull();
    }

    private DataType constantType(Expr constant) {
        Value v = constant(constant);
        return v == null ? null : v.getType();
    }

    private Value constant(Expr expr) {
        try {
            return evaluator.eval(expr, null);
        } catch (SeonSqlException e) {
            return null;
        }
    }

    private static DataType booleanIf(boolean isSafe) {
        return isSafe ? DataType.BOOLEAN : null;
    }
}
