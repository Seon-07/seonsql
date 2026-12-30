package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.ReadBiasedLock;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Ordered (key, RID) entries; the entries of one key run from the highest RID, usually the newest version, to the lowest.
 * A unique key without NULL keeps the order of arrival instead, newest first, so its live version is probed ahead of the
 * dead ones that still wait for GC. Leaves keep no keys: an entry must go before its row does.
 */
public final class BPlusTree {
    private static final int DEFAULT_ORDER = 64;
    private static final int LEAF_SIZE = 128;
    /** Places ahead of and behind all entries of a key. */
    private static final RecordId FRONT = new RecordId(Integer.MAX_VALUE, Integer.MAX_VALUE);
    private static final RecordId BACK = new RecordId(-1, -1);
    /** Shared by all unique keys above the leaves, whose place is compared with FRONT and BACK only. */
    private static final RecordId ANYWHERE = new RecordId(0, 0);

    private final int maxKeys;
    private final int leafSize;
    private final boolean unique;
    private final KeyReader reader;
    /** Of all below, not reentrant: neither the reader nor a conflict check may call the tree. */
    private final ReadBiasedLock lock = new ReadBiasedLock();
    private Node root;
    private int entryCount;
    /** Number of entries with a NULL, for each key position. */
    private int[] nullCounts;
    /** The latest tags chosen for a leaf; others that need new ones share them when they fit. */
    private LeafTags latestTags;

    public BPlusTree(boolean unique, KeyReader reader) {
        this(DEFAULT_ORDER, LEAF_SIZE, unique, reader);
    }

    public BPlusTree(int order, int leafSize, boolean unique, KeyReader reader) {
        this.maxKeys = Math.max(4, order - 1);
        this.leafSize = leafSize;
        this.unique = unique;
        this.reader = reader;
        clear();
    }

    public boolean isUnique() {
        return unique;
    }

    /** @return true when an entry, visible to the caller or not, has a NULL at this key position */
    public boolean hasNull(int position) {
        return lock.read(() -> position < nullCounts.length && nullCounts[position] > 0);
    }

    public int size() {
        return lock.read(() -> entryCount);
    }

    public void clear() {
        lock.write(() -> {
            this.root = new Leaf();
            this.entryCount = 0;
            this.nullCounts = new int[0];
        });
    }

    public boolean containsKey(IndexKey key) {
        return lock.read(() -> {
            RangeReader range = new RangeReader(new KeyRange(key, true, key, true), null, false, 1);
            range.visit(root, null, null);
            return !range.rids.isEmpty();
        });
    }

    public List<RecordId> get(IndexKey key) {
        return lock.read(() -> find(key));
    }

    /** Inserts (key, rid) without uniqueness rejection (used for MVCC non-unique indexes or after MVCC uniqueness checks). */
    public void insertUnchecked(IndexKey key, RecordId rid) {
        lock.write(() -> {
            if (!isUniqueKey(key) || !find(key).contains(rid)) {
                insertAt(key, rid);
            }
        });
    }

    /**
     * Atomically checks every other RID of a unique key and inserts (key, rid) only when none is in conflict.
     * @return null if inserted, or the first conflicting RecordId found (leaving the tree unchanged)
     */
    public RecordId insertUniqueChecking(IndexKey key, RecordId rid, Predicate<RecordId> isConflict) {
        return lock.write(() -> {
            List<RecordId> sameKey = isUniqueKey(key) ? find(key) : List.of();
            for (RecordId existing : sameKey) {
                if (!existing.equals(rid) && isConflict.test(existing)) {
                    return existing;
                }
            }
            if (!sameKey.contains(rid)) {
                insertAt(key, rid);
            }
            return null;
        });
    }

    public boolean delete(IndexKey key, RecordId rid) {
        return lock.write(() -> {
            if (!deleteFrom(root, key, rid)) {
                return false;
            }
            while (root instanceof InternalNode internal && internal.children.size() < 2) {
                root = internal.children.isEmpty() ? new Leaf() : internal.children.get(0);
            }
            return true;
        });
    }

    public List<RecordId> rangeScan(IndexKey low, boolean lowInclusive, IndexKey high, boolean highInclusive) {
        return read(new KeyRange(low, lowInclusive, high, highInclusive), null, false, Integer.MAX_VALUE).rids();
    }

