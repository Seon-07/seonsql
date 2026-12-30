package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.RandomAccess;

public final class TableMetadata {
    private final String tableName;
    private final List<ColumnDefinition> columns;
    private final Map<String, Integer> columnIndexMap;
    private final List<String> primaryKeyColumns;
    /** The first pageCount elements are the pages in scan order. */
    private int[] pageIds;
    /** Written under the monitor. */
    private volatile int pageCount;
    /** Same pages in ascending order for lookups, or null while pageIds is ascending itself. */
    private int[] sortedPageIds;
    /** True once getPageIds() has handed out pageIds: from then on it may only be appended to. */
    private boolean isPageArrayShared;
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
        this.pageIds = pageIds.stream().mapToInt(Integer::intValue).toArray();
        this.pageCount = this.pageIds.length;
        sortPageIds();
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

    /**
     * The same columns with the upper and lower case of their declaration, which is all the catalog file keeps.
     * @throws SeonSqlException 42703 for an unknown column
     */
    public List<String> declaredNames(List<String> columnNames) {
        return columnNames.stream().map(name -> getColumn(name).getName()).toList();
    }

    public List<String> getPrimaryKeyColumns() {
        return Collections.unmodifiableList(primaryKeyColumns);
    }

    /** @return the pages of this moment in scan order; later changes of the table do not show in the list */
    public synchronized List<Integer> getPageIds() {
        isPageArrayShared = true;
        return new PageIdList(pageIds, pageCount);
    }

    /** Every query asks for it, so it does not wait; pageIdAt may find fewer pages a moment later. */
    public int pageCount() {
        return pageCount;
    }

    public synchronized int pageIdAt(int index) {
        return pageIds[Objects.checkIndex(index, pageCount)];
    }

    /** @return the page added last, or -1 while the table has none */
    public synchronized int lastPageId() {
        return pageCount == 0 ? -1 : pageIds[pageCount - 1];
    }

    /** Rolls the page list and auto-increment counter back to a savepoint mark; pages are only ever appended. */
    public synchronized void resetTo(int pageCount, long autoIncrementCounter) {
        if (this.pageCount > pageCount) {
            this.pageIds = Arrays.copyOf(pageIds, pageCount);
            this.pageCount = pageCount;
            this.isPageArrayShared = false;
            sortPageIds();
        }
        this.autoIncrementCounter = autoIncrementCounter;
    }

    public synchronized void addPageId(int pageId) {
        int found = searchPageId(pageId);
        if (found >= 0) {
            return;
        }
        int[] extended = insertAt(pageIds, pageCount, pageId);
        if (sortedPageIds == null && -found - 1 < pageCount) {
            sortedPageIds = Arrays.copyOf(pageIds, pageCount);
        }
        if (sortedPageIds != null) {
            sortedPageIds = insertAt(sortedPageIds, -found - 1, pageId);
        }
        isPageArrayShared &= extended == pageIds;
        pageIds = extended;
        pageCount++;
    }

    public synchronized boolean hasPageId(int pageId) {
        return searchPageId(pageId) >= 0;
    }

    public synchronized void removePageId(int pageId) {
        int found = searchPageId(pageId);
        if (found < 0) {
            return;
        }
        int at = found;
        if (sortedPageIds != null) {
            at = pageCount - 1;
            while (pageIds[at] != pageId) {
                at--;
            }
            System.arraycopy(sortedPageIds, found + 1, sortedPageIds, found, pageCount - found - 1);
        }
        if (isPageArrayShared) {
            pageIds = pageIds.clone();
            isPageArrayShared = false;
        }
        System.arraycopy(pageIds, at + 1, pageIds, at, pageCount - at - 1);
        pageCount--;
    }

    /** @return the position in the ascending order, or -(position to insert at) - 1 */
    private int searchPageId(int pageId) {
        return Arrays.binarySearch(sortedPageIds == null ? pageIds : sortedPageIds, 0, pageCount, pageId);
    }

    /** @return ids itself when it had room, so that a list handed out keeps its elements when at is the end */
    private int[] insertAt(int[] ids, int at, int pageId) {
        int[] target = pageCount < ids.length ? ids : Arrays.copyOf(ids, Math.max(4, pageCount + pageCount / 2));
        System.arraycopy(target, at, target, at + 1, pageCount - at);
        target[at] = pageId;
        return target;
    }

    private void sortPageIds() {
        int[] sorted = Arrays.copyOf(pageIds, pageCount);
        Arrays.sort(sorted);
        sortedPageIds = Arrays.equals(sorted, 0, pageCount, pageIds, 0, pageCount) ? null : sorted;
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

    /** The first pages of an array of which only later elements still change. */
    private static final class PageIdList extends AbstractList<Integer> implements RandomAccess {
        private final int[] ids;
        private final int size;

        PageIdList(int[] ids, int size) {
            this.ids = ids;
            this.size = size;
        }

        @Override
        public Integer get(int index) {
            return ids[Objects.checkIndex(index, size)];
        }

        @Override
        public int size() {
            return size;
        }
    }
}
