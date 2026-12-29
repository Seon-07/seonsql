package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** Runs a SELECT that has a derived table behind FROM or a join. */
final class DerivedSelect {
    private final Statement.SelectStmt stmt;
    private final QueryExecutor executor;
    private final Transaction tx;
    private final ExprEvaluator evaluator;
    private final boolean callsNextValue;
    private final DerivedTable.FromItems from;

    /** @param tx null to only look at the plan */
    DerivedSelect(Statement.SelectStmt stmt, QueryExecutor executor, Transaction tx, ExprEvaluator evaluator) {
        this.stmt = stmt;
        this.executor = executor;
        this.tx = tx;
        this.evaluator = evaluator;
        this.callsNextValue = ExprEvaluator.containsNextValue(stmt);
        if (tx != null) {
            Set<String> tables = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            addTables(stmt, tables, executor.db);
            tables.forEach(table -> executor.db.acquireStatementReadLock(tx, table));
        }
        this.from = DerivedTable.FromItems.of(stmt, evaluator);
    }

    /** Adds the tables that source reads outside of subqueries. */
    static void addTables(Statement.QuerySource source, Set<String> tables, SeonDatabase db) {
        if (source instanceof Statement.SetOperation operation) {
            operation.inputs().forEach(input -> addTables(input, tables, db));
        } else if (source instanceof Statement.SelectStmt select && select.from() != null
                && !DerivedTable.isSequences(select.from(), db)) {
            for (int i = 0; i <= select.joins().size(); i++) {
                Statement.TableRef ref = DerivedTable.FromItems.refOf(select, i);
                if (ref.source() != null) {
                    addTables(ref.source(), tables, db);
                } else if (db.tempTables.find(ref.tableName()) == null) {
                    tables.add(ref.tableName());
                }
            }
        }
    }

    DerivedTable.FromItems from() {
        return from;
    }

    /** @return WHERE as QueryExecutor.splitWhereByJoin divides it, or null when only the joined rows may be checked */
    Expr[] whereByStep() {
        boolean isSplit = !stmt.joins().isEmpty() && !callsNextValue
                && stmt.joins().stream().noneMatch(jc -> jc.joinType() == Statement.JoinType.RIGHT);
        return isSplit ? QueryExecutor.splitWhereByJoin(stmt.where(), from.layout(), from.ends(), evaluator) : null;
    }

    /** @return for each item of FROM the AND conditions of WHERE that read only its columns; none for a table */
    List<List<DerivedTable.Condition>> conditions() {
        List<List<DerivedTable.Condition>> byItem = new ArrayList<>();
        for (int i = 0; i <= stmt.joins().size(); i++) {
            byItem.add(new ArrayList<>());
        }
        if (stmt.where() == null || callsNextValue) {
            return byItem;
        }
        ErrorFreeCheck check = new ErrorFreeCheck(from.layout(), from.layout().size(), evaluator);
        for (Expr conjunct : conjunctsOf(stmt.where())) {
            if (!check.isCondition(conjunct)) {
                continue;
            }
            Expr bound = DerivedTable.replace(conjunct, e -> e instanceof Expr.ColumnRef ref
                    ? new Expr.BoundColumn(ref, from.layout().tryResolve(ref.qualifier(), ref.columnName())) : e);
            BitSet slots = new BitSet();
            boolean[] hasOuter = {false};
            ExprEvaluator.forEachNode(bound, e -> {
                if (e instanceof Expr.BoundColumn c && c.slot() >= 0) {
                    slots.set(c.slot());
                } else {
                    hasOuter[0] |= e instanceof Expr.BoundColumn;
                }
            });
            int item = 0;
            while (!slots.isEmpty() && from.ends()[item] <= slots.nextSetBit(0)) {
                item++;
            }
            if (slots.isEmpty() || slots.length() > from.ends()[item] || from.derived()[item] == null || isNullable(item)) {
                continue;
            }
            int start = from.startOf(item);
            Expr moved = start == 0 ? bound : DerivedTable.replace(bound,
                    e -> e instanceof Expr.BoundColumn c && c.slot() >= 0 ? new Expr.BoundColumn(c.ref(), c.slot() - start) : e);
            byItem.get(item).add(new DerivedTable.Condition(moved, hasOuter[0] && !stmt.forUpdate(), false));
        }
        return byItem;
    }

