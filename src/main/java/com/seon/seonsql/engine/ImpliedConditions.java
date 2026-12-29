package com.seon.seonsql.engine;

import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Finds "column = constant" conditions on the tables of a join that follow from equalities between their columns, once asked for. */
final class ImpliedConditions {
    /** A column equal to another one, or to one of values. */
    private record Equality(int slot, int other, List<Expr> values, boolean isBaseWhere) {
        boolean isWithin(int end) {
            return slot < end && other < end;
        }
    }

    private final Statement.SelectStmt stmt;
    private final Expr[] whereByStep;
    private final RowContext.SchemaLayout joined;
    private final int[] ends;
    private final ExprEvaluator evaluator;
    /** Null until a table asks. */
    private List<Equality> known;
    /** The last table that known is for, -1 for none. */
    private int last = -1;

    /**
     * Rows that fail them are in no result, so leaving them out early changes neither the result nor the errors.
     * @param whereByStep WHERE as QueryExecutor.splitWhereByJoin divides it, for a statement without RIGHT JOIN
     */
    ImpliedConditions(Statement.SelectStmt stmt, Expr[] whereByStep, RowContext.SchemaLayout joined, int[] ends, ExprEvaluator evaluator) {
        this.stmt = stmt;
        this.whereByStep = whereByStep;
        this.joined = joined;
        this.ends = ends;
        this.evaluator = evaluator;
    }

    /** @return a condition on a layout of that table alone, null for none; WHERE on the first table is left out */
    Expr on(int table) {
        if (known == null) {
            known = new ArrayList<>();
            if (hasConstant()) {
                findKnown();
            }
        }
        if (table > last) {
            return null;
        }
        List<Equality> usable = known;
        int start = table == 0 ? 0 : ends[table - 1];
        if (table > 0 && stmt.joins().get(table - 1).joinType() == Statement.JoinType.LEFT) {
            // a missing right row adds a NULL row, so only ON and what holds for the left row may leave it out
            usable = new ArrayList<>();
            known.stream().filter(e -> e.isWithin(start)).forEach(usable::add);
            addAll(usable, stmt.joins().get(table - 1).onCondition(), ends[table], false);
        }
        return conditionOn(usable, start, ends[table]);
    }

    /** @return false when no column is compared to a constant, so that nothing can follow */
    private boolean hasConstant() {
        List<Expr> conjuncts = new ArrayList<>();
        for (Expr where : whereByStep) {
            if (where != null) {
                IndexPlanner.flattenAnd(where, conjuncts);
            }
        }
        for (Statement.JoinClause jc : stmt.joins()) {
            if (jc.onCondition() != null) {
                IndexPlanner.flattenAnd(jc.onCondition(), conjuncts);
            }
        }
        for (Expr conjunct : conjuncts) {
            if (conjunct instanceof Expr.InList || conjunct instanceof Expr.Binary b && "=".equals(b.op())
                    && (IndexPlanner.isConstantExpr(b.left(), joined, evaluator) || IndexPlanner.isConstantExpr(b.right(), joined, evaluator))) {
                return true;
            }
        }
        return false;
    }

    private void findKnown() {
        addAll(known, whereByStep[0], ends[0], true);
        last = 0;
        // an ON that might fail has to see every row, so what later joins know must not be used before it
        while (last < stmt.joins().size() && isErrorFree(stmt.joins().get(last), new ErrorFreeCheck(joined, ends[last + 1], evaluator))) {
            Statement.JoinClause jc = stmt.joins().get(last++);
            addAll(known, whereByStep[last], ends[last], false);
            if (jc.joinType() == Statement.JoinType.INNER) {
                addAll(known, jc.onCondition(), ends[last], false);
            }
        }
    }

    private static boolean isErrorFree(Statement.JoinClause jc, ErrorFreeCheck check) {
        return jc.joinType() == Statement.JoinType.CROSS || check.isCondition(jc.onCondition());
    }

    private void addAll(List<Equality> equalities, Expr condition, int end, boolean isBaseWhere) {
        List<Expr> conjuncts = new ArrayList<>();
        if (condition != null) {
            IndexPlanner.flattenAnd(condition, conjuncts);
        }
        for (Expr conjunct : conjuncts) {
            if (conjunct instanceof Expr.Binary b && "=".equals(b.op())) {
                int left = slotOf(b.left(), end);
                int right = slotOf(b.right(), end);
                if (left >= 0 && right >= 0) {
                    DataType leftType = joined.getSlots().get(left).type();
                    DataType rightType = joined.getSlots().get(right).type();
                    // several texts are equal to the same bytes but not to each other
                    if (IndexPlanner.isSameKey(leftType, rightType) && IndexPlanner.isSameKey(rightType, leftType)) {
                        equalities.add(new Equality(left, right, null, isBaseWhere));
                    }
                } else if (left >= 0 || right >= 0) {
                    addConstants(equalities, Math.max(left, right), List.of(left >= 0 ? b.right() : b.left()), isBaseWhere);
                }
            } else if (conjunct instanceof Expr.InList in && !in.negated() && slotOf(in.expr(), end) >= 0) {
                addConstants(equalities, slotOf(in.expr(), end), in.values(), isBaseWhere);
            }
        }
    }

    private int slotOf(Expr expr, int end) {
        int slot = expr instanceof Expr.ColumnRef ref ? joined.tryResolve(ref.qualifier(), ref.columnName()) : -1;
        return slot < end ? slot : -1;
    }

    private void addConstants(List<Equality> equalities, int slot, List<Expr> constants, boolean isBaseWhere) {
        if (constants.stream().allMatch(constant -> IndexPlanner.isConstantExpr(constant, joined, evaluator))) {
            List<Expr> values = new ArrayList<>(constants.size());
            constants.forEach(constant -> values.add(new Expr.Literal(evaluator.eval(constant, null))));
            equalities.add(new Equality(slot, slot, values, isBaseWhere));
        }
    }

    private Expr conditionOn(List<Equality> equalities, int start, int end) {
        Expr condition = null;
        for (Equality constants : equalities) {
            if (constants.values() == null) {
                continue;
            }
            BitSet equal = new BitSet();
            equal.set(constants.slot());
            for (int size = 0; size < equal.cardinality(); ) {
                size = equal.cardinality();
                for (Equality link : equalities) {
                    if (equal.get(link.slot()) || equal.get(link.other())) {
                        equal.set(link.slot());
                        equal.set(link.other());
                    }
                }
            }
            for (int slot = equal.nextSetBit(start); slot >= 0 && slot < end; slot = equal.nextSetBit(slot + 1)) {
                RowContext.ColumnSlot column = joined.getSlots().get(slot);
                boolean isKnown = constants.isBaseWhere() && slot == constants.slot();
                if (!isKnown && constants.values().stream().allMatch(v -> v instanceof Expr.Literal lit
                        && (lit.value().isNull() || Value.sameFamily(column.type(), lit.value().getType())))) {
                    Expr ref = new Expr.ColumnRef(null, column.columnName());
                    condition = QueryExecutor.and(condition, constants.values().size() == 1
                            ? new Expr.Binary("=", ref, constants.values().get(0)) : new Expr.InList(ref, constants.values(), false));
                }
            }
        }
        return condition;
    }
}
