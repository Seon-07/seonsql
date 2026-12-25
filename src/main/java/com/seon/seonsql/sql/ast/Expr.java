package com.seon.seonsql.sql.ast;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.List;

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
        Expr.ExistsSubquery,
        Expr.ScalarSubquery,
        Expr.Between,
        Expr.Like,
        Expr.FunctionCall,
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

    /** @param op in upper case */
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