    private static List<Expr> conjunctsOf(Expr condition) {
        List<Expr> conjuncts = new ArrayList<>();
        if (condition != null) {
            IndexPlanner.flattenAnd(condition, conjuncts);
        }
        return conjuncts;
    }

    /** @return true when an outer join adds NULL rows for an item, which a missing row of it would make more of */
    private boolean isNullable(int item) {
        return item > 0 && stmt.joins().get(item - 1).joinType() == Statement.JoinType.LEFT
                || stmt.joins().stream().skip(item).anyMatch(jc -> jc.joinType() == Statement.JoinType.RIGHT);
    }

    /**
     * @param isExistsOnly the caller only tests for emptiness
     * @throws SeonSqlException 0A000 for a FOR UPDATE that cannot tell which rows to lock, before it locks one
     */
    QueryResult execute(boolean isExistsOnly) {
        boolean hasAggregate = QueryExecutor.hasAggregate(stmt);
        boolean isWhole = !stmt.distinct() && !hasAggregate && stmt.limit() == null && stmt.offset() == null;
        boolean isFirstEnough = isExistsOnly && isWhole;
        List<List<DerivedTable.Condition>> conditions = conditions();
        if (stmt.forUpdate() && !(isWhole && stmt.joins().isEmpty() && !callsNextValue
                && conditions.get(0).size() == conjunctsOf(stmt.where()).size()
                && from.derived()[0].isLockable(conditions.get(0), stmt.lockWait(), evaluator))) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "FOR UPDATE is only supported on a derived table that is"
                    + " a UNION ALL of plain SELECTs, with conditions on its columns");
        }

        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        from.addTo(layout, stmt.from(), 0);
        Expr[] whereByStep = whereByStep();
        boolean isSplit = whereByStep != null;
        BitSet columns = ColumnBinder.columnsRead(stmt, from.layout());
        List<Value[]> rows = new ArrayList<>();
        if (from.derived()[0] != null) {
            boolean isAnyRowEnough = isFirstEnough && stmt.joins().isEmpty() && stmt.where() == null;
            rows = from.derived()[0].read(new DerivedTable.Request(conditions.get(0), isAnyRowEnough,
                    stmt.forUpdate() ? stmt.lockWait() : null), evaluator);
            if (isWhole && stmt.joins().isEmpty() && stmt.where() == null && stmt.orderBy().isEmpty()
                    && stmt.items().size() == 1 && stmt.items().get(0).allColumns() && stmt.items().get(0).tableQualifier() == null) {
                return QueryResult.ofResultSet(layout.getSlots().stream().map(slot -> new QueryResult.ResultColumn("",
                        slot.columnName(), slot.columnName(), slot.type(), slot.nullable())).toList(), rows);
            }
            if (isSplit && whereByStep[0] != null) {
                rows = filter(rows, layout, whereByStep[0]);
            }
        } else {
            List<Value[]> baseRows = rows;
            executor.forEachMatch(from.tables()[0], tx, layout, isSplit ? whereByStep[0] : null, evaluator, columns, false,
                    match -> baseRows.add(match.values()));
        }

        long heldBytes = from.derived()[0] == null ? 0 : rows.size() * QueryExecutor.JoinOutput.rowBytes(layout.size());
        for (int i = 0; i < stmt.joins().size(); i++) {
            Statement.JoinClause jc = stmt.joins().get(i);
            int leftWidth = layout.size();
            from.addTo(layout, jc.table(), i + 1);
            Expr on = jc.joinType() == Statement.JoinType.CROSS ? null : jc.onCondition();
            Expr where = null;
            boolean isLast = i == stmt.joins().size() - 1;
            if (isSplit) {
                boolean isLeft = jc.joinType() == Statement.JoinType.LEFT;
                on = isLeft ? on : QueryExecutor.and(on, whereByStep[i + 1]);
                where = QueryExecutor.and(isLeft ? whereByStep[i + 1] : null, isLast ? whereByStep[i + 2] : null);
            }
            QueryExecutor.JoinOutput output;
            if (from.derived()[i + 1] == null) {
                output = new QueryExecutor.JoinOutput(layout, on, where, evaluator, tx.getLimit(), heldBytes, isSplit && isLast && isFirstEnough);
                TableMetadata table = from.tables()[i + 1];
                MatchReader right = new MatchReader(executor.db.openRows(table, tx.activeSnapshot()), table, layout, null, evaluator,
                        columns.get(leftWidth, layout.size()));
                executor.executeJoin(output, rows, table, right, leftWidth, jc.joinType(), tx, stmt, isSplit, null);
            } else {
                int width = layout.size() - leftWidth;
                List<Value[]> right = readJoined(i + 1, conditions.get(i + 1), rows, on, jc.joinType());
                heldBytes += right.size() * QueryExecutor.JoinOutput.rowBytes(width);
                output = new QueryExecutor.JoinOutput(layout, on, where, evaluator, tx.getLimit(), heldBytes, isSplit && isLast && isFirstEnough);
                QueryExecutor.joinRows(output, rows, right, leftWidth, width, jc.joinType());
            }
            rows = output.rows;
            heldBytes = output.usedBytes();
        }

        List<RowContext> filtered = new ArrayList<>();
        Aggregation aggregation = hasAggregate ? QueryExecutor.planEarly(stmt, layout, evaluator) : null;
        Consumer<RowContext> target = aggregation != null ? aggregation::add : filtered::add;
        Expr where = isSplit ? null : new ColumnBinder(layout, evaluator).bind(stmt.where());
        int checked = 0;
        for (Value[] row : rows) {
            tx.getLimit().checkAt(++checked);
            RowContext ctx = new RowContext(layout, row, evaluator.scope());
            if (evaluator.evalBoolean(where, ctx)) {
                target.accept(ctx);
                if (isFirstEnough) {
                    break;
                }
            }
        }
        return executor.finishSelect(stmt, layout, filtered, hasAggregate, aggregation, evaluator, tx);
    }

    private List<Value[]> filter(List<Value[]> rows, RowContext.SchemaLayout layout, Expr condition) {
        Expr bound = new ColumnBinder(layout, evaluator).bind(condition);
        List<Value[]> found = new ArrayList<>();
        int checked = 0;
        for (Value[] row : rows) {
            tx.getLimit().checkAt(++checked);
            if (evaluator.evalBoolean(bound, new RowContext(layout, row, evaluator.scope()))) {
                found.add(row);
            }
        }
        return found;
    }

    /**
     * Reads the derived table on the right side of a join, without rows that no row of leftRows can match.
     * @param on the whole join condition, or null for a CROSS JOIN
     */
    private List<Value[]> readJoined(int item, List<DerivedTable.Condition> conditions, List<Value[]> leftRows, Expr on,
                                     Statement.JoinType joinType) {
        DerivedTable right = from.derived()[item];
        List<DerivedTable.Condition> all = new ArrayList<>(conditions);
        if (joinType != Statement.JoinType.RIGHT && !callsNextValue) {
            if (leftRows.isEmpty()) {
                return List.of();
            }
            int start = from.startOf(item);
            boolean isWorthwhile = leftRows.size() <= 1000 || leftRows.size() * 8L <= right.countRows(executor);
            for (Expr conjunct : isWorthwhile ? conjunctsOf(on) : List.<Expr>of()) {
                if (!(conjunct instanceof Expr.Binary b) || !"=".equals(b.op())
                        || !(b.left() instanceof Expr.ColumnRef l) || !(b.right() instanceof Expr.ColumnRef r)) {
                    continue;
                }
                int first = from.layout().tryResolve(l.qualifier(), l.columnName());
                int second = from.layout().tryResolve(r.qualifier(), r.columnName());
                int leftSlot = Math.min(first, second);
                int rightSlot = Math.max(first, second);
                if (leftSlot < 0 || leftSlot >= start || rightSlot < start || rightSlot >= from.ends()[item]
                        || !right.isIndexed(rightSlot - start) || !IndexPlanner.isSameKey(
                                from.layout().getSlots().get(leftSlot).type(), from.layout().getSlots().get(rightSlot).type())) {
                    continue;
                }
                Set<Value> keys = new LinkedHashSet<>();
                for (Value[] row : leftRows) {
                    if (!row[leftSlot].isNull()) {
                        keys.add(row[leftSlot]);
                    }
                }
                if (keys.isEmpty()) {
                    return List.of();
                }
                Expr column = new Expr.BoundColumn(leftSlot == first ? r : l, rightSlot - start);
                List<Expr> values = keys.stream().<Expr>map(Expr.Literal::new).toList();
                all.add(new DerivedTable.Condition(values.size() == 1 ? new Expr.Binary("=", column, values.get(0))
                        : new Expr.InList(column, values, false), true, true));
            }
        }
        return right.read(new DerivedTable.Request(all, false, null), evaluator);
    }
}
