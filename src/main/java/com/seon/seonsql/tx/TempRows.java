package com.seon.seonsql.tx;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The rows one transaction has in global temporary tables. They are only in memory and go with the transaction. */
public final class TempRows {
    /** @param before what the place held, null when the change added it */
    private record Change(Table table, int place, Value[] before) {
    }

    /** By the definition itself: a table dropped and created again has other rows. */
    private final Map<TableMetadata, Table> tables = new IdentityHashMap<>();
    private final List<Change> undoLog = new ArrayList<>();
    private int statementMark;
    private long heldBytes;

    /** @param rowBytes estimated size of a row without its values */
    public Table open(TableMetadata definition, long rowBytes) {
        return tables.computeIfAbsent(definition, d -> new Table(d, rowBytes));
    }

    /** @return estimated memory of the rows and of the older ones a rollback needs */
    public long heldBytes() {
        return heldBytes;
    }

    int undoMark() {
        return undoLog.size();
    }

    /** @param isUndoKept true while there is a savepoint to go back to */
    public void endStatement(boolean isSuccess, boolean isUndoKept) {
        if (undoLog.size() == statementMark) {
            return;
        }
        if (!isSuccess) {
            undo(statementMark);
        }
        if (!isUndoKept) {
            undoLog.clear();
            heldBytes = 0;
            for (Table table : tables.values()) {
                if (table.live * 2 < table.rows.size()) {
                    table.closeGaps();
                }
                heldBytes += table.rows.size() * table.rowBytes + table.valueBytes;
            }
        }
        statementMark = undoLog.size();
    }

    /** Takes back every change since mark, the latest first. */
    public void undo(int mark) {
        for (int i = undoLog.size() - 1; i >= mark; i--) {
            Change change = undoLog.remove(i);
            Table table = change.table();
            heldBytes -= table.rowBytes + table.bytesOf(table.row(change.place()));
            table.put(change.place(), change.before());
            if (change.before() == null) {
                table.rows.remove(change.place());
            } else if (table.keyColumns.length > 0) {
                table.places.put(table.keyOf(change.before()), change.place());
            }
        }
        statementMark = undoLog.size();
    }

    /** Rows in the order they were added. A row keeps its place, and a deleted one leaves it empty. */
    public final class Table {
        private final int[] keyColumns;
        /** Columns whose values have a size of their own. */
        private final int[] sizedColumns;
        private final long rowBytes;
        private final List<Value[]> rows = new ArrayList<>();
        /** By primary key; empty when the table has none. */
        private final Map<Object, Integer> places = new HashMap<>();
        private int live;
        /** Of the rows as they are now, without the older ones. */
        private long valueBytes;
        private long lastIdentity;

        private Table(TableMetadata definition, long rowBytes) {
            this.keyColumns = definition.getPrimaryKeyColumns().stream().mapToInt(definition::getColumnIndex).toArray();
            int[] sized = new int[definition.getColumns().size()];
            int count = 0;
            for (int i = 0; i < sized.length; i++) {
                DataType type = definition.getColumns().get(i).getType();
                if (type == DataType.VARCHAR || type == DataType.BINARY) {
                    sized[count++] = i;
                }
            }
            this.sizedColumns = Arrays.copyOf(sized, count);
            this.rowBytes = rowBytes;
        }

        /** @param row null for a deleted one; @return estimated size of its values */
        public long bytesOf(Value[] row) {
            long bytes = 0;
            for (int i = 0; row != null && i < sizedColumns.length; i++) {
                bytes += row[sizedColumns[i]].contentBytes();
            }
            return bytes;
        }

        /** @return number of places, those of deleted rows included */
        public int size() {
            return rows.size();
        }

        /** @return the row, which must not be changed, or null when it is deleted */
        public Value[] row(int place) {
            return rows.get(place);
        }

        /** @return a list of its own, which later changes do not reach */
        public List<Value[]> copyRows() {
            List<Value[]> copy = new ArrayList<>(rows);
            if (live < copy.size()) {
                copy.removeIf(Objects::isNull);
            }
            return copy;
        }

        /** @param key one value per column of the primary key; @return the place of its row, or -1 */
        public int find(Value[] key) {
            return places.getOrDefault(key.length == 1 ? key[0] : Arrays.asList(key), -1);
        }

        public long nextIdentity() {
            return ++lastIdentity;
        }

        public void skipIdentity(long used) {
            lastIdentity = Math.max(lastIdentity, used);
        }

        /**
         * Replaces, adds (places from size() on) or deletes (null) rows; keys are compared when all are written.
         * @return the key values of a row that another one has too, else null; the statement must fail then
         */
        public Value[] write(List<Integer> at, List<Value[]> after) {
            for (int i = 0; i < after.size(); i++) {
                int place = at.get(i);
                undoLog.add(new Change(this, place, place == rows.size() ? null : rows.get(place)));
                heldBytes += rowBytes + bytesOf(after.get(i));
                put(place, after.get(i));
            }
            for (int i = 0; i < after.size() && keyColumns.length > 0; i++) {
                Value[] row = after.get(i);
                if (row != null && places.putIfAbsent(keyOf(row), at.get(i)) != null) {
                    return Arrays.stream(keyColumns).mapToObj(column -> row[column]).toArray(Value[]::new);
                }
            }
            return null;
        }

        private void closeGaps() {
            rows.removeIf(Objects::isNull);
            places.clear();
            for (int i = 0; i < rows.size() && keyColumns.length > 0; i++) {
                places.put(keyOf(rows.get(i)), i);
            }
        }

        /** Leaves the key of the new row to the caller. */
        private void put(int place, Value[] row) {
            Value[] old = place == rows.size() ? null : rows.get(place);
            if (old != null && keyColumns.length > 0) {
                places.remove(keyOf(old), place);
            }
            live += (row == null ? 0 : 1) - (old == null ? 0 : 1);
            valueBytes += bytesOf(row) - bytesOf(old);
            if (place == rows.size()) {
                rows.add(row);
            } else {
                rows.set(place, row);
            }
        }

        private Object keyOf(Value[] row) {
            if (keyColumns.length == 1) {
                return row[keyColumns[0]];
            }
            Value[] key = new Value[keyColumns.length];
            for (int i = 0; i < key.length; i++) {
                key[i] = row[keyColumns[i]];
            }
            return Arrays.asList(key);
        }
    }
}
