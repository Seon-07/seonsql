package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.List;

public final class ForeignKeyDefinition {
    /** Referential action; the code is the catalog v2 on-disk byte. */
    public enum Action {
        NO_ACTION(0),
        RESTRICT(1),
        CASCADE(2),
        SET_NULL(3),
        SET_DEFAULT(4);

        private final int code;

        Action(int code) {
            this.code = code;
        }

        public int getCode() {
            return code;
        }

        public boolean modifiesChildren() {
            return this == CASCADE || this == SET_NULL || this == SET_DEFAULT;
        }

        public static Action fromCode(int code) {
            for (Action a : values()) {
                if (a.code == code) {
                    return a;
                }
            }
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt catalog file: unknown referential action code " + code);
        }
    }

    private final String constraintName;
    private final String columnName;
    private final String referencedTable;
    private final String referencedColumn;
    private final Action onDelete;
    private final Action onUpdate;
    private final List<String> columnNames;
    private final List<String> referencedColumns;

    public ForeignKeyDefinition(String constraintName, String columnName, String referencedTable, String referencedColumn) {
        this(constraintName, columnName, referencedTable, referencedColumn, Action.NO_ACTION, Action.NO_ACTION);
    }

    public ForeignKeyDefinition(String constraintName, String columnName, String referencedTable, String referencedColumn,
                                Action onDelete, Action onUpdate) {
        this(constraintName, List.of(columnName), referencedTable, referencedColumn,
                referencedColumn == null || referencedColumn.isEmpty() ? List.of() : List.of(referencedColumn), onDelete, onUpdate);
    }

    /**
     * Only the first column pair is persisted and enforced (composite keys are checked on their first column).
     * @param referencedColumns empty when the statement named no columns (the parent primary key)
     */
    public ForeignKeyDefinition(String constraintName, List<String> columnNames, String referencedTable, List<String> referencedColumns,
                                Action onDelete, Action onUpdate) {
        this(constraintName, columnNames, referencedTable, referencedColumns.isEmpty() ? "" : referencedColumns.get(0),
                referencedColumns, onDelete, onUpdate);
    }

    private ForeignKeyDefinition(String constraintName, List<String> columnNames, String referencedTable, String referencedColumn,
                                 List<String> referencedColumns, Action onDelete, Action onUpdate) {
        this.constraintName = constraintName;
        this.columnName = columnNames.get(0);
        this.referencedTable = referencedTable;
        this.referencedColumn = referencedColumn;
        this.onDelete = onDelete;
        this.onUpdate = onUpdate;
        this.columnNames = List.copyOf(columnNames);
        this.referencedColumns = List.copyOf(referencedColumns);
    }

    public ForeignKeyDefinition withReferencedColumn(String column) {
        return new ForeignKeyDefinition(constraintName, columnNames, referencedTable, column, referencedColumns, onDelete, onUpdate);
    }

    /** @return every referencing column as written; a catalog-loaded key has only its first column */
    public List<String> getColumnNames() {
        return columnNames;
    }

    /** @return every referenced column as written, empty for a bare REFERENCES; a catalog-loaded key has at most one */
    public List<String> getReferencedColumns() {
        return referencedColumns;
    }

    public String getConstraintName() {
        return constraintName;
    }

    public String getColumnName() {
        return columnName;
    }

    public String getReferencedTable() {
        return referencedTable;
    }

    public String getReferencedColumn() {
        return referencedColumn;
    }

    public Action getOnDelete() {
        return onDelete;
    }

    public Action getOnUpdate() {
        return onUpdate;
    }
}
