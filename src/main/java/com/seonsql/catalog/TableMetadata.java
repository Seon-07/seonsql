package com.seonsql.catalog;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TableMetadata {
    private final String tableName;
    private final List<ColumnDefinition> columns;
    private final Map<String, Integer> columnIndexMap;
    private final List<String> primaryKeyColumns;
    private final List<Integer> pageIds;
    private final List<ForeignKeyDefinition> foreignKeys;
    private final List<IndexDefinition> indexes;
    private long autoIncrementCounter;

    public TableMetadata(
            String tableName,
            List<ColumnDefinition> columns,
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<IndexDefinition> indexes,
            List<Integer> pageIds,
            long autoIncrementCounter
    ) {
        this.tableName = tableName;
        this.columns = new ArrayList<>(columns);
        this.columnIndexMap = new HashMap<>();
        for (int i = 0; i < this.columns.size(); i++) {
            String key = this.columns.get(i).getName().toLowerCase();
            if (this.columnIndexMap.put(key, i) != null) {
                throw new SeonSqlException(SqlState.DUPLICATE_COLUMN, "Duplicate column: " + this.columns.get(i).getName());
            }
        }
        this.primaryKeyColumns = new ArrayList<>(primaryKeyColumns);
        this.foreignKeys = new ArrayList<>(foreignKeys);
        this.indexes = new ArrayList<>(indexes);
        this.pageIds = new ArrayList<>(pageIds);
        this.autoIncrementCounter = autoIncrementCounter;
    }

    public String getTableName() {
        return tableName;
    }

    public List<ColumnDefinition> getColumns() {
        return Collections.unmodifiableList(columns);
    }

    public int getColumnIndex(String colName) {
        Integer idx = columnIndexMap.get(colName.toLowerCase());
        return idx == null ? -1 : idx;
    }

    public ColumnDefinition getColumn(String colName) {
        int idx = getColumnIndex(colName);
        if (idx < 0) {
            throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + colName);
        }
        return columns.get(idx);
    }

    public List<String> getPrimaryKeyColumns() {
        return Collections.unmodifiableList(primaryKeyColumns);
    }

    public List<Integer> getPageIds() {
        return pageIds;
    }

    public void addPageId(int pageId) {
        if (!pageIds.contains(pageId)) {
            pageIds.add(pageId);
        }
    }

    public List<ForeignKeyDefinition> getForeignKeys() {
        return foreignKeys;
    }

    public void addForeignKey(ForeignKeyDefinition fk) {
        foreignKeys.add(fk);
    }

    public List<IndexDefinition> getIndexes() {
        return indexes;
    }

    public void addIndex(IndexDefinition index) {
        indexes.add(index);
    }

    public void removeIndex(String indexName) {
        indexes.removeIf(idx -> idx.getName().equalsIgnoreCase(indexName));
    }

    public void addColumn(ColumnDefinition col) {
        String key = col.getName().toLowerCase();
        if (columnIndexMap.containsKey(key)) {
            throw new SeonSqlException(SqlState.DUPLICATE_COLUMN, "Duplicate column: " + col.getName());
        }
        columnIndexMap.put(key, columns.size());
        columns.add(col);
    }

    public synchronized long getAutoIncrementCounter() {
        return autoIncrementCounter;
    }

    public synchronized long nextAutoIncrement() {
        autoIncrementCounter++;
        return autoIncrementCounter;
    }

    public synchronized void advanceAutoIncrement(long value) {
        if (value > autoIncrementCounter) {
            autoIncrementCounter = value;
        }
    }
}
