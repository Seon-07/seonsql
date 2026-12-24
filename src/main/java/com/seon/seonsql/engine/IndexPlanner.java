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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Chooses the index a table is read through and turns conditions into key ranges. */
final class IndexPlanner {
    /** Rank of a scan that finds at most one row version chain or nothing at all. */
    private static final int BEST_RANK = Integer.MAX_VALUE;
    /** Indexes that all have more matching entries than this are compared by rank. */
    private static final int MAX_COUNTED_ENTRIES = 4096;

    private final SeonDatabase db;

    IndexPlanner(SeonDatabase db) {
        this.db = db;
    }

    /**
     * Entries of ranges cover every row that can match; the caller still evaluates WHERE on each.
     * @param isKeyOrdered false to return rows in heap order, as the scan did before the index was usable
     */
    record IndexScan(BPlusTree tree, List<KeyRange> ranges, boolean isKeyOrdered, int rank) {
        List<RecordId> rids() {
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
            int found = 0;
            for (KeyRange range : ranges) {
                found += tree.read(range, null, false, limit - found + 1).rids().size();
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
    record JoinLookup(BPlusTree tree, List<Integer> leftSlots, List<DataType> keyTypes, int rank) {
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
    }

    /**
     * @param isFirstUsable true to take the first usable single-column index in definition order, which keeps the
     *                      order rows are updated in when that decides about a duplicate key
     * @return null when no index helps
     */
    IndexScan plan(Conditions conditions, boolean isFirstUsable) {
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
                        && isSameKey(layout.getSlots().get(leftSlot).type(), layout.getSlots().get(rightSlot).type())) {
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
            for (String column : def.getColumns()) {
                Integer slot = leftSlots.get(column.toLowerCase());
                if (slot == null) {
                    break;
                }
                slots.add(slot);
                types.add(right.getColumn(column).getType());
            }
            if (tree == null || slots.isEmpty()) {
                continue;
            }
            int rank = def.isUnique() && slots.size() == def.getColumns().size() ? BEST_RANK : slots.size();
            found.add(new JoinLookup(tree, slots, types, rank));
        }
        found.sort(Comparator.comparingInt(JoinLookup::rank).reversed());
        return found;
    }

    /** Column types whose equal values always probe to the same key; DOUBLE to integer and mixed families do not. */
    private static boolean isSameKey(DataType left, DataType right) {
        boolean isExactLeft = left == DataType.INT || left == DataType.BIGINT || left == DataType.DECIMAL;
        boolean isExactRight = right == DataType.INT || right == DataType.BIGINT || right == DataType.DECIMAL;
        return left == right || (isExactLeft && isExactRight);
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
                ranges = next.in().stream().map(v -> pointRange(prefix, v)).toList();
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
        private final Map<String, Condition> byColumn = new HashMap<>();

        /** @param layout the single-table layout WHERE is evaluated against; decides which column refs are local */
        Conditions(TableMetadata meta, RowContext.SchemaLayout layout, Expr where, ExprEvaluator evaluator) {
            this.meta = meta;
            this.layout = layout;
            this.evaluator = evaluator;
            if (where != null) {
                flattenAnd(where, conjuncts);
            }
        }

        Condition of(String column) {
            Condition known = byColumn.get(column.toLowerCase());
            if (known != null) {
                return known;
            }
            Condition found;
            try {
                found = find(column, meta.getColumn(column).getType());
            } catch (SeonSqlException e) {
                found = new Condition(false, null, null, null, null, e);
            }
            byColumn.put(column.toLowerCase(), found);
            return found;
        }

        private Condition find(String column, DataType type) {
            for (Expr pred : conjuncts) {
                if (pred instanceof Expr.Binary b && "=".equals(b.op())) {
                    Expr constant = constantOperand(b, column, layout, evaluator);
                    if (constant != null) {
                        Probe p = probe(evaluator.eval(constant, null), type, 0, true);
                        if (p.kind() == ProbeKind.EMPTY) {
                            return Condition.EMPTY;
                        }
                        if (p.kind() == ProbeKind.UNREADABLE) {
                            return Condition.NONE;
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
                        Probe p = probe(evaluator.eval(valExpr, null), type, 0, true);
                        if (p.kind() == ProbeKind.UNREADABLE) {
                            return Condition.NONE;
                        }
                        if (p.kind() == ProbeKind.GIVE_UP) {
                            usable = false;
                            break;
                        }
                        if (p.kind() == ProbeKind.KEY) {
                            keys.add(p.key());
                        }
                    }
                    if (usable) {
                        return keys.isEmpty() ? Condition.EMPTY : new Condition(false, null, keys, null, null, null);
                    }
                }
            }
            return findRange(column, type);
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
    private static boolean isConstantExpr(Expr expr, RowContext.SchemaLayout layout, ExprEvaluator evaluator) {
        if (expr instanceof Expr.Literal || expr instanceof Expr.Parameter) {
            return true;
        }
        if (expr instanceof Expr.ColumnRef ref) {
            return evaluator.isOuterReference(ref, layout);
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
