package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.index.BPlusTree;
import com.seon.seonsql.index.BPlusTree.KeyRange;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Chooses the index a table is read through and turns conditions into key ranges. */
final class IndexPlanner {
    /** Rank of a scan that finds at most one row version chain or nothing at all. */
    private static final int BEST_RANK = Integer.MAX_VALUE;
    /** Indexes that all have more matching entries than this are compared by rank. */
    private static final int MAX_COUNTED_ENTRIES = 4096;
    /** An IN subquery is looked up in the index when it leaves at most one in this many rows of the table. */
    private static final int SUBQUERY_RATIO = 8;
    /** A smaller table is read whole rather than running a subquery that may turn out to depend on its rows. */
    private static final int MIN_SUBQUERY_ENTRIES = 64;
    /** OR and implied conditions use an index for at most one in this many entries; past that a scan is cheaper. */
    private static final int SCAN_RATIO = 4;
    /** So few entries are read by an index whatever the size of the table. */
    private static final int MIN_SCANNED_ENTRIES = 100;
    /** Reading a table of fewer rows once takes less time than finding out which of them matter. */
    private static final int MIN_NARROWED_ENTRIES = 16;

    private final SeonDatabase db;

    IndexPlanner(SeonDatabase db) {
        this.db = db;
    }

    /**
     * Entries of ranges cover every row that can match; the caller still evaluates WHERE on each.
     * @param isKeyOrdered false to return rows in heap order, as the scan did before the index was usable
     * @param rows the places of all rows that can match, in heap order, when they are known without an index; else null
     * @param order key ordered scan whose order the rows are returned in, null for the order of this one
     */
    record IndexScan(BPlusTree tree, List<KeyRange> ranges, boolean isKeyOrdered, int rank, List<RecordId> rows, IndexScan order) {
        IndexScan(BPlusTree tree, List<KeyRange> ranges, boolean isKeyOrdered, int rank) {
            this(tree, ranges, isKeyOrdered, rank, null, null);
        }

        /** @return true when it finds so few rows that no other condition can leave out many more */
        boolean isBest() {
            return rank == BEST_RANK;
        }

        static IndexScan ofRows(List<RecordId> rows) {
            return new IndexScan(null, List.of(), false, BEST_RANK, rows, null);
        }

        List<RecordId> rids() {
            if (rows != null) {
                return rows;
            }
            if (order != null) {
                List<RecordId> own = new IndexScan(tree, ranges, false, rank).rids();
                if (order.ranges.size() == 1 && order.ranges.get(0).low() == order.ranges.get(0).high()) {
                    // entries of one key run from the highest RID to the lowest
                    Collections.reverse(own);
                    return own;
                }
                Set<RecordId> wanted = new HashSet<>(own);
                List<RecordId> ordered = order.rids();
                ordered.removeIf(rid -> !wanted.contains(rid));
                return ordered;
            }
            List<RecordId> rids = new ArrayList<>();
            for (KeyRange range : ranges) {
                rids.addAll(tree.read(range, null, false, Integer.MAX_VALUE).rids());
            }
            // IN may name a key twice
            List<RecordId> unique = ranges.size() > 1 ? new ArrayList<>(new LinkedHashSet<>(rids)) : rids;
            if (!isKeyOrdered) {
                unique.sort(null);
            }
            return unique;
        }

        /** @return number of entries, or limit + 1 when there are more */
        int countUpTo(int limit) {
            if (rows != null) {
                return Math.min(rows.size(), limit + 1);
            }
            int found = 0;
            for (KeyRange range : ranges) {
                found += tree.countUpTo(range, limit - found);
                if (found > limit) {
                    return limit + 1;
                }
            }
            return found;
        }
    }

    /**
     * Index whose entries are in the order of an ORDER BY.
     * @param slots table columns of the index; they and the RID order the rows ORDER BY leaves tied
     * @param isReadable false while the index has a NULL at the other end than ORDER BY wants it
     * @param hasTies false when ORDER BY leaves no two rows tied
     */
    record SortedScan(
            BPlusTree tree,
            KeyRange range,
            boolean isDescending,
            List<Integer> slots,
            boolean isReadable,
            boolean hasTies,
            int rank
    ) {
        int compare(Value[] left, RecordId leftRid, Value[] right, RecordId rightRid) {
            // entries of one key run from the highest RID to the lowest
            int cmp = 0;
            for (int i = 0; cmp == 0 && i < slots.size(); i++) {
                cmp = left[slots.get(i)].compareTo(right[slots.get(i)]);
            }
            cmp = cmp == 0 ? rightRid.compareTo(leftRid) : cmp;
            return isDescending ? -cmp : cmp;
        }
    }

    /** @param nullsFirst null for the order of the index: NULL first going up, last going down */
    record SortKey(String columnName, boolean ascending, Boolean nullsFirst) {
    }

    /** Index of the joined table and the slot of the row before it that gives each key value. */
    record JoinLookup(BPlusTree tree, List<Integer> leftSlots, List<DataType> keyTypes, boolean isTextOfBytes, int rank) {
        /** @return true when a key finds at most one row version chain */
        boolean isUnique() {
            return rank == BEST_RANK;
        }

        /** @return null when no row can match */
        IndexKey keyFor(Value[] leftRow) {
            Value[] key = new Value[leftSlots.size()];
            for (int i = 0; i < key.length; i++) {
                Probe p = probe(leftRow[leftSlots.get(i)], keyTypes.get(i), 0, true);
                if (p.kind() != ProbeKind.KEY) {
                    return null;
                }
                key[i] = p.key();
            }
            return new IndexKey(key);
        }

