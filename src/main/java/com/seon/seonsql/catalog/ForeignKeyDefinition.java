package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.List;

public final class ForeignKeyDefinition {
    /** Referential action; the code is the one in catalog files. */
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
    private final List<String> columnNames;
    private final String referencedTable;
    private final List<String> referencedColumns;
    private final Action onDelete;
    private final Action onUpdate;

    /** @param referencedColumns empty when the statement named no columns (the parent primary key) */
    public ForeignKeyDefinition(String constraintName, List<String> columnNames, String referencedTable, List<String> referencedColumns,
                                Action onDelete, Action onUpdate) {
        this.constraintName = constraintName;
        this.columnNames = List.copyOf(columnNames);
        this.referencedTable = referencedTable;
        this.referencedColumns = List.copyOf(referencedColumns);
        this.onDelete = onDelete;
        this.onUpdate = onUpdate;
    }

    public ForeignKeyDefinition withColumns(List<String> newColumnNames, List<String> newReferencedColumns) {
        return new ForeignKeyDefinition(constraintName, newColumnNames, referencedTable, newReferencedColumns, onDelete, onUpdate);
    }

    public List<String> getColumnNames() {
        return columnNames;
    }

    /** @return the partners of getColumnNames, or empty when the key names none; see referencedColumnsIn */
    public List<String> getReferencedColumns() {
        return referencedColumns;
    }

    /**
     * The columns of the parent this key refers to: the named ones, or else its primary key.
     * @implNote as in 3.1.0, a single column falls back to the first one of the primary key, or of a parent without one
     */
    public List<String> referencedColumnsIn(TableMetadata parent) {
        List<String> primaryKey = parent.getPrimaryKeyColumns();
        if (!referencedColumns.isEmpty()) {
            return referencedColumns;
        }
        if (columnNames.size() > 1) {
            return primaryKey;
        }
        return List.of(primaryKey.isEmpty() ? parent.getColumns().get(0).getName() : primaryKey.get(0));
    }

    /** @return null for a key without a name; see nameIn */
    public String getConstraintName() {
        return constraintName;
    }

    /** @return the name that metadata and errors show for this key of the table, also when it was declared without one */
    public String nameIn(String tableName) {
        return constraintName == null || constraintName.isBlank()
                ? "FK_" + tableName + "_" + String.join("_", columnNames) : constraintName;
    }

    public String getReferencedTable() {
        return referencedTable;
    }

    public Action getOnDelete() {
        return onDelete;
    }

    public Action getOnUpdate() {
        return onUpdate;
    }
}
