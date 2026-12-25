package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/** A tree over rows that are kept in a map; counts how often it reads one. */
final class KeyedTree implements KeyReader {
    final Map<RecordId, IndexKey> rows = new HashMap<>();
    BPlusTree tree;
    long reads;
    /** Number of the read that fails, or -1. */
    long failAt = -1;
    boolean isCached = true;

    KeyedTree(boolean unique) {
        tree = new BPlusTree(unique, this);
    }

    KeyedTree(int order, boolean unique) {
        tree = new BPlusTree(order, Math.max(4, order - 1), unique, this);
    }

    @Override
    public IndexKey read(RecordId rid) {
        if (++reads == failAt) {
            throw new IllegalStateException("read " + reads);
        }
        IndexKey key = rows.get(rid);
        if (key == null) {
            throw new AssertionError("No row at " + rid);
        }
        return key;
    }

    @Override
    public IndexKey readCached(RecordId rid) {
        return isCached ? read(rid) : null;
    }

    void insertUnchecked(IndexKey key, RecordId rid) {
        addRow(key, rid);
        tree.insertUnchecked(key, rid);
    }

    RecordId insertUniqueChecking(IndexKey key, RecordId rid, Predicate<RecordId> isConflict) {
        boolean isNew = addRow(key, rid);
        RecordId conflict = tree.insertUniqueChecking(key, rid, isConflict);
        if (conflict != null && isNew) {
            rows.remove(rid);
        }
        return conflict;
    }

    boolean delete(IndexKey key, RecordId rid) {
        boolean isDeleted = tree.delete(key, rid);
        if (isDeleted) {
            rows.remove(rid);
        }
        return isDeleted;
    }

    void clear() {
        tree.clear();
        rows.clear();
    }

    int size() {
        return tree.size();
    }

    boolean hasNull(int position) {
        return tree.hasNull(position);
    }

    boolean containsKey(IndexKey key) {
        return tree.containsKey(key);
    }

    List<RecordId> get(IndexKey key) {
        return tree.get(key);
    }

    List<RecordId> scanAll() {
        return tree.scanAll();
    }

    List<RecordId> rangeScan(IndexKey low, boolean lowInclusive, IndexKey high, boolean highInclusive) {
        return tree.rangeScan(low, lowInclusive, high, highInclusive);
    }

    BPlusTree.Batch read(BPlusTree.KeyRange range, BPlusTree.Entry after, boolean isDescending, int enough) {
        return tree.read(range, after, isDescending, enough);
    }

    private boolean addRow(IndexKey key, RecordId rid) {
        IndexKey before = rows.putIfAbsent(rid, key);
        if (before != null && before.compareTo(key) != 0) {
            throw new AssertionError("One row cannot have two keys: " + before + " and " + key + " at " + rid);
        }
        return before == null;
    }
}
