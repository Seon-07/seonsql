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

    /** @param names columns without repetition; their order does not matter */
    public boolean hasExactly(List<String> names) {
        return columns.size() == names.size() && names.stream().allMatch(name -> columns.stream().anyMatch(name::equalsIgnoreCase));
    }

    /** @return the name metadata and errors show: the primary key is __pk only as an index */
    public String constraintName() {
        return "__pk".equals(name) ? "PK_" + tableName : name;
    }
}
