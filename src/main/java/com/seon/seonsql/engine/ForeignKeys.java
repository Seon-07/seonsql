package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ForeignKeyDefinition;
import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.index.BPlusTree;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The foreign keys of a database with their columns and indexes looked up, kept until the schema changes.
 * @implNote callers hold the writer permit, so no other transaction changes the schema while they read or fill the maps
 */
final class ForeignKeys {
    private final SeonDatabase db;
    private final Map<TableMetadata, List<OutgoingKey>> outgoing = new ConcurrentHashMap<>();
    private final Map<TableMetadata, List<IncomingKey>> incoming = new ConcurrentHashMap<>();

    ForeignKeys(SeonDatabase db) {
        this.db = db;
    }

    void clear() {
        outgoing.clear();
        incoming.clear();
    }

    enum FkScope {
        OTHER_TABLES,
        SELF
    }

    /**
     * Where the rows with certain values in some columns are, looked up once per schema.
     * @param types of the columns, but BINARY for a VARCHAR when the other side of the foreign key is BINARY
     * @param isTextOfBytes true when there is such a VARCHAR
     * @param index lower-case name of an index that starts with exactly these columns in any order, or null
     * @param order for each of these index columns its place in columns, or null when it is the same
     */
    record KeyLookup(TableMetadata table, int[] columns, DataType[] types, boolean isTextOfBytes, String index, int[] order) {
        /** @return the key made of rowColumns of a row of any table, with the types of this one, null for a text that no BINARY equals */
        IndexKey keyFrom(Value[] row, int[] rowColumns) {
            Value[] key = new Value[types.length];
            for (int i = 0; i < key.length; i++) {
                Value v = row[rowColumns[i]];
                if (types[i] == DataType.BINARY && v.getType() == DataType.VARCHAR) {
                    v = v.textAsBytes();
                    if (v.getType() == DataType.VARCHAR) {
                        return null;
                    }
                }
                key[i] = Value.coerce(v, types[i]);
            }
            return new IndexKey(key);
        }

        /** @return the value of a row of this table for a place in the key, still a text when no BINARY equals it */
        Value valueOf(RowReader row, int i) {
            Value v = row.value(columns[i]);
            return isTextOfBytes && types[i] == DataType.BINARY ? v.textAsBytes() : v;
        }

        /** @return a key of the other side of a foreign key with the types of this one */
        IndexKey keyFrom(IndexKey other) {
            Value[] key = new Value[types.length];
            for (int i = 0; i < key.length; i++) {
                key[i] = Value.coerce(other.getValues()[i], types[i]);
            }
            return new IndexKey(key);
        }

        List<BPlusTree.KeyRange> indexRanges(BPlusTree tree, IndexKey key) {
            IndexKey bound = key;
            if (order != null || isTextOfBytes) {
                Value[] ordered = new Value[columns.length];
                for (int i = 0; i < ordered.length; i++) {
                    int place = order == null ? i : order[i];
                    ordered[i] = Value.coerce(key.getValues()[place], table.getColumns().get(columns[place]).getType());
                }
                bound = new IndexKey(ordered);
            }
            return isTextOfBytes ? IndexPlanner.textRanges(tree, bound) : List.of(new BPlusTree.KeyRange(bound, true, bound, true));
        }

