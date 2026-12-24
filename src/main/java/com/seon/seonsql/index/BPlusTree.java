package com.seon.seonsql.index;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Ordered (key, RID) entries; the entries of one key run from the highest RID, usually the newest version, to the lowest.
 * A unique key without NULL keeps the order of arrival instead, newest first, so its live version is probed ahead of the
 * dead ones that still wait for GC.
 */
public final class BPlusTree {
    private static final int DEFAULT_ORDER = 64;
    /** Places ahead of and behind all entries of a key. */
    private static final RecordId FRONT = new RecordId(Integer.MAX_VALUE, Integer.MAX_VALUE);
    private static final RecordId BACK = new RecordId(-1, -1);

    private final int maxKeys;
    private final boolean unique;
    private Node root;
    private int entryCount;
    /** Number of entries with a NULL, for each key position. */
    private int[] nullCounts;

    public BPlusTree(boolean unique) {
        this(DEFAULT_ORDER, unique);
    }

    public BPlusTree(int order, boolean unique) {
        this.maxKeys = Math.max(4, order - 1);
        this.unique = unique;
        clear();
    }

    public boolean isUnique() {
        return unique;
    }

    /** @return true when an entry, visible to the caller or not, has a NULL at this key position */
    public synchronized boolean hasNull(int position) {
        return position < nullCounts.length && nullCounts[position] > 0;
    }

    public synchronized int size() {
        return entryCount;
    }

    public synchronized void clear() {
        this.root = new LeafNode();
        this.entryCount = 0;
        this.nullCounts = new int[0];
    }

    public synchronized boolean containsKey(IndexKey key) {
        return !read(new KeyRange(key, true, key, true), null, false, 1).rids().isEmpty();
    }

    public synchronized List<RecordId> get(IndexKey key) {
        return read(new KeyRange(key, true, key, true), null, false, Integer.MAX_VALUE).rids();
    }

    public synchronized void insert(IndexKey key, RecordId rid) {
        insertAt(key, rid, BACK, isUniqueKey(key));
    }

    /** Inserts (key, rid) without uniqueness rejection (used for MVCC non-unique indexes or after MVCC uniqueness checks). */
    public synchronized void insertUnchecked(IndexKey key, RecordId rid) {
        if (!isUniqueKey(key) || !get(key).contains(rid)) {
            insertAt(key, rid, FRONT, false);
        }
    }

    /** Adds the entry of a deleted row version behind the live one of the same key, without a uniqueness check. */
    public synchronized void insertDead(IndexKey key, RecordId rid) {
        if (!isUniqueKey(key) || !get(key).contains(rid)) {
            insertAt(key, rid, BACK, false);
        }
    }

    /**
     * Atomically checks every other RID of a unique key and inserts (key, rid) only when none is in conflict.
     * @return null if inserted, or the first conflicting RecordId found (leaving the tree unchanged)
     */
    public synchronized RecordId insertUniqueChecking(IndexKey key, RecordId rid, Predicate<RecordId> isConflict) {
        List<RecordId> sameKey = isUniqueKey(key) ? get(key) : List.of();
        for (RecordId existing : sameKey) {
            if (!existing.equals(rid) && isConflict.test(existing)) {
                return existing;
            }
        }
        if (!sameKey.contains(rid)) {
            insertAt(key, rid, FRONT, false);
        }
        return null;
    }

    public synchronized boolean delete(IndexKey key, RecordId rid) {
        if (!deleteFrom(root, key, rid)) {
            return false;
        }
        entryCount--;
        countNulls(key, -1);
        while (root instanceof InternalNode internal && internal.children.size() < 2) {
            root = internal.children.isEmpty() ? new LeafNode() : internal.children.get(0);
        }
        return true;
    }

    public List<RecordId> rangeScan(IndexKey low, boolean lowInclusive, IndexKey high, boolean highInclusive) {
        return read(new KeyRange(low, lowInclusive, high, highInclusive), null, false, Integer.MAX_VALUE).rids();
    }

    /**
     * Reads range in entry order and stops once the batch has enough entries.
     * @param after last of the previous batch, null for the first; changes in between neither repeat nor skip an entry
     */
    public synchronized Batch read(KeyRange range, Entry after, boolean isDescending, int enough) {
        RangeReader reader = new RangeReader(range, after, isDescending, enough);
        reader.visit(root);
        return new Batch(reader.rids, reader.last(), !reader.isFull);
    }

    public synchronized List<RecordId> scanAll() {
        return rangeScan(null, true, null, true);
    }

    /** At most one row with such a key is live, so its few entries are always read together and never in part. */
    private boolean isUniqueKey(IndexKey key) {
        return unique && !key.hasNull();
    }