        /** @return the rows with a key, not many more than limit */
        List<RecordId> read(IndexKey key, int limit) {
            if (!isTextOfBytes) {
                return tree.read(new KeyRange(key, true, key, true), null, false, limit).rids();
            }
            List<RecordId> rids = new ArrayList<>();
            for (KeyRange range : textRanges(tree, key)) {
                rids.addAll(tree.read(range, null, false, limit).rids());
            }
            return rids;
        }
    }

    /**
     * Where an index has the texts that are equal to the same bytes as those in key: a UUID in any case.
     * @implNote skips from each possible text to the next one behind what the index has, few times when all are in lower case
     */
    static List<KeyRange> textRanges(BPlusTree tree, IndexKey key) {
        List<KeyRange> found = new ArrayList<>(1);
        IndexKey next = nextKey(key, null);
        while (next != null) {
            BPlusTree.Batch batch = tree.read(new KeyRange(next, true, key, true), null, false, 1);
            if (batch.rids().isEmpty()) {
                break;
            }
            Value[] at = Arrays.copyOf(batch.last().key().getValues(), key.getValues().length);
            int same = 0;
            while (same < at.length && isSameText(key.getValues()[same], at[same])) {
                same++;
            }
            if (same == at.length) {
                IndexKey text = new IndexKey(at);
                found.add(new KeyRange(text, true, text, true));
            }
            next = nextKey(key, at);
        }
        return found;
    }

    /** @return the first key after at, or of all when at is null, that differs from key in the case of a UUID only, or null */
    private static IndexKey nextKey(IndexKey key, Value[] at) {
        Value[] wanted = key.getValues();
        int same = 0;
        while (at != null && same < at.length - 1 && isSameText(wanted[same], at[same])) {
            same++;
        }
        for (int i = same; i >= 0; i--) {
            Value next = nextText(wanted[i], at == null ? null : at[i]);
            if (next != null) {
                Value[] values = at == null ? new Value[wanted.length] : at.clone();
                values[i] = next;
                for (int k = i + 1; k < values.length; k++) {
                    values[k] = nextText(wanted[k], null);
                }
                return new IndexKey(values);
            }
        }
        return null;
    }

    private static boolean isUuid(Value v) {
        return v.getType() == DataType.VARCHAR && v.asString().length() == 36 && v.asString().charAt(8) == '-';
    }

    private static boolean isSameText(Value wanted, Value v) {
        return isUuid(wanted) && !v.isNull() ? wanted.asString().equalsIgnoreCase(v.asString()) : wanted.compareTo(v) == 0;
    }

    /** @return the first value after at, or of all when at is null, that differs from wanted in the case of a UUID only, or null */
    private static Value nextText(Value wanted, Value at) {
        if (!isUuid(wanted)) {
            return at == null || at.compareTo(wanted) < 0 ? wanted : null;
        }
        // another column of the key may hold a text in any case
        String lower = wanted.asString().toLowerCase(Locale.ROOT);
        String text = at == null || at.isNull() ? "" : at.asString();
        int same = 0;
        while (same < Math.min(lower.length() - 1, text.length()) && Character.toLowerCase(text.charAt(same)) == lower.charAt(same)) {
            same++;
        }
        for (int i = same; i >= 0; i--) {
            int old = i < text.length() ? text.charAt(i) : -1;
            char upper = Character.toUpperCase(lower.charAt(i));
            char c = upper > old ? upper : lower.charAt(i);
            if (c > old) {
                return Value.ofVarchar(text.substring(0, i) + c + lower.substring(i + 1).toUpperCase(Locale.ROOT));
            }
        }
        return null;
    }

    /** @param v a key of a column of this type, or a BINARY for all texts that are equal to it */
    private static Stream<KeyRange> rangesOf(BPlusTree tree, List<Value> prefix, Value v, DataType type) {
        return isTextOfBytes(v.getType(), type) ? textRanges(tree, pointRange(prefix, Value.coerce(v, type)).low()).stream()
                : Stream.of(pointRange(prefix, v));
    }

    /**
     * @param isFirstUsable true to take the first usable single-column index in definition order, which keeps the
     *                      order rows are updated in when that decides about a duplicate key
     * @return null when no index helps
     */
    IndexScan plan(Conditions conditions, boolean isFirstUsable) {
        IndexScan own = planOwn(conditions, isFirstUsable);
        if (own != null && own.isBest()) {
            return own;
        }
        List<List<Conditions>> alternatives = conditions.alternatives();
        // another index reads other rows, on which a condition that might fail could fail for the first time
        if (alternatives.isEmpty() || own != null && !conditions.isErrorFree()) {
            return own;
        }
        IndexScan best = null;
        int fewest = Integer.MAX_VALUE;
        Map<String, BPlusTree> trees = db.getIndexesForTable(conditions.meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(conditions.meta)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            if (tree == null) {
                continue;
            }
            for (List<Conditions> branches : alternatives) {
                IndexScan scan = scanOfAny(def, tree, branches);
                if (scan == null) {
                    continue;
                }
                int limit = Math.min(fewest - 1, Math.max(MIN_SCANNED_ENTRIES, tree.size() / SCAN_RATIO));
                int count = scan.countUpTo(limit);
                if (count <= limit && (own == null || own.countUpTo(count) > count)) {
                    best = scan;
                    fewest = count;
                }
            }
        }
        if (best == null) {
            return own;
        }
        boolean isKeyOrdered = own != null && own.isKeyOrdered();
        return new IndexScan(best.tree(), best.ranges(), isKeyOrdered, best.rank(), null, isKeyOrdered ? own : null);
    }