        boolean isAt(RowReader row, IndexKey key) {
            for (int i = 0; i < columns.length; i++) {
                Value v = row.value(columns[i]);
                if (v.isNull() || v.compareTo(key.getValues()[i]) != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    /** A foreign key of child with its columns looked up. */
    record OutgoingKey(ForeignKeyDefinition fk, TableMetadata child, int[] columns, KeyLookup parent, FkScope scope) {
    }

    /** @param isParentUnique false only for target columns that never had a unique key, as in a legacy catalog */
    record IncomingKey(ForeignKeyDefinition fk, KeyLookup child, KeyLookup parent, boolean isParentUnique) {
    }

    /** @param others columns of the table at the other side of the foreign key */
    private static KeyLookup keyLookup(TableMetadata table, int[] columns, TableMetadata other, int[] others, List<IndexDefinition> indexes) {
        DataType[] types = new DataType[columns.length];
        boolean isTextOfBytes = false;
        for (int i = 0; i < types.length; i++) {
            types[i] = table.getColumns().get(columns[i]).getType();
            if (types[i] == DataType.VARCHAR && other.getColumns().get(others[i]).getType() == DataType.BINARY) {
                types[i] = DataType.BINARY;
                isTextOfBytes = true;
            }
        }
        for (IndexDefinition def : indexes) {
            if (def.getColumns().size() < columns.length) {
                continue;
            }
            int[] order = new int[columns.length];
            boolean isUsable = true;
            boolean isSameOrder = true;
            for (int i = 0; i < order.length && isUsable; i++) {
                int column = table.getColumnIndex(def.getColumns().get(i));
                while (order[i] < columns.length && columns[order[i]] != column) {
                    order[i]++;
                }
                isUsable = order[i] < columns.length;
                isSameOrder &= order[i] == i;
            }
            if (isUsable) {
                return new KeyLookup(table, columns, types, isTextOfBytes, def.getName().toLowerCase(), isSameOrder ? null : order);
            }
        }
        return new KeyLookup(table, columns, types, isTextOfBytes, null, null);
    }

    /** @return the positions of the columns, or null when the table lacks one */
    private static int[] positionsOf(TableMetadata table, List<String> columnNames) {
        int[] positions = columnNames.stream().mapToInt(table::getColumnIndex).toArray();
        return Arrays.stream(positions).anyMatch(p -> p < 0) ? null : positions;
    }

    /** The foreign keys of child; one whose parent does not exist yet is left out, because nothing can be checked. */
    List<OutgoingKey> outgoing(TableMetadata child) {
        return child.getForeignKeys().isEmpty() ? List.of() : outgoing.computeIfAbsent(child, k -> child.getForeignKeys().stream()
                .filter(fk -> db.getCatalog().hasTable(fk.getReferencedTable()))
                .map(fk -> lookUp(child, fk))
                .filter(Objects::nonNull)
                .toList());
    }

    /** Foreign keys of every table (this one included) that reference parent. */
    List<IncomingKey> incoming(TableMetadata parent) {
        return incoming.computeIfAbsent(parent, this::findIncoming);
    }

    /** @return null when a column is missing, which only a legacy catalog can have */
    OutgoingKey lookUp(TableMetadata child, ForeignKeyDefinition fk) {
        TableMetadata parent = db.getCatalog().getTable(fk.getReferencedTable());
        int[] columns = positionsOf(child, fk.getColumnNames());
        int[] parentColumns = positionsOf(parent, fk.referencedColumnsIn(parent));
        if (columns == null || parentColumns == null || columns.length != parentColumns.length) {
            return null;
        }
        return new OutgoingKey(fk, child, columns, keyLookup(parent, parentColumns, child, columns, db.collectEffectiveIndexes(parent)),
                parent == child ? FkScope.SELF : FkScope.OTHER_TABLES);
    }

    private List<IncomingKey> findIncoming(TableMetadata parent) {
        List<IncomingKey> result = new ArrayList<>();
        List<IndexDefinition> parentIndexes = null;
        for (TableMetadata child : db.getCatalog().getAllTables()) {
            for (ForeignKeyDefinition fk : child.getForeignKeys()) {
                if (!fk.getReferencedTable().equalsIgnoreCase(parent.getTableName())) {
                    continue;
                }
                List<String> parentNames = fk.referencedColumnsIn(parent);
                int[] parentColumns = positionsOf(parent, parentNames);
                int[] columns = positionsOf(child, fk.getColumnNames());
                if (columns == null || parentColumns == null || columns.length != parentColumns.length) {
                    continue;
                }
                parentIndexes = parentIndexes == null ? db.collectEffectiveIndexes(parent) : parentIndexes;
                result.add(new IncomingKey(fk, keyLookup(child, columns, parent, parentColumns, db.collectEffectiveIndexes(child)),
                        keyLookup(parent, parentColumns, child, columns, parentIndexes),
                        parentIndexes.stream().anyMatch(def -> def.isUnique() && def.hasExactly(parentNames))));
            }
        }
        return result;
    }
}
