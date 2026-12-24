package com.seon.seonsql.catalog;

import java.util.List;

public final class IndexDefinition {
    private final String name;
    private final String tableName;
    private final List<String> columns;
    private final boolean unique;

    public IndexDefinition(String name, String tableName, List<String> columns, boolean unique) {
        this.name = name;
        this.tableName = tableName;
        this.columns = List.copyOf(columns);
        this.unique = unique;
    }

    public String getName() {
        return name;
    }

    public String getTableName() {
        return tableName;
    }

    public List<String> getColumns() {
        return columns;
    }

    public boolean isUnique() {
        return unique;
    }
}
