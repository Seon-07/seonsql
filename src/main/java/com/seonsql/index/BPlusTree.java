package com.seonsql.index;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.storage.RecordId;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

public final class BPlusTree {
    private static final int DEFAULT_ORDER = 64;

    private final int maxKeys;
    private final boolean unique;
    private Node root;
    private int entryCount;

    public BPlusTree(boolean unique) {
        this(DEFAULT_ORDER, unique);
    }

    public BPlusTree(int order, boolean unique) {
        this.maxKeys = Math.max(4, order - 1);
        this.unique = unique;
        this.root = new LeafNode();
        this.entryCount = 0;
    }

    public boolean isUnique() {
        return unique;
    }

    public synchronized int size() {
        return entryCount;
    }

    public synchronized void clear() {
        this.root = new LeafNode();
        this.entryCount = 0;
    }

    public synchronized boolean containsKey(IndexKey key) {
        return !get(key).isEmpty();
    }

    public synchronized List<RecordId> get(IndexKey key) {
        LeafNode leaf = findLeaf(key);
        int idx = Collections.binarySearch(leaf.keys, key);
        if (idx < 0) {
            return Collections.emptyList();
        }
        return new ArrayList<>(leaf.values.get(idx));
    }

    public synchronized void insert(IndexKey key, RecordId rid) {
        SplitResult split = insertInternal(root, key, rid, true, false);
        if (split != null) {
            InternalNode newRoot = new InternalNode();
            newRoot.keys.add(split.promotedKey);
            newRoot.children.add(root);
            newRoot.children.add(split.rightNode);
            root = newRoot;
        }
    }

    /** Inserts (key, rid) without uniqueness rejection (used for MVCC non-unique indexes or after MVCC uniqueness checks). */
    public synchronized void insertUnchecked(IndexKey key, RecordId rid) {
        SplitResult split = insertInternal(root, key, rid, false, true);
        if (split != null) {
            InternalNode newRoot = new InternalNode();
            newRoot.keys.add(split.promotedKey);
            newRoot.children.add(root);
            newRoot.children.add(split.rightNode);
            root = newRoot;
        }
    }

    /**
     * Atomically checks for any conflicting RID in the unique key bucket and inserts (key, rid) only when none exists.
     * @return null if inserted, or the first conflicting RecordId found in the bucket (leaving the tree unchanged)
     */
    public synchronized RecordId insertUniqueChecking(IndexKey key, RecordId rid, Predicate<RecordId> isConflict) {
        if (unique && !key.hasNull()) {
            LeafNode leaf = findLeaf(key);
            int idx = Collections.binarySearch(leaf.keys, key);
            if (idx >= 0) {
                for (RecordId existing : leaf.values.get(idx)) {
                    if (!existing.equals(rid) && isConflict.test(existing)) {
                        return existing;
                    }
                }
            }
        }
        insertUnchecked(key, rid);
        return null;
    }

    public synchronized boolean delete(IndexKey key, RecordId rid) {
        LeafNode leaf = findLeaf(key);
        int idx = Collections.binarySearch(leaf.keys, key);
        if (idx < 0) {
            return false;
        }
        List<RecordId> bucket = leaf.values.get(idx);
        boolean removed = bucket.remove(rid);
        if (removed) {
            entryCount--;
            if (bucket.isEmpty()) {
                leaf.keys.remove(idx);
                leaf.values.remove(idx);
            }
        }
        return removed;
    }

    public synchronized List<RecordId> rangeScan(IndexKey low, boolean lowInclusive, IndexKey high, boolean highInclusive) {
        List<RecordId> result = new ArrayList<>();
        LeafNode current = low == null ? findFirstLeaf() : findLeaf(low);
        while (current != null) {
            for (int i = 0; i < current.keys.size(); i++) {
                IndexKey k = current.keys.get(i);
                if (low != null) {
                    int cmpLow = k.compareTo(low);
                    if (cmpLow < 0 || (cmpLow == 0 && !lowInclusive)) {
                        continue;
                    }
                }
                if (high != null) {
                    int cmpHigh = k.compareTo(high);
                    if (cmpHigh > 0 || (cmpHigh == 0 && !highInclusive)) {
                        return result;
                    }
                }
                result.addAll(current.values.get(i));
            }
            current = current.next;
        }
        return result;
    }

