package com.seonsql.catalog;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class TableMetadata {
    private final String tableName;
    private final List<ColumnDefinition> columns;
    private final Map<String, Integer> columnIndexMap;
    private final List<String> primaryKeyColumns;
    private final List<Integer> pageIds;
    /** Same content as pageIds, for lookups that must not grow with the table. */
    private final Set<Integer> pageIdSet;
    private final List<ForeignKeyDefinition> foreignKeys;
    private final List<IndexDefinition> indexes;
    private final List<CheckConstraint> checks;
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
        this(tableName, columns, primaryKeyColumns, foreignKeys, indexes, List.of(), pageIds, autoIncrementCounter);
    }

    public TableMetadata(
            String tableName,
            List<ColumnDefinition> columns,
            List<String> primaryKeyColumns,
            List<ForeignKeyDefinition> foreignKeys,
            List<IndexDefinition> indexes,
            List<CheckConstraint> checks,
            List<Integer> pageIds,
            long autoIncrementCounter
    ) {
        this.tableName = tableName;
        this.columns = new ArrayList<>(columns);
        this.columnIndexMap = new HashMap<>();
        rebuildColumnIndex();
        this.primaryKeyColumns = new ArrayList<>(primaryKeyColumns);
        this.foreignKeys = new ArrayList<>(foreignKeys);
        this.indexes = new ArrayList<>(indexes);
        this.checks = new ArrayList<>(checks);
        this.pageIds = new ArrayList<>(pageIds);
        this.pageIdSet = new HashSet<>(pageIds);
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

    public synchronized List<Integer> getPageIds() {
        return List.copyOf(pageIds);
    }

    public synchronized int pageCount() {
        return pageIds.size();
    }

    public synchronized int pageIdAt(int index) {
        return pageIds.get(index);
    }

    /** @return the page added last, or -1 while the table has none */
    public synchronized int lastPageId() {
        return pageIds.isEmpty() ? -1 : pageIds.get(pageIds.size() - 1);
    }

    /** Rolls the page list and auto-increment counter back to a savepoint mark; pages are only ever appended. */
    public synchronized void resetTo(int pageCount, long autoIncrementCounter) {
        if (pageIds.size() > pageCount) {
            List<Integer> dropped = pageIds.subList(pageCount, pageIds.size());
            dropped.forEach(pageIdSet::remove);
            dropped.clear();
        }
        this.autoIncrementCounter = autoIncrementCounter;
    }

    public synchronized void addPageId(int pageId) {
        if (pageIdSet.add(pageId)) {
            pageIds.add(pageId);
        }
    }

    public synchronized boolean hasPageId(int pageId) {
        return pageIdSet.contains(pageId);
    }

    public synchronized void removePageId(int pageId) {
        if (pageIdSet.remove(pageId)) {
            pageIds.remove(Integer.valueOf(pageId));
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

    public List<CheckConstraint> getChecks() {
        return Collections.unmodifiableList(checks);
    }

    public void addCheck(CheckConstraint check) {
        checks.add(check);
    }

    public boolean removeCheck(String name) {
        return checks.removeIf(c -> c.name().equalsIgnoreCase(name));
    }

    /** Removes the column definition only; callers rewrite the stored rows. */
    public void dropColumn(String colName) {
        int idx = getColumnIndex(colName);
        if (idx < 0) {
            throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + colName);
        }
        columns.remove(idx);
        rebuildColumnIndex();
    }

    /** Replaces the definition of the column with the same name; callers make sure the stored values still fit. */
    public void replaceColumn(ColumnDefinition col) {
        int idx = getColumnIndex(col.getName());
        if (idx < 0) {
            throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + col.getName());
        }
        columns.set(idx, col);
    }

    public void setPrimaryKey(List<String> pkColumns) {
        primaryKeyColumns.clear();
        primaryKeyColumns.addAll(pkColumns);
        for (int i = 0; i < columns.size(); i++) {
            ColumnDefinition col = columns.get(i);
            if (pkColumns.stream().anyMatch(pk -> pk.equalsIgnoreCase(col.getName()))) {
                columns.set(i, col.withPrimaryKey(true));
            }
        }
    }

    public void removeForeignKeysTo(String referencedTable) {
        foreignKeys.removeIf(fk -> fk.getReferencedTable().equalsIgnoreCase(referencedTable));
    }

    private void rebuildColumnIndex() {
        columnIndexMap.clear();
        for (int i = 0; i < columns.size(); i++) {
            String key = columns.get(i).getName().toLowerCase();
            if (columnIndexMap.put(key, i) != null) {
                throw new SeonSqlException(SqlState.DUPLICATE_COLUMN, "Duplicate column: " + columns.get(i).getName());
            }
        }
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

    /** Restores autoIncrementCounter only if no later transaction has advanced it further. */
    public synchronized void rollbackAutoIncrementIfMatches(long expectedCurrent, long previous) {
        if (autoIncrementCounter == expectedCurrent) {
            autoIncrementCounter = previous;
        }
    }
}