    private IndexScan planOwn(Conditions conditions, boolean isFirstUsable) {
        if (conditions.layout.endsWithRowId()) {
            Condition place = conditions.of(RowContext.SchemaLayout.ROW_ID);
            List<Value> numbers = place.isEmpty() ? List.of() : place.equal() != null ? List.of(place.equal()) : place.in();
            if (numbers != null) {
                return IndexScan.ofRows(placesOf(numbers, conditions.meta));
            }
        }
        List<IndexScan> found = new ArrayList<>();
        boolean isSingleColumnFound = false;
        Map<String, BPlusTree> trees = db.getIndexesForTable(conditions.meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(conditions.meta)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            if (tree == null) {
                continue;
            }
            boolean isSingleColumn = def.getColumns().size() == 1;
            if (isSingleColumn && !isSingleColumnFound && conditions.of(def.getColumns().get(0)).failure() != null) {
                throw conditions.of(def.getColumns().get(0)).failure();
            }
            IndexScan scan = scanOf(def, tree, conditions);
            if (scan == null) {
                continue;
            }
            if (isFirstUsable && isSingleColumn) {
                return scan;
            }
            isSingleColumnFound |= isSingleColumn;
            found.add(scan);
        }
        found.sort(Comparator.comparingInt(IndexScan::rank).reversed());
        if (found.size() < 2 || isFirstUsable || found.get(0).rank() == BEST_RANK) {
            return found.isEmpty() ? null : found.get(0);
        }
        IndexScan best = null;
        for (int limit = 64; best == null && limit <= MAX_COUNTED_ENTRIES; limit *= 8) {
            int fewest = limit + 1;
            for (IndexScan scan : found) {
                int count = scan.countUpTo(fewest - 1);
                if (count < fewest) {
                    best = scan;
                    fewest = count;
                }
            }
        }
        best = best == null ? found.get(0) : best;
        // heap order: the counts change with rows this transaction cannot see, the order of its rows must not
        return new IndexScan(best.tree(), best.ranges(), false, best.rank());
    }

    /** Same as plan, or in the same order fewer rows by the few keys that "column IN (SELECT ..)" leaves. */
    IndexScan planWithSubquery(Conditions conditions, boolean isFirstUsable, int rowsNeeded) {
        IndexScan planned = plan(conditions, isFirstUsable);
        if (!conditions.hasInSubquery() || planned != null && (planned.isKeyOrdered() || planned.rank() == BEST_RANK || isFirstUsable)) {
            return planned;
        }
        int entries = countEntries(conditions.meta);
        if (entries < MIN_SUBQUERY_ENTRIES) {
            return planned;
        }
        // a scan finds rowsNeeded of n matches after reading entries * rowsNeeded / n rows
        int limit = (int) Math.min(entries / SUBQUERY_RATIO, Math.sqrt((double) entries * rowsNeeded));
        if (planned != null) {
            limit = Math.min(limit, planned.countUpTo(MAX_COUNTED_ENTRIES) - 1);
        }
        Map<String, BPlusTree> trees = db.getIndexesForTable(conditions.meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(conditions.meta)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            Set<Value> keys = tree == null ? null : conditions.keysFromSubquery(def.getColumns().get(0), limit);
            if (keys != null) {
                DataType type = conditions.meta.getColumn(def.getColumns().get(0)).getType();
                IndexScan scan = new IndexScan(tree, keys.stream().flatMap(key -> rangesOf(tree, List.of(), key, type)).toList(), false, 2);
                if (scan.countUpTo(limit) <= limit) {
                    return scan;
                }
            }
        }
        return planned;
    }

    /** @return the places of these _rowid_ in heap order, without numbers that no row can have */
    static List<RecordId> placesOf(Collection<Value> rowIds, TableMetadata table) {
        List<RecordId> places = new ArrayList<>(rowIds.size());
        for (Value rowId : rowIds) {
            RecordId place = placeOf(rowId, table);
            if (place != null) {
                places.add(place);
            }
        }
        return places.size() < 2 ? places : places.stream().distinct().sorted().toList();
    }

    /** @return null when no row of the table can have this _rowid_ */
    static RecordId placeOf(Value rowId, TableMetadata table) {
        Probe number = probe(rowId, DataType.BIGINT, 0, true);
        RecordId place = number.kind() == ProbeKind.KEY ? RecordId.ofLong(number.key().asLong()) : null;
        return place != null && table.hasPageId(place.pageId()) ? place : null;
    }

    /** @return the slot before leftWidth that ON compares _rowid_ of the joined table to, or -1 */
    static int rowIdJoinSlot(RowContext.SchemaLayout layout, int leftWidth, Expr on) {
        List<Expr> conjuncts = new ArrayList<>();
        if (on != null && layout.endsWithRowId()) {
            flattenAnd(on, conjuncts);
        }
        for (Expr pred : conjuncts) {
            if (pred instanceof Expr.Binary b && "=".equals(b.op())
                    && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r) {
                int first = layout.tryResolve(l.qualifier(), l.columnName());
                int second = layout.tryResolve(r.qualifier(), r.columnName());
                int leftSlot = Math.min(first, second);
                if (leftSlot >= 0 && leftSlot < leftWidth && Math.max(first, second) == layout.size() - 1
                        && isSameKey(layout.getSlots().get(leftSlot).type(), DataType.BIGINT)) {
                    return leftSlot;
                }
            }
        }
        return -1;
    }

