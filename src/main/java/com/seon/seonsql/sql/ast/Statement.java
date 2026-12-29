package com.seon.seonsql.sql.ast;

import com.seon.seonsql.catalog.CheckConstraint;
import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.ForeignKeyDefinition;

import java.util.List;

public sealed interface Statement permits
        Statement.CreateTableStmt,
        Statement.DropTableStmt,
        Statement.AlterTableStmt,
        Statement.CreateIndexStmt,
        Statement.DropIndexStmt,
        Statement.CreateSequenceStmt,
        Statement.DropSequenceStmt,
        Statement.InsertStmt,
        Statement.SelectStmt,
        Statement.UpdateStmt,
        Statement.DeleteStmt,
        Statement.MergeStmt,
        Statement.TransactionStmt,
        Statement.NoOpStmt {

    record CreateTableStmt(
            String tableName,
            boolean ifNotExists,
            List<ColumnDefinition> columns,
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<CreateTableStmt.UniqueKey> uniqueConstraints,
            List<CheckConstraint> checks,
            boolean isTemporary
    ) implements Statement {
        /** @param name null when the constraint was not named */
        public record UniqueKey(String name, List<String> columns) {
        }
    }

    record DropTableStmt(String tableName, boolean ifExists, boolean cascade) implements Statement {
    }

    record AlterTableStmt(
            String tableName,
            boolean ifExists,
            AlterAction action,
            ColumnDefinition addedColumn,
            ForeignKeyDefinition addedForeignKey,
            List<String> constraintColumns,
            String constraintName,
            String droppedName,
            CheckConstraint addedCheck,
            boolean ifColumnExists
    ) implements Statement {
        public enum AlterAction {
            ADD_COLUMN,
            ADD_FOREIGN_KEY,
            ADD_UNIQUE,
            ADD_PRIMARY_KEY,
            ADD_CHECK,
            DROP_COLUMN,
            DROP_CONSTRAINT,
            ALTER_COLUMN_TYPE,
            NOOP
        }
    }

    record CreateIndexStmt(
            String indexName,
            String tableName,
            List<String> columns,
            boolean unique,
            boolean ifNotExists
    ) implements Statement {
    }

    record DropIndexStmt(String indexName, boolean ifExists) implements Statement {
    }

    record CreateSequenceStmt(
            String sequenceName,
            long startWith,
            long incrementBy,
            boolean ifNotExists
    ) implements Statement {
    }

    record DropSequenceStmt(String sequenceName, boolean ifExists) implements Statement {
    }

    /** @param source what gives the rows instead of VALUES, null with rows */
    record InsertStmt(
            String tableName,
            List<String> columns,
            List<List<Expr>> rows,
            SelectStmt source
    ) implements Statement {
        public InsertStmt(String tableName, List<String> columns, List<List<Expr>> rows) {
            this(tableName, columns, rows, null);
        }
    }

    record SelectItem(Expr expr, String alias, boolean allColumns, String tableQualifier) {
    }

    /** A query that can stand in parentheses, on its own or in FROM. */
    sealed interface QuerySource permits SelectStmt, SetOperation, RowValues {
    }

    enum SetOperator {
        UNION_ALL,
        UNION,
        INTERSECT,
        EXCEPT
    }

    /** @param inputs two or more, combined from left to right */
    record SetOperation(SetOperator operator, List<QuerySource> inputs) implements QuerySource {
    }

    /** @param rows VALUES (...), (...), all of the same length */
    record RowValues(List<List<Expr>> rows) implements QuerySource {
    }

    /**
     * @param tableName empty for a derived table
     * @param alias null when there is none; a derived table without one has an empty alias
     * @param source what a derived table reads, null for a table
     * @param columnAliases new names of all columns of source, empty to keep the old ones
     * @param hasRowId true for a table whose _rowid_ the statement may read
     */
    record TableRef(String tableName, String alias, QuerySource source, List<String> columnAliases, boolean hasRowId) {
        public TableRef(String tableName, String alias) {
            this(tableName, alias, false);
        }

        public TableRef(String tableName, String alias, boolean hasRowId) {
            this(tableName, alias, null, List.of(), hasRowId);
        }

        public TableRef(String tableName, String alias, QuerySource source, List<String> columnAliases) {
            this(tableName, alias, source, columnAliases, false);
        }
    }

    enum JoinType {
        INNER,
        LEFT,
        RIGHT,
        CROSS
    }

    record JoinClause(JoinType joinType, TableRef table, Expr onCondition) {
    }

    record OrderByItem(Expr expr, boolean ascending, Boolean nullsFirst) {
    }

    /**
     * What FOR UPDATE does about a row that another transaction holds.
     * @param maxNanos longest wait for one row, 0 to fail at once; the lock timeout still applies
     * @param isSkipLocked true to leave such a row out instead
     */
    record LockWait(long maxNanos, boolean isSkipLocked) {
        public static final LockWait DEFAULT = new LockWait(Long.MAX_VALUE, false);
    }

    /**
     * @param lockWait only of interest with forUpdate
     * @param hasWindow true when items or orderBy call a window function, which subqueries in them do not count for
     */
    record SelectStmt(
            boolean distinct,
            List<SelectItem> items,
            TableRef from,
            List<JoinClause> joins,
            Expr where,
            List<Expr> groupBy,
            Expr having,
            List<OrderByItem> orderBy,
            Expr limit,
            Expr offset,
            boolean forUpdate,
            LockWait lockWait,
            boolean hasWindow
    ) implements Statement, QuerySource {
        public SelectStmt(boolean distinct, List<SelectItem> items, TableRef from, List<JoinClause> joins, Expr where, List<Expr> groupBy,
                          Expr having, List<OrderByItem> orderBy, Expr limit, Expr offset, boolean forUpdate, LockWait lockWait) {
            this(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset, forUpdate, lockWait, false);
        }

        /** SELECT * FROM (source) with what stands behind the last SELECT of a UNION. */
        public static SelectStmt ofAll(QuerySource source, List<OrderByItem> orderBy, Expr limit, Expr offset, boolean forUpdate,
                                       LockWait lockWait) {
            return new SelectStmt(false, List.of(new SelectItem(null, null, true, null)), new TableRef("", null, source, List.of()),
                    List.of(), null, List.of(), null, orderBy, limit, offset, forUpdate, lockWait);
        }

        public SelectStmt withoutWhere() {
            return withWhere(null);
        }

        public SelectStmt withWhere(Expr condition) {
            return new SelectStmt(distinct, items, from, joins, condition, groupBy, having, orderBy, limit, offset, forUpdate, lockWait,
                    hasWindow);
        }

        public SelectStmt withForUpdate(LockWait wait) {
            return new SelectStmt(distinct, items, from, joins, where, groupBy, having, orderBy, limit, offset, true, wait, hasWindow);
        }

        /** @return true when FROM or a join reads something else than a table */
        public boolean hasDerivedTable() {
            if (from != null && from.source() != null) {
                return true;
            }
            for (int i = 0; i < joins.size(); i++) {
                if (joins.get(i).table().source() != null) {
                    return true;
                }
            }
            return false;
        }
    }

    record SetClause(String columnName, Expr value) {
    }

    /** @param hasRowId true when the statement may read _rowid_ */
    record UpdateStmt(
            String tableName,
            String alias,
            List<SetClause> assignments,
            Expr where,
            boolean hasRowId
    ) implements Statement {
    }

    /** @param hasRowId true when the statement may read _rowid_ */
    record DeleteStmt(
            String tableName,
            String alias,
            Expr where,
            boolean hasRowId
    ) implements Statement {
    }

    /** @param actions in the order they were written, of which the first that applies is taken for a row */
    record MergeStmt(
            String tableName,
            String alias,
            TableRef source,
            Expr on,
            List<MergeAction> actions
    ) implements Statement {
        public boolean has(MergeAction.Kind kind) {
            return actions.stream().anyMatch(action -> action.kind() == kind);
        }
    }

    /**
     * One WHEN of MERGE, with sets for UPDATE and with columns and values for INSERT.
     * @param condition behind AND, null for none
     * @param columns empty for all
     */
    record MergeAction(Kind kind, Expr condition, List<SetClause> sets, List<String> columns, List<Expr> values) {
        public enum Kind {
            UPDATE,
            DELETE,
            /** The only one for a row that was not matched. */
            INSERT
        }
    }

    /** @param savepoint name for the last three actions, null for the others */
    record TransactionStmt(TxAction action, String savepoint) implements Statement {
        public TransactionStmt(TxAction action) {
            this(action, null);
        }

        public enum TxAction {
            BEGIN,
            COMMIT,
            ROLLBACK,
            SAVEPOINT,
            ROLLBACK_TO,
            RELEASE
        }
    }

    record NoOpStmt(String description) implements Statement {
    }
}