    /**
     * @param place FRONT or BACK, used by a unique key only
     * @param isNew true rejects a key that is already there; needs BACK, which leads to the last entry of the key
     */
    private void insertAt(IndexKey key, RecordId rid, RecordId place, boolean isNew) {
        SplitResult split = insertInternal(root, key, rid, isUniqueKey(key) ? place : rid, isNew);
        if (split != null) {
            InternalNode newRoot = new InternalNode();
            newRoot.add(0, split.promotedKey, split.promotedRid);
            newRoot.children.add(root);
            newRoot.children.add(split.rightNode);
            root = newRoot;
        }
    }

    private SplitResult insertInternal(Node node, IndexKey key, RecordId rid, RecordId place, boolean isNew) {
        if (node instanceof LeafNode leaf) {
            int pos = leaf.countUpTo(key, place, false);
            // after deletions the key may be left in the leaf before this one only
            if (isNew && (pos == 0 ? containsKey(key) : leaf.keys.get(pos - 1).compareTo(key) == 0)) {
                throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
            }
            IndexKey sameKey = key;
            if (pos < leaf.keys.size() && leaf.keys.get(pos).compareTo(key) == 0) {
                if (leaf.rids.get(pos).equals(rid)) {
                    return null;
                }
                sameKey = leaf.keys.get(pos);
            } else if (pos > 0 && leaf.keys.get(pos - 1).compareTo(key) == 0) {
                sameKey = leaf.keys.get(pos - 1);
            }
            leaf.add(pos, sameKey, rid);
            entryCount++;
            countNulls(key, 1);
            return leaf.keys.size() <= maxKeys ? null : splitLeaf(leaf);
        }

        InternalNode internal = (InternalNode) node;
        int childIdx = internal.countUpTo(key, place, true);
        SplitResult childSplit = insertInternal(internal.children.get(childIdx), key, rid, place, isNew);
        if (childSplit == null) {
            return null;
        }
        internal.add(childIdx, childSplit.promotedKey, childSplit.promotedRid);
        internal.children.add(childIdx + 1, childSplit.rightNode);
        return internal.keys.size() <= maxKeys ? null : splitInternal(internal);
    }

    private void countNulls(IndexKey key, int change) {
        for (int i = 0; i < key.getValues().length; i++) {
            if (key.getValues()[i].isNull()) {
                if (i >= nullCounts.length) {
                    nullCounts = Arrays.copyOf(nullCounts, i + 1);
                }
                nullCounts[i] += change;
            }
        }
    }

    /** Drops the nodes it empties, so a key whose rows come and go does not leave a trail of empty leaves to read past. */
    private boolean deleteFrom(Node node, IndexKey key, RecordId rid) {
        RecordId from = isUniqueKey(key) ? FRONT : rid;
        RecordId to = isUniqueKey(key) ? BACK : rid;
        int end = node.countUpTo(key, to, true);
        if (node instanceof LeafNode leaf) {
            for (int i = leaf.countUpTo(key, from, false); i < end; i++) {
                if (leaf.rids.get(i).equals(rid)) {
                    leaf.remove(i);
                    return true;
                }
            }
            return false;
        }
        InternalNode internal = (InternalNode) node;
        for (int i = internal.countUpTo(key, from, true); i <= end; i++) {
            Node child = internal.children.get(i);
            if (deleteFrom(child, key, rid)) {
                if (child instanceof InternalNode inner ? inner.children.isEmpty() : child.keys.isEmpty()) {
                    internal.children.remove(i);
                    if (!internal.keys.isEmpty()) {
                        internal.remove(Math.max(i - 1, 0));
                    }
                }
                return true;
            }
        }
        return false;
    }

    private SplitResult splitLeaf(LeafNode leaf) {
        LeafNode right = new LeafNode();
        leaf.moveTail(leaf.keys.size() / 2, right);
        return new SplitResult(right.keys.get(0), right.rids.get(0), right);
    }

    private SplitResult splitInternal(InternalNode internal) {
        int mid = internal.keys.size() / 2;
        InternalNode right = new InternalNode();
        internal.moveTail(mid + 1, right);
        right.children.addAll(internal.children.subList(mid + 1, internal.children.size()));
        internal.children.subList(mid + 1, internal.children.size()).clear();
        SplitResult split = new SplitResult(internal.keys.get(mid), internal.rids.get(mid), right);
        internal.remove(mid);
        return split;
    }

