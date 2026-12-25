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
        Statement.TransactionStmt,
        Statement.NoOpStmt {

    record CreateTableStmt(
            String tableName,
            boolean ifNotExists,
            List<ColumnDefinition> columns,
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<CreateTableStmt.UniqueKey> uniqueConstraints,
            List<CheckConstraint> checks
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

    record InsertStmt(
            String tableName,
            List<String> columns,
            List<List<Expr>> rows
    ) implements Statement {
    }

    record SelectItem(Expr expr, String alias, boolean allColumns, String tableQualifier) {
    }

    record TableRef(String tableName, String alias) {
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

    /** @param lockWait only of interest with forUpdate */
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
            LockWait lockWait
    ) implements Statement {
        public SelectStmt withoutWhere() {
            return new SelectStmt(distinct, items, from, joins, null, groupBy, having, orderBy, limit, offset, forUpdate, lockWait);
        }
    }

    record SetClause(String columnName, Expr value) {
    }

    record UpdateStmt(
            String tableName,
            String alias,
            List<SetClause> assignments,
            Expr where
    ) implements Statement {
    }

    record DeleteStmt(
            String tableName,
            String alias,
            Expr where
    ) implements Statement {
    }

    record TransactionStmt(TxAction action) implements Statement {
        public enum TxAction {
            BEGIN,
            COMMIT,
            ROLLBACK
        }
    }

    record NoOpStmt(String description) implements Statement {
    }
}