    /** @return true also for one page without an index, which is read as a whole in any case */
    boolean isTiny(TableMetadata meta) {
        return meta.pageCount() <= 1 && countEntries(meta) < MIN_NARROWED_ENTRIES;
    }

    /** @return entries of an index of the table, one for each row version not yet collected, or -1 without an index */
    int countEntries(TableMetadata meta) {
        Map<String, BPlusTree> trees = db.getIndexesForTable(meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            if (tree != null) {
                return tree.size();
            }
        }
        return -1;
    }

    /**
     * Depends on WHERE and ORDER BY alone, so every page of a result is ordered by the same index.
     * @return an index whose key order is the order of sortKeys (none of them fixed by "="), else null
     */
    SortedScan planSorted(Conditions conditions, List<SortKey> sortKeys) {
        if (sortKeys.stream().map(SortKey::ascending).distinct().count() != 1) {
            return null;
        }
        SortedScan best = null;
        Map<String, BPlusTree> trees = db.getIndexesForTable(conditions.meta.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(conditions.meta)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            if (tree == null) {
                continue;
            }
            int sorted = 0;
            boolean isReadable = true;
            boolean hasTies = !def.isUnique();
            for (int i = 0; i < def.getColumns().size(); i++) {
                String column = def.getColumns().get(i);
                hasTies |= tree.hasNull(i);
                if (sorted < sortKeys.size() && sortKeys.get(sorted).columnName().equalsIgnoreCase(column)) {
                    SortKey key = sortKeys.get(sorted);
                    // asks the tree: an older snapshot may still see a NULL from before the column became NOT NULL
                    if (key.nullsFirst() != null && key.nullsFirst() != key.ascending() && tree.hasNull(i)) {
                        isReadable = false;
                    }
                    sorted++;
                } else if (conditions.of(column).equal() == null) {
                    hasTies = true;
                    break;
                }
            }
            if (sorted < sortKeys.size()) {
                continue;
            }
            IndexScan scan = scanOf(def, tree, conditions);
            List<KeyRange> ranges = scan == null ? List.of(new KeyRange(null, true, null, true)) : scan.ranges();
            int rank = scan == null ? 0 : scan.rank();
            // several ranges (IN) are not in key order; plan() already looks those keys up
            if (ranges.size() == 1 && (best == null || rank > best.rank())) {
                List<Integer> slots = def.getColumns().stream()
                        .map(column -> conditions.meta.getColumns().indexOf(conditions.meta.getColumn(column))).toList();
                best = new SortedScan(tree, ranges.get(0), !sortKeys.get(0).ascending(), slots, isReadable, hasTies, rank);
            }
        }
        return best;
    }

    /** @return indexes to look joined rows up by, from "left column = right column" conditions of ON, highest rank first */
    List<JoinLookup> planJoin(TableMetadata right, RowContext.SchemaLayout layout, int leftWidth, Expr on) {
        if (on == null) {
            return List.of();
        }
        Map<String, Integer> leftSlots = new HashMap<>();
        List<Expr> conjuncts = new ArrayList<>();
        flattenAnd(on, conjuncts);
        for (Expr pred : conjuncts) {
            if (pred instanceof Expr.Binary b && "=".equals(b.op())
                    && b.left() instanceof Expr.ColumnRef l && b.right() instanceof Expr.ColumnRef r) {
                int first = layout.tryResolve(l.qualifier(), l.columnName());
                int second = layout.tryResolve(r.qualifier(), r.columnName());
                int leftSlot = Math.min(first, second);
                int rightSlot = Math.max(first, second);
                if (leftSlot >= 0 && leftSlot < leftWidth && rightSlot >= leftWidth
                        && (isSameKey(layout.getSlots().get(leftSlot).type(), layout.getSlots().get(rightSlot).type())
                        || isTextOfBytes(layout.getSlots().get(leftSlot).type(), layout.getSlots().get(rightSlot).type()))) {
                    leftSlots.putIfAbsent(layout.getSlots().get(rightSlot).columnName().toLowerCase(), leftSlot);
                }
            }
        }
        List<JoinLookup> found = new ArrayList<>();
        Map<String, BPlusTree> trees = db.getIndexesForTable(right.getTableName());
        for (IndexDefinition def : db.collectEffectiveIndexes(right)) {
            BPlusTree tree = trees.get(def.getName().toLowerCase());
            List<Integer> slots = new ArrayList<>();
            List<DataType> types = new ArrayList<>();
            boolean isTextOfBytes = false;
            for (String column : def.getColumns()) {
                Integer slot = leftSlots.get(column.toLowerCase());
                if (slot == null) {
                    break;
                }
                slots.add(slot);
                types.add(right.getColumn(column).getType());
                isTextOfBytes |= isTextOfBytes(layout.getSlots().get(slot).type(), right.getColumn(column).getType());
            }
            if (tree == null || slots.isEmpty()) {
                continue;
            }
            int rank = def.isUnique() && slots.size() == def.getColumns().size() && !isTextOfBytes ? BEST_RANK : slots.size();
            found.add(new JoinLookup(tree, slots, types, isTextOfBytes, rank));
        }
        found.sort(Comparator.comparingInt(JoinLookup::rank).reversed());
        return found;
    }

