package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RowContext {
    public record ColumnSlot(String tableName, String alias, String columnName, DataType type, boolean nullable, int index) {
    }

    public static final class SchemaLayout {
        private final List<ColumnSlot> slots = new ArrayList<>();
        private final Map<String, Integer> qualifiedIndex = new HashMap<>();
        private final Map<String, Integer> unqualifiedIndex = new HashMap<>();

        /** An alias hides the table name (standard scoping), so t.col can reach an outer t past "FROM t t2". */
        public void addTable(String tableName, String alias, List<ColumnDefinition> columns) {
            String qualifier = (alias != null && !alias.isEmpty() ? alias : tableName).toLowerCase();
            for (ColumnDefinition col : columns) {
                int idx = slots.size();
                ColumnSlot slot = new ColumnSlot(tableName, alias, col.getName(), col.getType(), col.isNullable(), idx);
                slots.add(slot);
                String colLower = col.getName().toLowerCase();
                qualifiedIndex.put(qualifier + "." + colLower, idx);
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
            int idx = tryResolve(qualifier, columnName);
            if (idx < 0) {
                throw columnNotFound(qualifier, columnName);
            }
            return idx;
        }

        /** @return the slot index, or -1 when this layout has no such column */
        public int tryResolve(String qualifier, String columnName) {
            String colLower = columnName.toLowerCase();
            Integer idx = qualifier != null && !qualifier.isEmpty()
                    ? qualifiedIndex.get(qualifier.toLowerCase() + "." + colLower)
                    : unqualifiedIndex.get(colLower);
            return idx == null ? -1 : idx;
        }

        public List<ColumnSlot> getSlotsForQualifier(String qualifier) {
            if (qualifier == null) {
                return slots;
            }
            String q = qualifier.toLowerCase();
            List<ColumnSlot> result = new ArrayList<>();
            for (ColumnSlot slot : slots) {
                String visible = slot.alias() != null && !slot.alias().isEmpty() ? slot.alias() : slot.tableName();
                if (visible.equalsIgnoreCase(q)) {
                    result.add(slot);
                }
            }
            return result;
        }
    }

    private static final SchemaLayout EMPTY_LAYOUT = new SchemaLayout();
    private static final Value[] NO_VALUES = new Value[0];

    private final SchemaLayout layout;
    private final Value[] values;
    /** Enclosing scope searched when this row has no such column; null at the top level. */
    private final RowContext parent;
    private final boolean boundary;
    private boolean outerAccessed;
    /** (qualifier, column) pairs looked up past this boundary, in first-use order; null until one is. */
    private Set<List<String>> outerRefs;

    public RowContext(SchemaLayout layout, Value[] values) {
        this(layout, values, null);
    }

    public RowContext(SchemaLayout layout, Value[] values, RowContext parent) {
        this(layout, values, parent, false);
    }

    private RowContext(SchemaLayout layout, Value[] values, RowContext parent, boolean boundary) {
        this.layout = layout;
        this.values = values;
        this.parent = parent;
        this.boundary = boundary;
    }

    /**
     * Scope between a subquery and the row of its enclosing query (null when there is none).
     * Records whether any lookup went past it, which is what makes the subquery correlated.
     */
    public static RowContext boundary(RowContext outer) {
        return new RowContext(EMPTY_LAYOUT, NO_VALUES, outer, true);
    }

    public boolean wasOuterAccessed() {
        return outerAccessed;
    }

    public Set<List<String>> getOuterRefs() {
        return outerRefs == null ? Set.of() : outerRefs;
    }

    public SchemaLayout getLayout() {
        return layout;
    }

    public Value[] getValues() {
        return values;
    }

    /** Resolves innermost first, then outward through enclosing queries (standard scoping). */
    public Value get(String qualifier, String columnName) {
        for (RowContext ctx = this; ctx != null; ctx = ctx.parent) {
            if (ctx.boundary) {
                ctx.outerAccessed = true;
                if (ctx.outerRefs == null) {
                    ctx.outerRefs = new LinkedHashSet<>();
                }
                ctx.outerRefs.add(Arrays.asList(qualifier, columnName));
                continue;
            }
            int idx = ctx.layout.tryResolve(qualifier, columnName);
            if (idx >= 0) {
                return ctx.values[idx];
            }
        }
        throw columnNotFound(qualifier, columnName);
    }

    /** Same lookup as get without reading a value or marking boundaries. */
    public boolean canResolve(String qualifier, String columnName) {
        for (RowContext ctx = this; ctx != null; ctx = ctx.parent) {
            if (!ctx.boundary && ctx.layout.tryResolve(qualifier, columnName) >= 0) {
                return true;
            }
        }
        return false;
    }

    private static SeonSqlException columnNotFound(String qualifier, String columnName) {
        String name = qualifier != null && !qualifier.isEmpty() ? qualifier + "." + columnName : columnName;
        return new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + name);
    }

    public Value getAt(int index) {
        return values[index];
    }
}