    public synchronized List<RecordId> scanAll() {
        return rangeScan(null, true, null, true);
    }

    private LeafNode findFirstLeaf() {
        Node node = root;
        while (node instanceof InternalNode internal) {
            node = internal.children.get(0);
        }
        return (LeafNode) node;
    }

    private LeafNode findLeaf(IndexKey key) {
        Node node = root;
        while (node instanceof InternalNode internal) {
            int idx = findChildIndex(internal.keys, key);
            node = internal.children.get(idx);
        }
        return (LeafNode) node;
    }

    private int findChildIndex(List<IndexKey> keys, IndexKey key) {
        int lo = 0;
        int hi = keys.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (key.compareTo(keys.get(mid)) < 0) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo;
    }

    private SplitResult insertInternal(Node node, IndexKey key, RecordId rid, boolean enforceUnique, boolean prepend) {
        if (node instanceof LeafNode leaf) {
            int idx = Collections.binarySearch(leaf.keys, key);
            if (idx >= 0) {
                List<RecordId> bucket = leaf.values.get(idx);
                if (enforceUnique && unique && !key.hasNull() && !bucket.isEmpty()) {
                    throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
                }
                if (!bucket.contains(rid)) {
                    if (prepend) {
                        // newest RID first so live versions are probed ahead of older MVCC versions awaiting GC
                        bucket.add(0, rid);
                    } else {
                        bucket.add(rid);
                    }
                    entryCount++;
                }
                return null;
            }
            int insertPos = -(idx + 1);
            leaf.keys.add(insertPos, key);
            List<RecordId> bucket = new ArrayList<>(1);
            bucket.add(rid);
            leaf.values.add(insertPos, bucket);
            entryCount++;
            if (leaf.keys.size() <= maxKeys) {
                return null;
            }
            return splitLeaf(leaf);
        }

        InternalNode internal = (InternalNode) node;
        int childIdx = findChildIndex(internal.keys, key);
        SplitResult childSplit = insertInternal(internal.children.get(childIdx), key, rid, enforceUnique, prepend);
        if (childSplit == null) {
            return null;
        }
        internal.keys.add(childIdx, childSplit.promotedKey);
        internal.children.add(childIdx + 1, childSplit.rightNode);
        if (internal.keys.size() <= maxKeys) {
            return null;
        }
        return splitInternal(internal);
    }

    private SplitResult splitLeaf(LeafNode leaf) {
        int mid = leaf.keys.size() / 2;
        LeafNode right = new LeafNode();
        right.keys.addAll(leaf.keys.subList(mid, leaf.keys.size()));
        right.values.addAll(leaf.values.subList(mid, leaf.values.size()));
        leaf.keys.subList(mid, leaf.keys.size()).clear();
        leaf.values.subList(mid, leaf.values.size()).clear();
        right.next = leaf.next;
        leaf.next = right;
        return new SplitResult(right.keys.get(0), right);
    }

    private SplitResult splitInternal(InternalNode internal) {
        int mid = internal.keys.size() / 2;
        IndexKey promoted = internal.keys.get(mid);
        InternalNode right = new InternalNode();
        right.keys.addAll(internal.keys.subList(mid + 1, internal.keys.size()));
        right.children.addAll(internal.children.subList(mid + 1, internal.children.size()));
        internal.keys.subList(mid, internal.keys.size()).clear();
        internal.children.subList(mid + 1, internal.children.size()).clear();
        return new SplitResult(promoted, right);
    }

    private sealed interface Node permits InternalNode, LeafNode {
    }

    private static final class InternalNode implements Node {
        final List<IndexKey> keys = new ArrayList<>();
        final List<Node> children = new ArrayList<>();
    }

    private static final class LeafNode implements Node {
        final List<IndexKey> keys = new ArrayList<>();
        final List<List<RecordId>> values = new ArrayList<>();
        LeafNode next;
    }

    private record SplitResult(IndexKey promotedKey, Node rightNode) {
    }
}