    /** @return true when values of the first type look up texts, of which several can be equal to the same bytes */
    private static boolean isTextOfBytes(DataType type, DataType column) {
        return type == DataType.BINARY && column == DataType.VARCHAR;
    }

    /** Whether a value of type left finds all equal ones of type right by one key; DOUBLE to integer and mixed families do not. */
    static boolean isSameKey(DataType left, DataType right) {
        boolean isExactLeft = left == DataType.INT || left == DataType.BIGINT || left == DataType.DECIMAL;
        boolean isExactRight = right == DataType.INT || right == DataType.BIGINT || right == DataType.DECIMAL;
        return left == right || (isExactLeft && isExactRight) || isTextOfBytes(right, left);
    }

    private static IndexScan scanOf(IndexDefinition def, BPlusTree tree, Conditions conditions) {
        List<String> columns = def.getColumns();
        List<Value> prefix = new ArrayList<>();
        while (prefix.size() < columns.size() && conditions.of(columns.get(prefix.size())).equal() != null) {
            prefix.add(conditions.of(columns.get(prefix.size())).equal());
        }
        int equal = prefix.size();
        int used = equal;
        int rank = 3 * equal;
        List<KeyRange> ranges = List.of(pointRange(prefix, null));
        if (equal == columns.size()) {
            rank = def.isUnique() ? BEST_RANK : rank;
        } else {
            Condition next = conditions.of(columns.get(equal));
            if (next.isEmpty()) {
                return new IndexScan(tree, List.of(), true, BEST_RANK);
            }
            if (next.in() != null) {
                DataType type = conditions.meta.getColumn(columns.get(equal)).getType();
                ranges = next.in().stream().flatMap(v -> rangesOf(tree, prefix, v, type)).toList();
                used++;
                rank += 2;
            } else if (next.lower() != null || next.upper() != null) {
                // NULL sorts below every value but matches no range
                KeyRange low = pointRange(prefix, next.lower() == null ? Value.NULL : next.lower().key());
                KeyRange high = next.upper() == null ? ranges.get(0) : pointRange(prefix, next.upper().key());
                ranges = List.of(new KeyRange(low.low(), next.lower() != null && next.lower().inclusive(),
                        high.high(), next.upper() == null || next.upper().inclusive()));
                used++;
                rank += 1;
            }
        }
        if (used == 0) {
            return null;
        }
        return new IndexScan(tree, ranges, columns.size() == 1, rank);
    }

    /** @return a scan for the rows that any of the branches can hold for, null when one of them needs every row */
    private static IndexScan scanOfAny(IndexDefinition def, BPlusTree tree, List<Conditions> branches) {
        List<KeyRange> ranges = new ArrayList<>();
        for (Conditions branch : branches) {
            IndexScan scan = scanOf(def, tree, branch);
            if (scan == null) {
                return null;
            }
            ranges.addAll(scan.ranges());
        }
        return new IndexScan(tree, ranges, false, 0);
    }

    private static KeyRange pointRange(List<Value> prefix, Value last) {
        List<Value> values = new ArrayList<>(prefix);
        if (last != null) {
            values.add(last);
        }
        IndexKey key = values.isEmpty() ? null : new IndexKey(values.toArray(new Value[0]));
        return new KeyRange(key, true, key, true);
    }

    /**
     * What the AND conditions say about one column: "=" first, then IN, then a range.
     * @param in keys, or BINARY values that each stand for all texts that are equal to them
     * @param failure error of a constant, which leaves the column without a condition
     */
    record Condition(boolean isEmpty, Value equal, List<Value> in, Probe lower, Probe upper, SeonSqlException failure) {
        static final Condition NONE = new Condition(false, null, null, null, null, null);
        static final Condition EMPTY = new Condition(true, null, null, null, null, null);
    }

    /** Conditions of one WHERE on the columns of one table. */
    static final class Conditions {
        final TableMetadata meta;
        private final RowContext.SchemaLayout layout;
        private final ExprEvaluator evaluator;
        private final List<Expr> conjuncts = new ArrayList<>();
        /** Null once it was asked. */
        private Supplier<Expr> impliedSource;
        private Expr implied;
        private final Map<String, Condition> byColumn = new HashMap<>();

        /** @param layout the single-table layout WHERE is evaluated against; decides which column refs are local */
        Conditions(TableMetadata meta, RowContext.SchemaLayout layout, Expr where, ExprEvaluator evaluator) {
            this(meta, layout, where, null, evaluator);
        }

        /**
         * @param implied gives what holds for every row that matters, which may choose an index but not change the order of
         *                rows; only asked when WHERE does not find the rows by a unique key
         */
        Conditions(TableMetadata meta, RowContext.SchemaLayout layout, Expr where, Supplier<Expr> implied, ExprEvaluator evaluator) {
            this.meta = meta;
            this.layout = layout;
            this.evaluator = evaluator;
            if (where != null) {
                flattenAnd(where, conjuncts);
            }
            this.impliedSource = implied;
        }

        /** @return null for none */
        Expr implied() {
            if (impliedSource != null) {
                implied = impliedSource.get();
                impliedSource = null;
            }
            return implied;
        }