    /**
     * Reads range in entry order and stops once the batch has enough entries.
     * @param after last of the previous batch, null for the first; changes in between neither repeat nor skip an entry
     */
    public Batch read(KeyRange range, Entry after, boolean isDescending, int enough) {
        return lock.read(() -> {
            RangeReader reader = new RangeReader(range, after, isDescending, enough);
            reader.visit(root, null, null);
            return new Batch(reader.rids, reader.last(), !reader.isFull);
        });
    }

    /** @return number of entries in range, or limit + 1 when there are more */
    public int countUpTo(KeyRange range, int limit) {
        return lock.read(() -> {
            RangeCounter counter = new RangeCounter(range, limit);
            counter.visit(root, null, null);
            return counter.count > limit ? limit + 1 : counter.count;
        });
    }

    public List<RecordId> scanAll() {
        return rangeScan(null, true, null, true);
    }

    /** At most one row with such a key is live, so its few entries are always read together and never in part. */
    boolean isUniqueKey(IndexKey key) {
        return unique && !key.hasNull();
    }

    KeyReader reader() {
        return reader;
    }

    int leafSize() {
        return leafSize;
    }

    /** Fills an empty tree with leaves whose nulls are counted; firstKeys has the key of the first entry of each. */
    void install(List<Leaf> leaves, List<IndexKey> firstKeys, int entries) {
        lock.write(() -> {
            List<Node> nodes = new ArrayList<>(leaves);
            List<IndexKey> keys = firstKeys;
            List<RecordId> rids = new ArrayList<>();
            for (int i = 0; i < leaves.size(); i++) {
                // the first key separates nothing and may be missing
                rids.add(i == 0 ? ANYWHERE : separatorRid(firstKeys.get(i), Leaf.unpack(leaves.get(i).ridAt(0))));
            }
            List<RecordId> firstRids = rids;
            while (nodes.size() > 1) {
                int groups = nodes.size() / (maxKeys + 1) + (nodes.size() % (maxKeys + 1) == 0 ? 0 : 1);
                List<Node> parents = new ArrayList<>(groups);
                List<IndexKey> parentKeys = new ArrayList<>(groups);
                List<RecordId> parentRids = new ArrayList<>(groups);
                for (int i = 0; i < groups; i++) {
                    int from = (int) ((long) nodes.size() * i / groups);
                    int to = (int) ((long) nodes.size() * (i + 1) / groups);
                    InternalNode parent = new InternalNode();
                    parent.children.addAll(nodes.subList(from, to));
                    parent.keys.addAll(keys.subList(from + 1, to));
                    parent.rids.addAll(firstRids.subList(from + 1, to));
                    parents.add(parent);
                    parentKeys.add(keys.get(from));
                    parentRids.add(firstRids.get(from));
                }
                nodes = parents;
                keys = parentKeys;
                firstRids = parentRids;
            }
            root = nodes.get(0);
            entryCount = entries;
        });
    }

    private RecordId separatorRid(IndexKey key, RecordId rid) {
        return isUniqueKey(key) ? ANYWHERE : rid;
    }

    private void insertAt(IndexKey key, RecordId rid) {
        SplitResult split = insertInternal(root, key, rid, isUniqueKey(key) ? FRONT : rid);
        if (split != null) {
            InternalNode newRoot = new InternalNode();
            newRoot.add(0, split.promotedKey, split.promotedRid);
            newRoot.children.add(root);
            newRoot.children.add(split.rightNode);
            root = newRoot;
        }
    }

    private List<RecordId> find(IndexKey key) {
        RangeReader range = new RangeReader(new KeyRange(key, true, key, true), null, false, Integer.MAX_VALUE);
        range.visit(root, null, null);
        return range.rids;
    }

    private SplitResult insertInternal(Node node, IndexKey key, RecordId rid, RecordId place) {
        if (node instanceof Leaf leaf) {
            return insertIntoLeaf(leaf, key, rid, place);
        }
        InternalNode internal = (InternalNode) node;
        int childIdx = internal.countUpTo(key, place, true);
        SplitResult childSplit = insertInternal(internal.children.get(childIdx), key, rid, place);
        if (childSplit == null) {
            return null;
        }
        internal.add(childIdx, childSplit.promotedKey, childSplit.promotedRid);
        internal.children.add(childIdx + 1, childSplit.rightNode);
        return internal.keys.size() <= maxKeys ? null : splitInternal(internal);
    }