    /** Bounds may have fewer values than the keys: (a) covers every (a, x). A null bound is open. */
    public record KeyRange(IndexKey low, boolean isLowInclusive, IndexKey high, boolean isHighInclusive) {
        boolean isBelow(IndexKey key) {
            int cmp = low == null ? 1 : key.comparePrefix(low);
            return cmp < 0 || (cmp == 0 && !isLowInclusive);
        }

        boolean isAbove(IndexKey key) {
            int cmp = high == null ? -1 : key.comparePrefix(high);
            return cmp > 0 || (cmp == 0 && !isHighInclusive);
        }
    }

    public record Entry(IndexKey key, RecordId rid) {
    }

    /** @param isLast true when the range holds nothing after last */
    public record Batch(List<RecordId> rids, Entry last, boolean isLast) {
    }

    private final class RangeReader {
        final KeyRange range;
        final Entry after;
        final boolean isDescending;
        final int enough;
        final List<RecordId> rids = new ArrayList<>();
        IndexKey lastKey;
        boolean isFull;

        RangeReader(KeyRange range, Entry after, boolean isDescending, int enough) {
            this.range = range;
            this.after = after;
            this.isDescending = isDescending;
            this.enough = enough;
        }

        Entry last() {
            if (lastKey == null) {
                return null;
            }
            RecordId end = isDescending ? FRONT : BACK;
            return new Entry(lastKey, isUniqueKey(lastKey) ? end : rids.get(rids.size() - 1));
        }

        /** @return false when the batch is full or the range ended */
        boolean visit(Node node) {
            if (node instanceof InternalNode internal) {
                int start = firstFromStart(internal);
                for (int i = start; isDescending ? i >= 0 : i < internal.children.size(); i += isDescending ? -1 : 1) {
                    if (!visit(internal.children.get(i))) {
                        return false;
                    }
                }
                return true;
            }
            int start = firstFromStart(node) - (isDescending ? 1 : 0);
            int size = node.keys.size();
            if (!isDescending && start < size && rids.size() + size - start < enough && !range.isAbove(node.keys.get(size - 1))) {
                rids.addAll(node.rids.subList(start, size));
                lastKey = node.keys.get(size - 1);
                return true;
            }
            for (int i = start; isDescending ? i >= 0 : i < size; i += isDescending ? -1 : 1) {
                IndexKey key = node.keys.get(i);
                if (key != lastKey) {
                    boolean isOutside = isDescending ? range.isBelow(key) : range.isAbove(key);
                    if (isOutside || (isFull && key.compareTo(lastKey) != 0)) {
                        return false;
                    }
                    lastKey = key;
                }
                rids.add(node.rids.get(i));
                if (rids.size() >= enough) {
                    isFull = true;
                    if (!isUniqueKey(key)) {
                        return false;
                    }
                }
            }
            return true;
        }

        /** @return index of the first entry inside the range going up, or of the first entry past it going down */
        private int firstFromStart(Node node) {
            if (after != null) {
                return node.countUpTo(after.key(), after.rid(), !isDescending);
            }
            int lo = 0;
            int hi = node.keys.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                IndexKey key = node.keys.get(mid);
                if (isDescending ? range.isAbove(key) : !range.isBelow(key)) {
                    hi = mid;
                } else {
                    lo = mid + 1;
                }
            }
            return lo;
        }
    }

    /** Entries of a leaf, or the first entry right of each gap between the children of an internal node. */
    private abstract static sealed class Node permits InternalNode, LeafNode {
        final List<IndexKey> keys = new ArrayList<>();
        final List<RecordId> rids = new ArrayList<>();

        /** @return number of entries before (key, rid), which counts itself only when isInclusive */
        final int countUpTo(IndexKey key, RecordId rid, boolean isInclusive) {
            int lo = 0;
            int hi = keys.size();
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                int cmp = keys.get(mid).compareTo(key);
                if (cmp == 0) {
                    cmp = rid.compareTo(rids.get(mid));
                }
                if (cmp < 0 || (cmp == 0 && isInclusive)) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        final void add(int pos, IndexKey key, RecordId rid) {
            keys.add(pos, key);
            rids.add(pos, rid);
        }

        final void remove(int pos) {
            keys.remove(pos);
            rids.remove(pos);
        }

        final void moveTail(int from, Node target) {
            target.keys.addAll(keys.subList(from, keys.size()));
            target.rids.addAll(rids.subList(from, rids.size()));
            keys.subList(from, keys.size()).clear();
            rids.subList(from, rids.size()).clear();
        }
    }

    private static final class InternalNode extends Node {
        final List<Node> children = new ArrayList<>();
    }

    private static final class LeafNode extends Node {
    }

    private record SplitResult(IndexKey promotedKey, RecordId promotedRid, Node rightNode) {
    }
}
