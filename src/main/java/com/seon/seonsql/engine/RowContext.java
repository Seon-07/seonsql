package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RowContext {
    public record ColumnSlot(String tableName, String alias, String columnName, DataType type, boolean nullable, int index) {
    }

    public static final class SchemaLayout {
        static final String ROW_ID = "_rowid_";

        private final List<ColumnSlot> slots = new ArrayList<>();
        /** Per slot, both in lower case. */
        private final List<String> qualifiers = new ArrayList<>();
        private final List<String> names = new ArrayList<>();
        /** Slots of each name in order; most statements look up too few names to pay for it, so null at first. */
        private Map<String, List<Integer>> slotsByName;
        private int lookups;
        private boolean hasDerivedTable;
        /** Slots of _rowid_, which * leaves out; null for none. */
        private BitSet rowIds;

        /** An alias hides the table name (standard scoping), so t.col can reach an outer t past "FROM t t2". */
        public void addTable(String tableName, String alias, List<ColumnDefinition> columns) {
            String qualifier = (alias != null && !alias.isEmpty() ? alias : tableName).toLowerCase();
            for (ColumnDefinition col : columns) {
                int idx = slots.size();
                ColumnSlot slot = new ColumnSlot(tableName, alias, col.getName(), col.getType(), col.isNullable(), idx);
                slots.add(slot);
                qualifiers.add(qualifier);
                names.add(col.getName().toLowerCase());
            }
            slotsByName = null;
        }

        /** @param hasRowId true to add one more slot for _rowid_, unless the table has a column of that name */
        void addTable(TableMetadata table, String alias, boolean hasRowId) {
            addTable(table.getTableName(), alias, table.getColumns());
            if (hasRowId && table.getColumnIndex(ROW_ID) < 0) {
                rowIds = rowIds == null ? new BitSet() : rowIds;
                rowIds.set(slots.size());
                slots.add(new ColumnSlot(table.getTableName(), alias, ROW_ID, DataType.BIGINT, false, slots.size()));
                qualifiers.add(qualifiers.get(qualifiers.size() - 1));
                names.add(ROW_ID);
            }
        }

        boolean isRowId(int slot) {
            return rowIds != null && slot >= 0 && rowIds.get(slot);
        }

        /** @return true when the rows of the table added last have their _rowid_ behind the columns */
        boolean endsWithRowId() {
            return rowIds != null && rowIds.length() == slots.size();
        }

        void addDerivedColumn(String alias, String name, DataType type, boolean nullable) {
            slots.add(new ColumnSlot("", alias, name, type, nullable, slots.size()));
            qualifiers.add(alias == null ? "" : alias.toLowerCase());
            names.add(name.toLowerCase());
            slotsByName = null;
            hasDerivedTable = true;
        }

        /** @return true when columns of one table may share a name, or a table may have no name */
        boolean hasDerivedTable() {
            return hasDerivedTable;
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

        /**
         * A bare name means the first table that has it, a qualifier used twice the last table.
         * @return the slot index, or -1 when this layout has no such column
         */
        public int tryResolve(String qualifier, String columnName) {
            String name = columnName.toLowerCase();
            String table = qualifier == null || qualifier.isEmpty() ? null : qualifier.toLowerCase();
            if (slotsByName == null && ++lookups <= 8) {
                if (table == null) {
                    return names.indexOf(name);
                }
                for (int i = names.size() - 1; i >= 0; i--) {
                    if (names.get(i).equals(name) && qualifiers.get(i).equals(table)) {
                        return i;
                    }
                }
                return -1;
            }
            if (slotsByName == null) {
                slotsByName = new HashMap<>();
                for (int i = 0; i < names.size(); i++) {
                    slotsByName.computeIfAbsent(names.get(i), k -> new ArrayList<>(1)).add(i);
                }
            }
            List<Integer> found = slotsByName.getOrDefault(name, List.of());
            if (table == null) {
                return found.isEmpty() ? -1 : found.get(0);
            }
            for (int i = found.size() - 1; i >= 0; i--) {
                if (qualifiers.get(found.get(i)).equals(table)) {
                    return found.get(i);
                }
            }
            return -1;
        }

        /** Adds each slot the name may stand for while tables are still being joined: a qualifier used twice is not settled. */
        void addSlots(String qualifier, String columnName, BitSet found) {
            int last = tryResolve(qualifier, columnName);
            if (last < 0) {
                return;
            }
            found.set(last);
            for (int i = 0; qualifier != null && i < last; i++) {
                if (names.get(i).equals(names.get(last)) && qualifiers.get(i).equals(qualifiers.get(last))) {
                    found.set(i);
                }
            }
        }

        /** @return what * stands for, or qualifier.* */
        public List<ColumnSlot> getSlotsForQualifier(String qualifier) {
            if (qualifier == null) {
                return rowIds == null ? slots : slots.stream().filter(slot -> !rowIds.get(slot.index())).toList();
            }
            String q = qualifier.toLowerCase();
            List<ColumnSlot> result = new ArrayList<>();
            for (ColumnSlot slot : slots) {
                String visible = slot.alias() != null && !slot.alias().isEmpty() ? slot.alias() : slot.tableName();
                if (visible.equalsIgnoreCase(q) && !isRowId(slot.index())) {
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
                return ctx.getAt(idx);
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

    /** @return the type of the column that get would read, or null when there is none */
    DataType typeOf(String qualifier, String columnName) {
        for (RowContext ctx = this; ctx != null; ctx = ctx.parent) {
            int idx = ctx.layout.tryResolve(qualifier, columnName);
            if (idx >= 0) {
                return ctx.layout.getSlots().get(idx).type();
            }
        }
        return null;
    }

    private static SeonSqlException columnNotFound(String qualifier, String columnName) {
        String name = qualifier != null && !qualifier.isEmpty() ? qualifier + "." + columnName : columnName;
        return new SeonSqlException(SqlState.COLUMN_NOT_FOUND, "Column not found: " + name);
    }

    /** @throws IllegalStateException for a column the reader of the row left out */
    public Value getAt(int index) {
        Value v = values[index];
        if (v == null) {
            throw new IllegalStateException("Column was not read: " + layout.getSlots().get(index).columnName());
        }
        return v;
    }
}
