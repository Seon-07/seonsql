package com.seonsql.tx;

import com.seonsql.storage.RecordId;
import com.seonsql.storage.TableHeap;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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
    }

    public record DeadVersion(String tableKey, RecordId rid, VersionNode head, byte[] lastBytes) {
    }

    private final ConcurrentHashMap<String, ConcurrentHashMap<RecordId, VersionNode>> tables = new ConcurrentHashMap<>();

    public VersionNode getHead(String tableName, RecordId rid) {
        ConcurrentHashMap<RecordId, VersionNode> map = tables.get(tableName.toLowerCase());
        return map == null ? null : map.get(rid);
    }

    /** Resolves the version of rid visible to snap, or null if invisible/deleted. */
    public byte[] resolveVisible(String tableName, RecordId rid, Snapshot snap, TableHeap heap) {
        VersionNode head = getHead(tableName, rid);
        if (head == null) {
            return heap.read(rid);
        }
        for (VersionNode v = head; v != null; v = v.prev()) {
            if (snap.isVisible(v.txId())) {
                return v.deleted() ? null : v.rowBytes();
            }
        }
        return null;
    }

    /** Resolves the version of rid using pre-scanned raw heap bytes (avoids a second page fetch during full scan). */
    public byte[] resolveVisibleFromScan(String tableName, RecordId rid, byte[] scannedBytes, Snapshot snap) {
        VersionNode head = getHead(tableName, rid);
        if (head == null) {
            return scannedBytes;
        }
        for (VersionNode v = head; v != null; v = v.prev()) {
            if (snap.isVisible(v.txId())) {
                return v.deleted() ? null : v.rowBytes();
            }
        }
        return null;
    }

    /**
     * Resolves the latest committed (or own-transaction) state of rid.
     * Used after acquiring a row lock for READ_COMMITTED re-evaluation and unique key checks.
     */
    public VersionNode resolveLatestCommittedOrSelf(String tableName, RecordId rid, long selfTxId, TransactionManager txManager) {
        VersionNode head = getHead(tableName, rid);
        if (head == null) {
            return null;
        }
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

    public void clearTable(String tableName) {
        tables.remove(tableName.toLowerCase());
    }

    public void clearAll() {
        tables.clear();
    }

    /**
     * Prunes version entries whose head is committed and strictly below safeHorizon.
     * Alive heads are simply dropped from the overlay (the heap already holds their bytes).
     * Dead heads are returned so the caller can physically free their slots and index entries before dropping the overlay entry.
     */
    public List<DeadVersion> collectGarbage(long safeHorizon, TransactionManager txManager, java.util.Set<VersionNode> alreadyRetired) {
        List<DeadVersion> dead = new ArrayList<>();
        for (Map.Entry<String, ConcurrentHashMap<RecordId, VersionNode>> tableEntry : tables.entrySet()) {
            String tKey = tableEntry.getKey();
            ConcurrentHashMap<RecordId, VersionNode> map = tableEntry.getValue();
            for (Map.Entry<RecordId, VersionNode> e : map.entrySet()) {
                RecordId rid = e.getKey();
                VersionNode head = e.getValue();
                if (head == null || alreadyRetired.contains(head)) {
                    continue;
                }
                boolean headCommittedAndOld = head.txId() == 0L
                        || (head.txId() < safeHorizon && txManager.isCommitted(head.txId()));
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
                if (head != null && head.deleted() && !alreadyRetired.contains(head)
                        && (head.txId() == 0L || txManager.isCommitted(head.txId()))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static byte[] findLastNonNullBytes(VersionNode node) {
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
