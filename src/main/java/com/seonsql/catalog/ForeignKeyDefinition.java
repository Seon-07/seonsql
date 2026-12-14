package com.seonsql.catalog;

public final class ForeignKeyDefinition {
    private final String constraintName;
    private final String columnName;
    private final String referencedTable;
    private final String referencedColumn;

    public ForeignKeyDefinition(String constraintName, String columnName, String referencedTable, String referencedColumn) {
        this.constraintName = constraintName;
        this.columnName = columnName;
        this.referencedTable = referencedTable;
        this.referencedColumn = referencedColumn;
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
}
