package com.seon.seonsql.engine;

import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Deque;

/**
 * Turns an expression into one that is cheaper to evaluate on many rows and gives the same values and errors.
 * @implNote made anew by every execution; planning, labels and caches keep the expression as it was written
 */
final class ColumnBinder {
    private final RowContext.SchemaLayout layout;
    private final ExprEvaluator evaluator;

    /** @param layout the layout of every row the bound expressions are evaluated on */
    ColumnBinder(RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        this.layout = layout;
        this.evaluator = evaluator;
    }

    /** Leaves unknown columns and subqueries as they are, so that they fail or run only when a row is read; expr may be null. */
    Expr bind(Expr expr) {
        return switch (expr) {
            case Expr.ColumnRef ref -> {
                int slot = layout.tryResolve(ref.qualifier(), ref.columnName());
                yield slot < 0 && !evaluator.isOuterReference(ref, layout) ? ref : new Expr.BoundColumn(ref, slot);
            }
            case Expr.Binary b -> bindBinary(b);
            case Expr.Unary u -> {
                Expr operand = bind(u.expr());
                yield fold(new Expr.Unary(u.op(), operand), isConstant(operand));
            }
            case Expr.CastExpr c -> {
                Expr operand = bind(c.expr());
                yield fold(new Expr.CastExpr(operand, c.targetType(), c.length(), c.precision(), c.scale()), isConstant(operand));
            }
            case Expr.IsNull n -> new Expr.IsNull(bind(n.expr()), n.negated());
            case Expr.IsTruth t -> new Expr.IsTruth(bind(t.expr()), t.truthValue(), t.negated());
            case Expr.InList in -> {
                Expr left = bind(in.expr());
                yield new Expr.InList(left, in.values().stream().map(v -> comparable(bind(v), left)).toList(), in.negated());
            }
            case Expr.InSubquery in -> new Expr.InSubquery(bind(in.expr()), in.subquery(), in.negated());
            case Expr.Between b -> {
                Expr operand = bind(b.expr());
                yield new Expr.Between(operand, comparable(bind(b.low()), operand), comparable(bind(b.high()), operand), b.negated());
            }
            case Expr.Like l ->
                    new Expr.Like(bind(l.expr()), bind(l.pattern()), bind(l.escape()), l.negated(), l.caseInsensitive());
            case Expr.FunctionCall f -> new Expr.FunctionCall(f.name(), f.args().stream().map(this::bind).toList(), f.distinct(), f.star());
            case Expr.CaseExpr c -> new Expr.CaseExpr(bind(c.operand()), c.whenClauses().stream()
                    .map(w -> new Expr.WhenClause(bind(w.condition()), bind(w.result()))).toList(), bind(c.elseExpr()));
            case null, default -> expr;
        };
    }

    /** Walks down the left operands without recursion, so that a long chain fails no sooner than when it is evaluated. */
    private Expr bindBinary(Expr.Binary b) {
        Deque<Expr.Binary> chain = new ArrayDeque<>();
        Expr first = b;
        while (first instanceof Expr.Binary link) {
            chain.push(link);
            first = link.left();
        }
        Expr bound = bind(first);
        for (Expr.Binary link : chain) {
            bound = combine(link, bound, bind(link.right()));
        }
        return bound;
    }

    private Expr combine(Expr.Binary b, Expr left, Expr right) {
        boolean isComparison = switch (b.op()) {
            case "=", "!=", "<>", "<", "<=", ">", ">=" -> true;
            default -> false;
        };
        Expr bound = isComparison
                ? new Expr.Binary(b.op(), comparable(left, right), comparable(right, left)) : new Expr.Binary(b.op(), left, right);
        return fold(bound, isConstant(left) && isConstant(right));
    }

    private static boolean isConstant(Expr expr) {
        return expr instanceof Expr.Literal || expr instanceof Expr.Parameter;
    }

    /** @return the value of an expression of constants; one that fails stays, so that it fails only when a row is read */
    private Expr fold(Expr expr, boolean isConstant) {
        if (!isConstant) {
            return expr;
        }
        try {
            return new Expr.Literal(evaluator.eval(expr, null));
        } catch (RuntimeException e) {
            return expr;
        }
    }

    /** @return expr, or when it is text that every comparison with other would convert, the converted value */
    private Expr comparable(Expr expr, Expr other) {
        DataType type = other instanceof Expr.BoundColumn c && c.slot() >= 0 ? layout.getSlots().get(c.slot()).type()
                : other instanceof Expr.CastExpr c ? c.targetType() : null;
        if (type == null || !isConstant(expr)) {
            return expr;
        }
        try {
            Value v = evaluator.eval(expr, null);
            if (v.isNull() || v.getType() != DataType.VARCHAR) {
                return expr;
            }
            return switch (type) {
                case DATE, TIMESTAMP -> new Expr.Literal(v.asExactTimestamp());
                case INT, BIGINT, DECIMAL -> new Expr.Literal(Value.ofDecimal(v.asBigDecimal()));
                default -> expr;
            };
        } catch (RuntimeException e) {
            return expr;
        }
    }

    /**
     * Columns a statement needs from the rows of its own tables, for a reader that leaves out the others.
     * @param layout every table of the statement in FROM order
     * @implNote rows that are ordered by an index also need the slots of IndexPlanner.SortedScan
     */
    static BitSet columnsRead(Statement stmt, RowContext.SchemaLayout layout) {
        BitSet found = new BitSet(layout.size());
        if (!(stmt instanceof Statement.SelectStmt s) || s.forUpdate()) {
            found.set(0, layout.size());
            return found;
        }
        for (Statement.SelectItem item : s.items()) {
            if (item.allColumns()) {
                layout.getSlotsForQualifier(item.tableQualifier()).forEach(slot -> found.set(slot.index()));
            }
        }
        for (Expr root : ExprEvaluator.rowExpressions(s)) {
            ExprEvaluator.forEachNode(root, e -> {
                if (e instanceof Expr.ColumnRef ref) {
                    layout.addSlots(ref.qualifier(), ref.columnName(), found);
                } else if (e instanceof Expr.InSubquery || e instanceof Expr.ExistsSubquery || e instanceof Expr.ScalarSubquery) {
                    found.set(0, layout.size());
                }
            });
        }
        return found;
    }
}
