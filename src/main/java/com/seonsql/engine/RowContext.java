package com.seonsql.engine;

import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.type.DataType;
import com.seonsql.type.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class RowContext {
    public record ColumnSlot(String tableName, String alias, String columnName, DataType type, boolean nullable, int index) {
    }

    public static final class SchemaLayout {
        private final List<ColumnSlot> slots = new ArrayList<>();
        private final Map<String, Integer> qualifiedIndex = new HashMap<>();
        private final Map<String, Integer> unqualifiedIndex = new HashMap<>();

        public void addTable(String tableName, String alias, List<ColumnDefinition> columns) {
            for (ColumnDefinition col : columns) {
                int idx = slots.size();
                ColumnSlot slot = new ColumnSlot(tableName, alias, col.getName(), col.getType(), col.isNullable(), idx);
                slots.add(slot);
                String colLower = col.getName().toLowerCase();
                qualifiedIndex.put(tableName.toLowerCase() + "." + colLower, idx);
                if (alias != null && !alias.isEmpty()) {
                    qualifiedIndex.put(alias.toLowerCase() + "." + colLower, idx);
                }
                unqualifiedIndex.putIfAbsent(colLower, idx);
            }
        }

        public List<ColumnSlot> getSlots() {
            return slots;
        }

        public int size() {
            return slots.size();
        }

        public int resolve(String qualifier, String columnName) {
            String colLower = columnName.toLowerCase();
            if (qualifier != null && !qualifier.isEmpty()) {
                Integer idx = qualifiedIndex.get(qualifier.toLowerCase() + "." + colLower);
                if (idx != null) {
                    return idx;
                }
                throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + qualifier + "." + columnName);
            }
            Integer idx = unqualifiedIndex.get(colLower);
            if (idx != null) {
                return idx;
            }
            throw new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + columnName);
        }

        public List<ColumnSlot> getSlotsForQualifier(String qualifier) {
            if (qualifier == null) {
                return slots;
            }
            String q = qualifier.toLowerCase();
            List<ColumnSlot> result = new ArrayList<>();
            for (ColumnSlot slot : slots) {
                if (slot.tableName().equalsIgnoreCase(q) || (slot.alias() != null && slot.alias().equalsIgnoreCase(q))) {
                    result.add(slot);
                }
            }
            return result;
        }
    }

    private final SchemaLayout layout;
    private final Value[] values;

    public RowContext(SchemaLayout layout, Value[] values) {
        this.layout = layout;
        this.values = values;
    }

    public SchemaLayout getLayout() {
        return layout;
    }

    public Value[] getValues() {
        return values;
    }

    public Value get(String qualifier, String columnName) {
        int idx = layout.resolve(qualifier, columnName);
        return values[idx];
    }

    public Value getAt(int index) {
        return values[index];
    }
}