        /** @return groups of conditions to look rows up by besides this one; each row meets one condition of every group */
        List<List<Conditions>> alternatives() {
            List<List<Conditions>> found = new ArrayList<>(1);
            if (implied() != null) {
                found.add(List.of(joinedWith(List.of(), null)));
            }
            for (Expr conjunct : conjuncts) {
                List<Conditions> branches = isOr(conjunct) ? branchesOf(conjunct) : List.of();
                if (!branches.isEmpty()) {
                    found.add(branches);
                }
            }
            return found;
        }

        boolean isErrorFree() {
            ErrorFreeCheck check = new ErrorFreeCheck(layout, layout.size(), evaluator);
            return conjuncts.stream().allMatch(check::isCondition);
        }

        /** @return conditions for each side of OR, none when one might fail on a row that an index leaves out */
        private List<Conditions> branchesOf(Expr or) {
            ErrorFreeCheck check = new ErrorFreeCheck(layout, layout.size(), evaluator);
            List<Conditions> branches = new ArrayList<>();
            // no recursion: OR written by hand nests as deep as it is long
            Deque<Expr> open = new ArrayDeque<>(List.of(or));
            while (!open.isEmpty()) {
                Expr next = open.pop();
                if (isOr(next) && next instanceof Expr.Binary b) {
                    open.push(b.right());
                    open.push(b.left());
                    continue;
                }
                List<Expr> own = new ArrayList<>();
                flattenAnd(next, own);
                if (!own.stream().allMatch(check::isCondition)) {
                    return List.of();
                }
                branches.add(joinedWith(own, or));
            }
            return branches;
        }

        private Conditions joinedWith(List<Expr> others, Expr replaced) {
            Conditions joined = new Conditions(meta, layout, null, evaluator);
            joined.conjuncts.addAll(others);
            conjuncts.stream().filter(conjunct -> conjunct != replaced).forEach(joined.conjuncts::add);
            if (implied() != null) {
                flattenAnd(implied(), joined.conjuncts);
            }
            return joined;
        }

        Condition of(String column) {
            Condition known = byColumn.get(column.toLowerCase());
            if (known != null) {
                return known;
            }
            Condition found;
            try {
                boolean isRowId = column.equals(RowContext.SchemaLayout.ROW_ID) && layout.endsWithRowId();
                found = find(column, isRowId ? DataType.BIGINT : meta.getColumn(column).getType());
            } catch (SeonSqlException e) {
                found = new Condition(false, null, null, null, null, e);
            }
            byColumn.put(column.toLowerCase(), found);
            return found;
        }

