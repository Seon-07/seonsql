package com.seon.seonsql.sql.ast;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.UnaryOperator;

public sealed interface Expr permits
        Expr.Literal,
        Expr.DefaultExpr,
        Expr.Parameter,
        Expr.ColumnRef,
        Expr.BoundColumn,
        Expr.Binary,
        Expr.Unary,
        Expr.IsNull,
        Expr.IsTruth,
        Expr.InList,
        Expr.InSubquery,
        Expr.Quantified,
        Expr.Row,
        Expr.ExistsSubquery,
        Expr.ScalarSubquery,
        Expr.Between,
        Expr.Like,
        Expr.FunctionCall,
        Expr.BoundCall,
        Expr.OrderedCall,
        Expr.WindowCall,
        Expr.CastExpr,
        Expr.CaseExpr,
        Expr.NextValueExpr {

    record Literal(Value value) implements Expr {
    }

    record DefaultExpr() implements Expr {
    }

    record Parameter(int index) implements Expr {
    }

    record ColumnRef(String qualifier, String columnName) implements Expr {
    }

    /**
     * A column whose name is looked up already; only in expressions made for evaluation.
     * @param slot place in the row, or -1 for a column of an enclosing query
     */
    record BoundColumn(ColumnRef ref, int slot) implements Expr {
    }

    /** @param op in upper case; IS DISTINCT FROM and IS NOT DISTINCT FROM are operators too */
    record Binary(String op, Expr left, Expr right) implements Expr {
    }

    record Unary(String op, Expr expr) implements Expr {
    }

    record IsNull(Expr expr, boolean negated) implements Expr {
    }

    record IsTruth(Expr expr, boolean truthValue, boolean negated) implements Expr {
    }

    record InList(Expr expr, List<Expr> values, boolean negated) implements Expr {
    }

    record InSubquery(Expr expr, Statement.SelectStmt subquery, boolean negated) implements Expr {
    }

    /** @param op a comparison that has to hold for all rows of subquery, or without isAll for any of them */
    record Quantified(Expr expr, String op, boolean isAll, Statement.SelectStmt subquery) implements Expr {
    }

    /** Several values that are looked up together; only as the left side of InSubquery. */
    record Row(List<Expr> items) implements Expr {
    }

    record ExistsSubquery(Statement.SelectStmt subquery, boolean negated) implements Expr {
    }

    record ScalarSubquery(Statement.SelectStmt subquery) implements Expr {
    }

    record Between(Expr expr, Expr low, Expr high, boolean negated) implements Expr {
    }

    record Like(Expr expr, Expr pattern, Expr escape, boolean negated, boolean caseInsensitive) implements Expr {
    }

    /** @param name in upper case */
    record FunctionCall(String name, List<Expr> args, boolean distinct, boolean star) implements Expr {
        public boolean isAggregate() {
            return switch (name) {
                case "COUNT", "SUM", "AVG", "MIN", "MAX", "LISTAGG", "STDDEV", "STDDEV_SAMP", "STDDEV_POP",
                     "VARIANCE", "VAR_SAMP", "VAR_POP", "EVERY", "BOOL_AND", "ANY", "SOME", "BOOL_OR" -> true;
                default -> false;
            };
        }
    }

    /**
     * A scalar function whose name is looked up already; only in expressions made for evaluation.
     * @param isStrict the result is NULL when an argument is, and body is not asked
     */
    record BoundCall(FunctionCall call, boolean isStrict, Function<Value[], Value> body) implements Expr {
    }

    /** An aggregate function that takes the rows of its group in an order of its own: LISTAGG ... WITHIN GROUP. */
    record OrderedCall(FunctionCall call, List<Statement.OrderByItem> orderBy) implements Expr {
    }

    /**
     * A function over rows that GROUP BY and HAVING left: call OVER (...).
     * @param listOrder order of LISTAGG ... WITHIN GROUP, empty for none
     */
    record WindowCall(
            FunctionCall call,
            List<Statement.OrderByItem> listOrder,
            List<Expr> partitionBy,
            List<Statement.OrderByItem> orderBy,
            Frame frame
    ) implements Expr {
        /** @return this with every argument and every expression of the window replaced */
        public WindowCall map(UnaryOperator<Expr> by) {
            return new WindowCall(new FunctionCall(call.name(), call.args().stream().map(by).toList(), call.distinct(), call.star()),
                    mapKeys(listOrder, by), partitionBy.stream().map(by).toList(), mapKeys(orderBy, by),
                    new Frame(frame.isRows(), frame.start().map(by), frame.end().map(by)));
        }

        private static List<Statement.OrderByItem> mapKeys(List<Statement.OrderByItem> keys, UnaryOperator<Expr> by) {
            return keys.stream().map(k -> new Statement.OrderByItem(by.apply(k.expr()), k.ascending(), k.nullsFirst())).toList();
        }

        /** @return the arguments and the expressions of the window, but not call itself */
        public List<Expr> inputs() {
            List<Expr> found = new ArrayList<>();
            map(e -> {
                found.add(e);
                return e;
            });
            return found;
        }
    }

    /** @param isRows false for RANGE, where a bound at the current row takes in the rows that tie with it */
    record Frame(boolean isRows, FrameBound start, FrameBound end) {
        /** From the first row of the partition to the last one that ties with the current row. */
        public static final Frame DEFAULT = new Frame(false, new FrameBound(-2, null), FrameBound.CURRENT_ROW);
    }

    /**
     * @param side -2 UNBOUNDED PRECEDING, -1 offset PRECEDING, 0 CURRENT ROW, 1 offset FOLLOWING, 2 UNBOUNDED FOLLOWING
     * @param offset null unless side is -1 or 1
     */
    record FrameBound(int side, Expr offset) {
        public static final FrameBound CURRENT_ROW = new FrameBound(0, null);

        FrameBound map(UnaryOperator<Expr> by) {
            return offset == null ? this : new FrameBound(side, by.apply(offset));
        }
    }

    record CastExpr(Expr expr, DataType targetType, int length, int precision, int scale) implements Expr {
    }

    record WhenClause(Expr condition, Expr result) {
    }

    record CaseExpr(Expr operand, List<WhenClause> whenClauses, Expr elseExpr) implements Expr {
    }

    record NextValueExpr(String sequenceName) implements Expr {
    }
}
