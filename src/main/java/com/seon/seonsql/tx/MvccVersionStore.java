package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.tx.LockManager.RowLockKey;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;

/**
 * Per-RID MVCC version chain overlay. Untouched committed rows have no entry here and read directly from TableHeap.
 */
public final class MvccVersionStore {
    public static final long GC_TX_ID = -100L;

    public record VersionNode(
            long txId,
            boolean deleted,
            byte[] rowBytes,
            RecordId supersededBy,
            VersionNode prev
    ) {
        /** @return true for the marker of a rolled back insert, whose slot is free or already taken by another row */
        boolean isUndoneInsert() {
            return txId == 0L && deleted;
        }
    }

    public record DeadVersion(String tableKey, RecordId rid, VersionNode head, byte[] lastBytes) {
    }

    private record UndoneInsert(VersionNode marker, long retiredAtTxId) {
    }

    private final ConcurrentHashMap<String, ConcurrentHashMap<RecordId, VersionNode>> tables = new ConcurrentHashMap<>();
    /** Latest marker of each slot, oldest first. */
    private final LinkedHashMap<RowLockKey, UndoneInsert> undoneInserts = new LinkedHashMap<>();

    public VersionNode getHead(String tableName, RecordId rid) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        return map == null ? null : map.get(rid);
    }

    /** @return false when a row has had a version for the whole call; rows may gain and lose theirs meanwhile */
    public boolean hasNoVersions(String tableName) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        // isEmpty() adds up counters one by one and may miss a version while others come and go
        return map == null || !map.keySet().iterator().hasNext();
    }

    /** Resolves the version of rid visible to snap, or null if invisible/deleted. */
    public byte[] resolveVisible(String tableName, RecordId rid, Snapshot snap, TableHeap heap) {
        VersionNode head = getHead(tableName, rid);
        return head == null ? heap.read(rid) : visibleBytes(head, snap);
    }

    /** Resolves the versions visible to snap of rows of one table that were read from the heap before this call. */
    public List<TableHeap.HeapRow> resolveVisibleFromScan(String tableName, List<TableHeap.HeapRow> rows, Snapshot snap) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        if (map == null) {
            return rows;
        }
        List<TableHeap.HeapRow> visible = new ArrayList<>(rows.size());
        for (TableHeap.HeapRow row : rows) {
            VersionNode head = map.get(row.rid());
            byte[] bytes = head == null ? row.data() : visibleBytes(head, snap);
            if (bytes != null) {
                visible.add(head == null ? row : new TableHeap.HeapRow(row.rid(), bytes));
            }
        }
        return visible;
    }

    private static byte[] visibleBytes(VersionNode head, Snapshot snap) {
        for (VersionNode v = head; v != null; v = v.prev()) {
            if (snap.isVisible(v.txId())) {
                return v.deleted() ? null : v.rowBytes();
            }
        }
        return null;
    }

    /**
     * Resolves the latest committed (or own-transaction) version at or below head.
     * @param head as read once by the caller: GC or a rollback may remove it before a second read
     */
    public static VersionNode latestCommittedOrSelf(VersionNode head, long selfTxId, TransactionManager txManager) {
        for (VersionNode v = head; v != null; v = v.prev()) {
            if (v.txId() == 0L || v.txId() == selfTxId || txManager.isCommitted(v.txId())) {
                return v;
            }
        }
        return null;
    }

    public void recordInsert(String tableName, RecordId rid, long txId, byte[] rowBytes) {
        tableMap(tableName).put(rid, new VersionNode(txId, false, rowBytes, null, null));
    }

    public void recordDelete(String tableName, RecordId rid, long txId, byte[] oldBytes, RecordId supersededBy) {
        tableMap(tableName).compute(rid, (k, existing) -> {
            VersionNode prev = existing != null ? existing : new VersionNode(0L, false, oldBytes, null, null);
            return new VersionNode(txId, true, null, supersededBy, prev);
        });
    }

    /** Pops the top version node created by txId on rollback of a statement or transaction. */
    public void undoLatest(String tableName, RecordId rid, long txId) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        if (map == null) {
            return;
        }
        map.computeIfPresent(rid, (k, head) -> {
            if (head.txId() != txId) {
                return head;
            }
            VersionNode prev = head.prev();
            if (prev == null || (prev.txId() == 0L && !prev.deleted() && prev.prev() == null)) {
                return null;
            }
            return prev;
        });
    }

    /**
     * Marks the row txId inserted at rid as deleted for everyone; must run before its slot is freed.
     * @return marker for retireUndoneInsert
     */
    public VersionNode markInsertUndone(String tableName, RecordId rid, long txId) {
        VersionNode marker = new VersionNode(0L, true, null, null, null);
        tableMap(tableName).computeIfPresent(rid, (k, head) -> head.txId() == txId ? marker : head);
        return marker;
    }

    /** Lets the marker go once every transaction running now has ended; must run after the slot is freed. */
    public void retireUndoneInsert(String tableName, RecordId rid, VersionNode marker, TransactionManager txManager) {
        RowLockKey key = RowLockKey.of(tableName, rid);
        synchronized (undoneInserts) {
            if (getHead(tableName, rid) == marker) {
                undoneInserts.remove(key);
                undoneInserts.put(key, new UndoneInsert(marker, txManager.currentNextTxId()));
            }
        }
    }

    /** Drops the markers of rolled back inserts that no transaction at or above horizon can have read. */
    public void dropUndoneInserts(long horizon) {
        synchronized (undoneInserts) {
            Iterator<Map.Entry<RowLockKey, UndoneInsert>> it = undoneInserts.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<RowLockKey, UndoneInsert> entry = it.next();
                if (entry.getValue().retiredAtTxId() > horizon) {
                    return;
                }
                removeMarker(entry.getKey(), entry.getValue().marker());
                it.remove();
            }
        }
    }

    /** Drops all markers of a table; the caller holds its write lock, so no scan is running. */
    public void dropUndoneInserts(String tableName) {
        String tableKey = tableName.toLowerCase();
        synchronized (undoneInserts) {
            undoneInserts.entrySet().removeIf(entry -> {
                boolean isOfTable = entry.getKey().tableKey().equals(tableKey);
                if (isOfTable) {
                    removeMarker(entry.getKey(), entry.getValue().marker());
                }
                return isOfTable;
            });
        }
    }

    private void removeMarker(RowLockKey key, VersionNode marker) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(key.tableKey());
        if (map != null) {
            // by identity: all markers are equal, but a newer one of the same slot must stay
            map.computeIfPresent(key.rid(), (k, head) -> head == marker ? null : head);
        }
    }

    public void removeEntry(String tableName, RecordId rid) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        if (map != null) {
            map.remove(rid);
        }
    }

    public boolean removeEntryIfSame(String tableName, RecordId rid, VersionNode expectedHead) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        return map != null && map.remove(rid, expectedHead);
    }

    public Map<RecordId, VersionNode> copyTable(String tableName) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        return map == null ? Map.of() : new HashMap<>(map);
    }

    /** Replaces all versions of a table; the caller holds its write lock and keeps garbage collection out. */
    public void replaceTable(String tableName, Map<RecordId, VersionNode> versions) {
        if (versions.isEmpty()) {
            clearTable(tableName);
        } else {
            tables.put(tableName.toLowerCase(), new ConcurrentHashMap<>(versions));
        }
    }

    /**
     * Carries the versions of a table over to its rewritten rows; the caller holds its write lock.
     * @param newRids new place of every row still in the heap; a version without one lost its slot and is dropped
     */
    public void rewriteTable(String tableName, Map<RecordId, RecordId> newRids, UnaryOperator<byte[]> reencode) {
        Map<RecordId, VersionNode> rewritten = new HashMap<>();
        copyTable(tableName).forEach((rid, head) -> {
            RecordId newRid = newRids.get(rid);
            if (newRid != null) {
                rewritten.put(newRid, rewrite(head, newRids, reencode));
            }
        });
        replaceTable(tableName, rewritten);
    }

    private static VersionNode rewrite(VersionNode node, Map<RecordId, RecordId> newRids, UnaryOperator<byte[]> reencode) {
        if (node == null) {
            return null;
        }
        return new VersionNode(
                node.txId(),
                node.deleted(),
                node.rowBytes() == null ? null : reencode.apply(node.rowBytes()),
                node.supersededBy() == null ? null : newRids.get(node.supersededBy()),
                rewrite(node.prev(), newRids, reencode)
        );
    }

    /** @return slots by page whose latest version is a delete; the row may still sit in the slot */
    public Map<Integer, List<Integer>> deletedSlots() {
        Map<Integer, List<Integer>> slots = new HashMap<>();
        for (ConcurrentHashMap<RecordId, VersionNode> map : tables.values()) {
            map.forEach((rid, head) -> {
                if (head.deleted()) {
                    slots.computeIfAbsent(rid.pageId(), k -> new ArrayList<>()).add(rid.slotId());
                }
            });
        }
        return slots;
    }

    public void clearTable(String tableName) {
        tables.remove(tableName.toLowerCase());
    }

    public void clearAll() {
        tables.clear();
    }

    /**
     * Prunes version entries whose head is committed and visible to every reader.
     * Alive heads are simply dropped from the overlay (the heap already holds their bytes).
     * Dead heads are returned so the caller can physically free their slots and index entries before dropping the overlay entry.
     */
    public List<DeadVersion> collectGarbage(LongPredicate isVisibleToAll, TransactionManager txManager,
                                            java.util.Set<VersionNode> alreadyRetired) {
        List<DeadVersion> dead = new ArrayList<>();
        for (Map.Entry<String, ConcurrentHashMap<RecordId, VersionNode>> tableEntry : tables.entrySet()) {
            String tKey = tableEntry.getKey();
            ConcurrentHashMap<RecordId, VersionNode> map = tableEntry.getValue();
            for (Map.Entry<RecordId, VersionNode> e : map.entrySet()) {
                RecordId rid = e.getKey();
                VersionNode head = e.getValue();
                if (head == null || head.isUndoneInsert() || alreadyRetired.contains(head)) {
                    continue;
                }
                boolean headCommittedAndOld = head.txId() == 0L
                        || (txManager.isCommitted(head.txId()) && isVisibleToAll.test(head.txId()));
                if (!headCommittedAndOld) {
                    continue;
                }
                if (!head.deleted()) {
                    // Remove only if still pointing to the exact same head node
                    map.remove(rid, head);
                } else {
                    byte[] lastBytes = findLastNonNullBytes(head);
                    dead.add(new DeadVersion(tKey, rid, head, lastBytes));
                }
            }
        }
        return dead;
    }

    /** @return true if any table still holds a committed dead version whose physical slot has not yet been freed */
    public boolean hasUnreclaimedDeadVersions(TransactionManager txManager, java.util.Set<VersionNode> alreadyRetired) {
        for (ConcurrentHashMap<RecordId, VersionNode> map : tables.values()) {
            for (VersionNode head : map.values()) {
                if (head != null && head.deleted() && !head.isUndoneInsert() && !alreadyRetired.contains(head)
                        && txManager.isCommitted(head.txId())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** @return row bytes from before the delete at the head, or null when the chain holds none */
    public static byte[] findLastNonNullBytes(VersionNode node) {
        for (VersionNode v = node; v != null; v = v.prev()) {
            if (v.rowBytes() != null) {
                return v.rowBytes();
            }
        }
        return null;
    }

    private ConcurrentHashMap<RecordId, VersionNode> tableMap(String tableName) {
        return tables.computeIfAbsent(tableName.toLowerCase(), k -> new ConcurrentHashMap<>());
    }
}