        private boolean hasInSubquery() {
            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.InSubquery in && !in.negated()) {
                    return true;
                }
            }
            return false;
        }

        /** @return every key of column that an IN subquery can hold for, null when none has at most limit rows to tell */
        private Set<Value> keysFromSubquery(String column, int limit) {
            DataType type = meta.getColumn(column).getType();
            for (Expr pred : conjuncts) {
                if (!(pred instanceof Expr.InSubquery in) || in.negated()) {
                    continue;
                }
                List<Expr> compared = in.expr() instanceof Expr.Row row ? row.items() : List.of(in.expr());
                int at = 0;
                while (at < compared.size() && !matchesColumn(compared.get(at), column, layout)) {
                    at++;
                }
                QueryResult result = at == compared.size() ? null : evaluator.runAhead(in.subquery(), layout);
                if (result == null || result.getRows().size() > limit || result.getColumns().size() != compared.size()) {
                    continue;
                }
                List<DataType> types = compared.stream()
                        .map(e -> e instanceof Expr.ColumnRef ref ? layout.tryResolve(ref.qualifier(), ref.columnName()) : -1)
                        .map(slot -> slot < 0 ? null : layout.getSlots().get(slot).type()).toList();
                Set<Value> keys = new LinkedHashSet<>();
                boolean isUsable = true;
                for (Value[] row : result.getRows()) {
                    for (int i = 0; i < row.length; i++) {
                        isUsable &= row[i].isNull() || types.get(i) != null
                                && (isSameKey(row[i].getType(), types.get(i)) || isTextOfBytes(row[i].getType(), types.get(i)));
                    }
                    if (!isUsable || row[at].isNull()) {
                        continue;
                    }
                    Probe p = probe(row[at], type, 0, true);
                    isUsable &= p.kind() == ProbeKind.KEY || p.kind() == ProbeKind.EMPTY;
                    if (p.kind() == ProbeKind.KEY) {
                        keys.add(isTextOfBytes(row[at].getType(), type) ? row[at] : p.key());
                    }
                }
                if (isUsable) {
                    return keys;
                }
            }
            return null;
        }

        private Condition find(String column, DataType type) {
            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.Binary b && "=".equals(b.op())) {
                    Expr constant = constantOperand(b, column, layout, evaluator);
                    if (constant != null) {
                        Value v = evaluator.eval(constant, null);
                        Probe p = probe(v, type, 0, true);
                        if (p.kind() == ProbeKind.EMPTY) {
                            return Condition.EMPTY;
                        }
                        if (p.kind() == ProbeKind.UNREADABLE) {
                            return Condition.NONE;
                        }
                        if (p.kind() == ProbeKind.KEY && isComparedAsBytes(constant, v, type)) {
                            return new Condition(false, null, List.of(v), null, null, null);
                        }
                        if (p.kind() == ProbeKind.KEY) {
                            return new Condition(false, p.key(), null, null, null, null);
                        }
                    }
                }
                if (pred instanceof Expr.InList inList && !inList.negated() && matchesColumn(inList.expr(), column, layout)
                        && inList.values().stream().allMatch(v -> isConstantExpr(v, layout, evaluator))) {
                    List<Value> keys = new ArrayList<>();
                    boolean usable = true;
                    for (Expr valExpr : inList.values()) {
                        Value v = evaluator.eval(valExpr, null);
                        Probe p = probe(v, type, 0, true);
                        if (p.kind() == ProbeKind.UNREADABLE) {
                            return Condition.NONE;
                        }
                        if (p.kind() == ProbeKind.GIVE_UP) {
                            usable = false;
                            break;
                        }
                        if (p.kind() == ProbeKind.KEY) {
                            keys.add(isComparedAsBytes(valExpr, v, type) ? v : p.key());
                        }
                    }
                    if (usable) {
                        return keys.isEmpty() ? Condition.EMPTY : new Condition(false, null, keys, null, null, null);
                    }
                }
            }
            return findRange(column, type);
        }

        /** @return false also for a constant that ColumnBinder makes a text */
        private static boolean isComparedAsBytes(Expr constant, Value v, DataType type) {
            return isTextOfBytes(v.getType(), type) && !ColumnBinder.isConstant(constant);
        }

        private Condition findRange(String column, DataType type) {
            Probe low = null;
            Probe high = null;
            for (Expr pred : conjuncts) {
                Probe lower = null;
                Probe upper = null;
                if (pred instanceof Expr.Between bet && !bet.negated() && matchesColumn(bet.expr(), column, layout)
                        && isConstantExpr(bet.low(), layout, evaluator) && isConstantExpr(bet.high(), layout, evaluator)) {
                    lower = probe(evaluator.eval(bet.low(), null), type, 1, true);
                    upper = probe(evaluator.eval(bet.high(), null), type, -1, true);
                } else if (pred instanceof Expr.Binary b
                        && (">".equals(b.op()) || ">=".equals(b.op()) || "<".equals(b.op()) || "<=".equals(b.op()))) {
                    Expr constant = constantOperand(b, column, layout, evaluator);
                    if (constant != null) {
                        // normalize to "column op constant"
                        String op = constant == b.right() ? b.op() : b.op().replace('<', '#').replace('>', '<').replace('#', '>');
                        boolean inclusive = op.endsWith("=");
                        Value v = evaluator.eval(constant, null);
                        if (op.startsWith(">")) {
                            lower = probe(v, type, 1, inclusive);
                        } else {
                            upper = probe(v, type, -1, inclusive);
                        }
                    }
                }
                if ((lower != null && lower.kind() == ProbeKind.UNREADABLE) || (upper != null && upper.kind() == ProbeKind.UNREADABLE)) {
                    return Condition.NONE;
                }
                if ((lower != null && lower.kind() == ProbeKind.EMPTY) || (upper != null && upper.kind() == ProbeKind.EMPTY)) {
                    return Condition.EMPTY;
                }
                if (lower != null && lower.kind() == ProbeKind.KEY) {
                    low = lower;
                }
                if (upper != null && upper.kind() == ProbeKind.KEY) {
                    high = upper;
                }
            }
            return low == null && high == null ? Condition.NONE : new Condition(false, null, null, low, high, null);
        }
    }

    enum ProbeKind {
        KEY,
        UNBOUNDED,
        EMPTY,
        GIVE_UP,
        /** Text that is no time: no condition on the column may skip the rows whose comparison fails. */
        UNREADABLE
    }

    record Probe(ProbeKind kind, Value key, boolean inclusive) {
        static final Probe EMPTY = new Probe(ProbeKind.EMPTY, null, false);
        static final Probe UNBOUNDED = new Probe(ProbeKind.UNBOUNDED, null, false);
        static final Probe GIVE_UP = new Probe(ProbeKind.GIVE_UP, null, false);
        static final Probe UNREADABLE = new Probe(ProbeKind.UNREADABLE, null, false);
    }

    /**
     * Index key for "column op v". side: 0 equality, 1 lower bound, -1 upper bound.
     * INT/BIGINT bounds use the exact value so 5.7 never truncates to 5; NULL never matches.
     */
    private static Probe probe(Value v, DataType colType, int side, boolean inclusive) {
        if (v.isNull()) {
            return Probe.EMPTY;
        }
        if (colType == DataType.TIMESTAMP || colType == DataType.DATE) {
            if (v.getType() != DataType.VARCHAR && v.getType() != DataType.TIMESTAMP && v.getType() != DataType.DATE) {
                return Probe.GIVE_UP;
            }
            Value at;
            try {
                at = v.asExactTimestamp();
            } catch (SeonSqlException e) {
                return Probe.UNREADABLE;
            }
            if (colType == DataType.TIMESTAMP) {
                return new Probe(ProbeKind.KEY, at, inclusive);
            }
            Value day = Value.ofDate(at.asLocalDate());
            if (day.equals(at)) {
                return new Probe(ProbeKind.KEY, day, inclusive);
            }
            // a later time of a day lies between that DATE and the next one
            return side == 0 ? Probe.EMPTY : new Probe(ProbeKind.KEY, day, side < 0);
        }
        if (colType == DataType.TIME && v.getType() == DataType.VARCHAR) {
            try {
                return new Probe(ProbeKind.KEY, Value.coerce(v, colType), inclusive);
            } catch (SeonSqlException e) {
                return Probe.UNREADABLE;
            }
        }
        if (colType == DataType.VARCHAR && v.getType() == DataType.BINARY) {
            return new Probe(ProbeKind.KEY, Value.coerce(v, colType), inclusive);
        }
        if (colType == DataType.BINARY && v.getType() == DataType.VARCHAR) {
            // bounds would need the order of the texts
            Value bytes = side == 0 ? Value.binaryEqualTo(v.asString()) : null;
            return bytes != null ? new Probe(ProbeKind.KEY, bytes, inclusive) : side == 0 ? Probe.EMPTY : Probe.GIVE_UP;
        }
        if (colType != DataType.INT && colType != DataType.BIGINT) {
            // a cross-type key may sort differently, as VARCHAR and numbers do
            boolean sameOrder = v.getType() == colType
                    || colType == DataType.DECIMAL && (v.getType() == DataType.INT || v.getType() == DataType.BIGINT);
            return sameOrder ? new Probe(ProbeKind.KEY, Value.coerce(v, colType), inclusive) : Probe.GIVE_UP;
        }
        if (v.getType() == DataType.DOUBLE) {
            double d = v.asDouble();
            if (Double.isNaN(d)) {
                return Probe.GIVE_UP;
            }
            if (Double.isInfinite(d)) {
                return side == 0 || (side > 0) == (d > 0) ? Probe.EMPTY : Probe.UNBOUNDED;
            }
        }
        if (!v.getType().isNumeric() && v.getType() != DataType.VARCHAR) {
            return Probe.GIVE_UP;
        }
        BigDecimal exact;
        try {
            exact = v.asBigDecimal();
        } catch (SeonSqlException e) {
            return Probe.GIVE_UP;
        }
        BigDecimal min = BigDecimal.valueOf(colType == DataType.INT ? Integer.MIN_VALUE : Long.MIN_VALUE);
        BigDecimal max = BigDecimal.valueOf(colType == DataType.INT ? Integer.MAX_VALUE : Long.MAX_VALUE);
        boolean integral = exact.signum() == 0 || exact.stripTrailingZeros().scale() <= 0;
        if (side == 0) {
            if (!integral || exact.compareTo(min) < 0 || exact.compareTo(max) > 0) {
                return Probe.EMPTY;
            }
            return new Probe(ProbeKind.KEY, integerKey(exact, colType), true);
        }
        BigDecimal bound = exact;
        boolean inc = inclusive;
        if (!integral) {
            bound = exact.setScale(0, side > 0 ? RoundingMode.CEILING : RoundingMode.FLOOR);
            inc = true;
        }
        if (side > 0) {
            if (bound.compareTo(max) > 0) {
                return Probe.EMPTY;
            }
            if (bound.compareTo(min) < 0) {
                return Probe.UNBOUNDED;
            }
        } else {
            if (bound.compareTo(min) < 0) {
                return Probe.EMPTY;
            }
            if (bound.compareTo(max) > 0) {
                return Probe.UNBOUNDED;
            }
        }
        return new Probe(ProbeKind.KEY, integerKey(bound, colType), inc);
    }

    private static Value integerKey(BigDecimal integral, DataType colType) {
        return colType == DataType.INT ? Value.ofInt(integral.intValueExact()) : Value.ofBigInt(integral.longValueExact());
    }

    private static boolean isOr(Expr expr) {
        return expr instanceof Expr.Binary b && "OR".equalsIgnoreCase(b.op());
    }

    static void flattenAnd(Expr expr, List<Expr> out) {
        if (expr instanceof Expr.Binary b && "AND".equalsIgnoreCase(b.op())) {
            flattenAnd(b.left(), out);
            flattenAnd(b.right(), out);
        } else {
            out.add(expr);
        }
    }

    /** @return the constant side of "column op constant" or "constant op column", else null */
    private static Expr constantOperand(Expr.Binary b, String colName, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if (matchesColumn(b.left(), colName, layout) && isConstantExpr(b.right(), layout, evaluator)) {
            return b.right();
        }
        if (matchesColumn(b.right(), colName, layout) && isConstantExpr(b.left(), layout, evaluator)) {
            return b.left();
        }
        return null;
    }

    /** @return true when expr is a reference that resolves to colName of the scanned table (its name or alias) */
    private static boolean matchesColumn(Expr expr, String colName, RowContext.SchemaLayout layout) {
        if (!(expr instanceof Expr.ColumnRef ref) || !ref.columnName().equalsIgnoreCase(colName)) {
            return false;
        }
        int idx = layout.tryResolve(ref.qualifier(), ref.columnName());
        return idx >= 0 && layout.getSlots().get(idx).columnName().equalsIgnoreCase(colName);
    }

    /** Constant for the whole scan: literals, parameters, and columns of an enclosing query's current row. */
    static boolean isConstantExpr(Expr expr, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if (expr instanceof Expr.Literal || expr instanceof Expr.Parameter) {
            return true;
        }
        if (expr instanceof Expr.ColumnRef ref) {
            return evaluator.isOuterReference(ref, layout);
        }
        if (expr instanceof Expr.BoundColumn column) {
            return column.slot() < 0;
        }
        if (expr instanceof Expr.Unary u) {
            return isConstantExpr(u.expr(), layout, evaluator);
        }
        if (expr instanceof Expr.CastExpr c) {
            return isConstantExpr(c.expr(), layout, evaluator);
        }
        return false;
    }
}
