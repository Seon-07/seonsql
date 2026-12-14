package com.seonsql.sql.ast;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.catalog.ForeignKeyDefinition;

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
            List<List<String>> uniqueConstraints
    ) implements Statement {
    }

    record DropTableStmt(String tableName, boolean ifExists, boolean cascade) implements Statement {
    }

    record AlterTableStmt(
            String tableName,
            boolean ifExists,
            AlterAction action,
            ColumnDefinition addedColumn,
            ForeignKeyDefinition addedForeignKey,
            List<String> uniqueColumns,
            String constraintName,
            String droppedName
    ) implements Statement {
        public enum AlterAction {
            ADD_COLUMN,
            ADD_FOREIGN_KEY,
            ADD_UNIQUE,
            DROP_COLUMN,
            DROP_CONSTRAINT,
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
            boolean forUpdate
    ) implements Statement {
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