    /** Reads all the rows it needs before it changes anything, so a failed read leaves the tree as it was. */
    private SplitResult insertIntoLeaf(Leaf leaf, IndexKey key, RecordId rid, RecordId place) {
        int size = leaf.size();
        if (size == leafSize || (size >= 8 && Integer.bitCount(size) == 1)) {
            LeafTags hint = latestTags == null ? leaf.tags() : latestTags;
            if (leaf.spread(key.getValues().length, i -> reader.readCached(Leaf.unpack(leaf.ridAt(i))), hint)
                    && leaf.tags().isForAnyLeaf()) {
                latestTags = leaf.tags();
            }
        }
        leaf.prepareFor(key);
        Leaf.Probe probe = leaf.probe(key, reader);
        int pos = probe.countUpTo(Leaf.pack(place), false);
        if (pos < size && leaf.ridAt(pos) == Leaf.pack(rid) && probe.compare(pos) == 0) {
            return null;
        }
        SplitResult split = null;
        if (size < leafSize) {
            leaf.add(pos, key, rid);
        } else {
            int stay = leaf.splitPoint(pos);
            int moved = pos < stay ? stay - 1 : stay;
            RecordId firstRid = pos == stay ? rid : Leaf.unpack(leaf.ridAt(moved));
            IndexKey firstKey = pos == stay ? key : reader.read(firstRid);
            if (pos == stay && !leaf.continuesUp(pos)) {
                // right behind the last entry that stays, so that a run downward from here follows this one
                RecordId last = Leaf.unpack(leaf.ridAt(pos - 1));
                firstKey = reader.read(last);
                firstRid = new RecordId(last.pageId(), last.slotId() - 1);
            }
            Leaf right = leaf.moveTail(moved);
            if (pos < stay) {
                leaf.add(pos, key, rid);
            } else {
                if (right.size() == 0) {
                    right.startAt(key);
                }
                right.add(pos - stay, key, rid);
            }
            split = new SplitResult(firstKey, separatorRid(firstKey, firstRid), right);
        }
        entryCount++;
        countNulls(key, 1);
        return split;
    }

    void countNulls(IndexKey key, int change) {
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
        if (node instanceof Leaf leaf) {
            int pos = leaf.find(key, rid);
            if (pos < 0) {
                return false;
            }
            leaf.remove(pos);
            entryCount--;
            countNulls(key, -1);
            return true;
        }
        InternalNode internal = (InternalNode) node;
        int end = internal.countUpTo(key, isUniqueKey(key) ? BACK : rid, true);
        for (int i = internal.countUpTo(key, isUniqueKey(key) ? FRONT : rid, true); i <= end; i++) {
            Node child = internal.children.get(i);
            if (deleteFrom(child, key, rid)) {
                if (child instanceof InternalNode inner ? inner.children.isEmpty() : ((Leaf) child).size() == 0) {
                    internal.children.remove(i);
                    if (!internal.keys.isEmpty()) {
                        internal.remove(Math.max(i - 1, 0));
                    }
                } else if (child instanceof Leaf leaf && leaf.size() <= leafSize / 4 && Integer.bitCount(leaf.size()) == 1) {
                    mergeWithNeighbor(internal, i);
                }
                return true;
            }
        }
        return false;
    }

    private void mergeWithNeighbor(InternalNode parent, int i) {
        for (int left = i; left >= Math.max(i - 1, 0); left--) {
            if (left + 1 < parent.children.size() && parent.children.get(left) instanceof Leaf a
                    && parent.children.get(left + 1) instanceof Leaf b && a.size() + b.size() <= leafSize / 2) {
                if (a.append(b, reader)) {
                    parent.children.remove(left + 1);
                    parent.remove(left);
                }
                return;
            }
        }
    }

    private SplitResult splitInternal(InternalNode internal) {
        int mid = internal.keys.size() / 2;
        InternalNode right = new InternalNode();
        internal.moveTail(mid + 1, right);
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

    /**
     * @param last null when isLast
     * @param isLast true when the range holds nothing after this batch
     */
    public record Batch(List<RecordId> rids, Entry last, boolean isLast) {
    }

    private class RangeReader {
        final KeyRange range;
        final Entry after;
        final boolean isDescending;
        final int enough;
        final ArrayList<RecordId> rids = new ArrayList<>();
        private int capacity = 10;
        /** Key of the last entry of a full batch, once it was needed. */
        IndexKey lastKey;
        boolean isFull;
        boolean isStarted;
        Leaf.Probe probe;

        RangeReader(KeyRange range, Entry after, boolean isDescending, int enough) {
            this.range = range;
            this.after = after;
            this.isDescending = isDescending;
            this.enough = enough;
        }

        Entry last() {
            if (!isFull) {
                return null;
            }
            RecordId rid = rids.get(rids.size() - 1);
            IndexKey key = lastKey == null ? reader.read(rid) : lastKey;
            return new Entry(key, !isUniqueKey(key) ? rid : isDescending ? FRONT : BACK);
        }

        /**
         * @param low key no entry of the node is below, or null
         * @param high key no entry of the node is above, or null
         * @return false when the batch is full or the range ended
         */
        boolean visit(Node node, IndexKey low, IndexKey high) {
            if (node instanceof Leaf leaf) {
                return visitLeaf(leaf, low, high);
            }
            InternalNode internal = (InternalNode) node;
            int size = internal.keys.size();
            for (int i = firstFromStart(internal); isDescending ? i >= 0 : i <= size; i += isDescending ? -1 : 1) {
                IndexKey childLow = i == 0 ? low : internal.keys.get(i - 1);
                IndexKey childHigh = i == size ? high : internal.keys.get(i);
                if (!visit(internal.children.get(i), childLow, childHigh)) {
                    return false;
                }
            }
            return true;
        }

        boolean visitLeaf(Leaf leaf, IndexKey low, IndexKey high) {
            return isDescending ? visitDown(leaf, low, high) : visitUp(leaf, low, high);
        }

        private boolean visitUp(Leaf leaf, IndexKey low, IndexKey high) {
            int start = isStarted || after == null ? countBelowRange(leaf, low)
                    : probe(leaf, after.key()).countUpTo(Leaf.pack(after.rid()), true);
            isStarted = true;
            int end = countUpToRangeEnd(leaf, high);
            makeRoomFor(end - start);
            for (int i = start; i < end; i++) {
                if (!add(leaf, i)) {
                    return false;
                }
            }
            return high != null && !range.isAbove(high) && !(isFull && high.compareTo(lastKey) > 0);
        }

        private boolean visitDown(Leaf leaf, IndexKey low, IndexKey high) {
            int start = isStarted || after == null ? countUpToRangeEnd(leaf, high)
                    : probe(leaf, after.key()).countUpTo(Leaf.pack(after.rid()), false);
            isStarted = true;
            int end = countBelowRange(leaf, low);
            makeRoomFor(start - end);
            for (int i = start - 1; i >= end; i--) {
                if (!add(leaf, i)) {
                    return false;
                }
            }
            return low != null && !range.isBelow(low) && !(isFull && low.compareTo(lastKey) < 0);
        }

        /** Copies a long list less often than adding the entries one by one would. */
        private void makeRoomFor(int entries) {
            long needed = Math.min(enough, (long) rids.size() + entries);
            if (needed > capacity) {
                capacity = (int) Math.max(needed, Math.min(enough, 3L * capacity));
                rids.ensureCapacity(capacity);
            }
        }

        int countBelowRange(Leaf leaf, IndexKey low) {
            if (range.low() == null || (low != null && !range.isBelow(low))) {
                return 0;
            }
            return probe(leaf, range.low()).countUpTo(Leaf.pack(range.isLowInclusive() ? FRONT : BACK), false);
        }

        int countUpToRangeEnd(Leaf leaf, IndexKey high) {
            if (range.high() == null || (high != null && !range.isAbove(high))) {
                return leaf.size();
            }
            return probe(leaf, range.high()).countUpTo(Leaf.pack(range.isHighInclusive() ? BACK : FRONT), false);
        }

        /** Both ends of a range often have the same key, whose probe remembers the row it read. */
        private Leaf.Probe probe(Leaf leaf, IndexKey key) {
            if (probe == null || !probe.isFor(leaf, key)) {
                probe = leaf.probe(key, reader);
            }
            return probe;
        }

        /** @return false when the batch is full without the entry, or with it */
        private boolean add(Leaf leaf, int i) {
            RecordId rid = Leaf.unpack(leaf.ridAt(i));
            if (isFull) {
                if (probe(leaf, lastKey).compare(i) != 0) {
                    return false;
                }
                rids.add(rid);
                return true;
            }
            rids.add(rid);
            if (rids.size() < enough) {
                return true;
            }
            isFull = true;
            if (!unique) {
                return false;
            }
            lastKey = reader.read(rid);
            return isUniqueKey(lastKey);
        }

        /** @return index of the child that holds the first entry of the range, seen in the direction of reading */
        private int firstFromStart(InternalNode node) {
            if (after != null) {
                return node.countUpTo(after.key(), after.rid(), !isDescending);
            }
            IndexKey bound = isDescending ? range.high() : range.low();
            if (bound == null) {
                return isDescending ? node.keys.size() : 0;
            }
            LeafTags.Fit tags = node.tags();
            int tag = node.tagOf(tags, bound);
            int lo = node.countBelow(tags, tag);
            int hi = node.countUpToTag(tags, bound, tag, lo);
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

    /** Counts the entries instead, leaf by leaf, until there are more than the limit. */
    private final class RangeCounter extends RangeReader {
        int count;

        RangeCounter(KeyRange range, int limit) {
            super(range, null, false, limit);
        }

        @Override
        boolean visitLeaf(Leaf leaf, IndexKey low, IndexKey high) {
            int start = countBelowRange(leaf, low);
            // a range like a > 5 AND a < 3 ends before it starts
            count += Math.max(0, countUpToRangeEnd(leaf, high) - start);
            return count <= enough && high != null && !range.isAbove(high);
        }
    }

    abstract static sealed class Node permits InternalNode, Leaf {
    }

    /** Holds the first entry right of each gap between its children, with its key. */
    private static final class InternalNode extends Node {
        final List<IndexKey> keys = new ArrayList<>();
        final List<RecordId> rids = new ArrayList<>();
        final List<Node> children = new ArrayList<>();
        /** Readers race to set it, so a search must take it once, from tags(), and use that until its end. */
        private LeafTags.Fit tags;
        /** Since the last change; readers may lose some of them. */
        private int searches;

        /** @return tags of the keys, or null until enough searches since the last change have paid for them */
        LeafTags.Fit tags() {
            LeafTags.Fit known = tags;
            if (known == null && ++searches > 4 * keys.size() && !keys.isEmpty()) {
                known = LeafTags.choose(keys.toArray(new IndexKey[0]), null);
                tags = known;
            }
            return known;
        }

        /** @return tag of key among those of the keys here, or a negative number when it says nothing */
        int tagOf(LeafTags.Fit tags, IndexKey key) {
            return tags == null ? LeafTags.UNKNOWN : tags.tags().tagOf(key, tags.base(), tags.shift());
        }

        int countBelow(LeafTags.Fit tags, int tag) {
            return tag < 0 ? 0 : LeafTags.countBelow(tags.values(), keys.size(), tag);
        }

        /**
         * @param tag   lowest tag of key
         * @param below number of keys with a lower one
         * @return number of keys whose tags are not above those of key
         */
        int countUpToTag(LeafTags.Fit tags, IndexKey key, int tag, int below) {
            if (tag < 0) {
                return keys.size();
            }
            boolean isPartial = tags.tags().isPartial(key.getValues().length);
            int highest = isPartial ? tags.tags().tagOf(key, tags.base(), tags.shift(), true) : tag;
            return LeafTags.countUpTo(tags.values(), below, keys.size(), highest);
        }

        private void dropTags() {
            tags = null;
            searches = 0;
        }

        /** @return number of entries before (key, rid), which counts itself only when isInclusive */
        int countUpTo(IndexKey key, RecordId rid, boolean isInclusive) {
            LeafTags.Fit known = tags();
            int tag = tagOf(known, key);
            int lo = countBelow(known, tag);
            int hi = countUpToTag(known, key, tag, lo);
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

        void add(int pos, IndexKey key, RecordId rid) {
            dropTags();
            keys.add(pos, key);
            rids.add(pos, rid);
        }

        void remove(int pos) {
            dropTags();
            keys.remove(pos);
            rids.remove(pos);
        }

        void moveTail(int from, InternalNode target) {
            dropTags();
            target.keys.addAll(keys.subList(from, keys.size()));
            target.rids.addAll(rids.subList(from, rids.size()));
            target.children.addAll(children.subList(from, children.size()));
            keys.subList(from, keys.size()).clear();
            rids.subList(from, rids.size()).clear();
            children.subList(from, children.size()).clear();
        }
    }

    private record SplitResult(IndexKey promotedKey, RecordId promotedRid, Node rightNode) {
    }
}
