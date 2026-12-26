package com.seon.seonsql.tx;

import com.seon.seonsql.storage.HeapCursor;
import com.seon.seonsql.storage.RecordId;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.LongPredicate;

/**
 * Tells which rows a reader sees. A row that all readers see has no entry here.
 * @implNote the bytes of a row stay in its slot, unchanged, until no reader sees it any more
 */
public final class MvccVersionStore {
    public static final long GC_TX_ID = -100L;

    /** The insert or the delete of a row; what was there before a delete is the insert, by 0 when all see it. */
    public record VersionNode(long txId, boolean deleted, RecordId supersededBy, VersionNode prev) {
    }

    /** @param txId 0 when every reader sees the changes already */
    private record CommittedChanges(long txId, RowChanges changes) {
    }

    /** Slots freed when nextTxId was next: transactions before it may have read them without their version yet. */
    private record FreedSlots(long nextTxId, RowChanges rows) {
    }

    private static final class TableVersions {
        private final ConcurrentHashMap<Integer, PageVersions> pages = new ConcurrentHashMap<>();
        /** Never less than the number of pages, so 0 means there is none. */
        private final AtomicInteger pageCount = new AtomicInteger();

        private void change(int pageId, Consumer<PageVersions> change) {
            boolean[] isEmptied = new boolean[1];
            pages.compute(pageId, (k, page) -> {
                PageVersions changed = page == null ? new PageVersions() : page;
                synchronized (changed) {
                    change.accept(changed);
                    if (changed.size() > 0) {
                        if (page == null) {
                            pageCount.incrementAndGet();
                        }
                        return changed;
                    }
                }
                isEmptied[0] = page != null;
                return null;
            });
            if (isEmptied[0]) {
                pageCount.decrementAndGet();
            }
        }
    }

    /** Remembers the last answer: neighbouring rows mostly come from the same transaction. */
    private static final class LastAnswer implements LongPredicate {
        private final LongPredicate test;
        private long txId;
        private boolean answer;

        private LastAnswer(LongPredicate test) {
            this.test = test;
            this.answer = test.test(0L);
        }

        @Override
        public boolean test(long txId) {
            if (txId != this.txId) {
                answer = test.test(txId);
                this.txId = txId;
            }
            return answer;
        }
    }

    private final ConcurrentHashMap<String, TableVersions> tables = new ConcurrentHashMap<>();
    /** Where to look for versions that can go, about in the order of the commits. Guarded by itself. */
    private final ArrayDeque<CommittedChanges> committed = new ArrayDeque<>();
    /** Deletes in committed. */
    private long pendingDeletes;
    /** Oldest first. Guarded by itself. */
    private final ArrayDeque<FreedSlots> freed = new ArrayDeque<>();

    public VersionNode getHead(String tableName, RecordId rid) {
        PageVersions page = pageOf(tableName, rid.pageId());
        if (page == null) {
            return null;
        }
        synchronized (page) {
            int index = page.find(rid.slotId());
            if (index < 0) {
                return null;
            }
            long deletedBy = page.deletedBy(index);
            if (deletedBy < 0) {
                return new VersionNode(0L, true, page.next(index), null);
            }
            VersionNode inserted = new VersionNode(page.insertedBy(index), false, null, null);
            return deletedBy == 0 ? inserted : new VersionNode(deletedBy, true, page.next(index), inserted);
        }
    }

    /** @return false when a row has had a version for the whole call; rows may gain and lose theirs meanwhile */
    public boolean hasNoVersions(String tableName) {
        TableVersions table = tables.get(tableName.toLowerCase());
        return table == null || table.pageCount.get() == 0;
    }

    /**
     * Finds the rows that a cursor has loaded before this call and that snap does not see.
     * @return by position in the cursor; null when snap sees all of them
     */
    public boolean[] findHidden(String tableName, HeapCursor rows, Snapshot snap) {
        PageVersions page = rows.size() == 0 ? null : pageOf(tableName, rows.getPageId());
        if (page == null) {
            return null;
        }
        // judged on a copy: isVisible may wait for the lock of all transactions, and writers would wait for the page
        PageVersions copy = rows.size() == 1 ? page.copyRow(rows.rid(0).slotId()) : page.copy();
        if (copy.size() == 0) {
            return null;
        }
        boolean[] isHidden = new boolean[rows.size()];
        LongPredicate isVisible = new LastAnswer(snap::isVisible);
        for (int i = 0; i < isHidden.length; i++) {
            isHidden[i] = copy.isHidden(rows.rid(i).slotId(), isVisible);
        }
        return isHidden;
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

    public void recordInsert(String tableName, RecordId rid, long txId) {
        versionsOf(tableName).change(rid.pageId(), page -> page.put(rid.slotId(), txId, 0L, null));
    }

    public void recordDelete(String tableName, RecordId rid, long txId, RecordId supersededBy) {
        versionsOf(tableName).change(rid.pageId(), page -> {
            int index = page.find(rid.slotId());
            page.put(rid.slotId(), index < 0 ? 0L : page.insertedBy(index), txId, supersededBy);
        });
    }

    /** Takes back the last change txId made to a row, on rollback of a statement or transaction. */
    public void undoLatest(String tableName, RecordId rid, long txId) {
        changeExisting(tableName, rid.pageId(), page -> {
            int index = page.find(rid.slotId());
            if (index < 0) {
                return;
            }
            long deletedBy = page.deletedBy(index);
            if (deletedBy == txId && page.insertedBy(index) != 0L) {
                page.put(rid.slotId(), page.insertedBy(index), 0L, null);
            } else if (deletedBy == txId || deletedBy == 0L && page.insertedBy(index) == txId) {
                page.removeIf(i -> i == index);
            }
        });
    }

    /** Hides the row txId inserted at rid from everyone; must run before its slot is freed. */
    public void markInsertUndone(String tableName, RecordId rid, long txId) {
        changeExisting(tableName, rid.pageId(), page -> {
            int index = page.find(rid.slotId());
            if (index >= 0 && page.insertedBy(index) == txId) {
                page.put(rid.slotId(), 0L, PageVersions.FREEING + txId, null);
            }
        });
    }

    /** Lets the marks of markInsertUndone go once the transactions of now have ended; the slots must be free. */
    public void retireUndoneInserts(RowChanges undone, long txId, TransactionManager txManager) {
        if (undone.size() > undone.deleteCount()) {
            retire(undone, PageVersions.FREEING + txId, txManager);
        }
    }

    private void retire(RowChanges rows, long mark, TransactionManager txManager) {
        long nextTxId = txManager.currentNextTxId();
        for (int i = 0; i < rows.size(); i++) {
            RecordId rid = rows.rid(i);
            changeExisting(rows.tableKey(i), rid.pageId(), page -> {
                int index = page.find(rid.slotId());
                // another transaction may have put a row into the slot already
                if (index >= 0 && page.deletedBy(index) == mark) {
                    page.setDeletedBy(index, -nextTxId);
                }
            });
        }
        synchronized (freed) {
            freed.addLast(new FreedSlots(nextTxId, rows));
        }
    }

    /** Forgets the slots that were freed before every transaction from horizon on began. */
    public void dropFreedSlots(long horizon) {
        synchronized (freed) {
            while (!freed.isEmpty() && freed.getFirst().nextTxId() <= horizon) {
                RowChanges rows = freed.getFirst().rows();
                for (int i = 0; i < rows.size(); i++) {
                    if (i == 0 || rows.pageKey(i) != rows.pageKey(i - 1)) {
                        changeExisting(rows.tableKey(i), rows.rid(i).pageId(),
                                page -> page.removeIf(at -> page.deletedBy(at) < 0 && page.deletedBy(at) >= -horizon));
                    }
                }
                freed.removeFirst();
            }
        }
    }

    /**
     * Forgets all freed slots of a table; the caller holds its write lock, so no scan is running.
     * @implNote a row marked with FREEING still has its slot, because the calling transaction itself has it locked
     */
    public void dropFreedSlots(String tableName) {
        TableVersions table = tables.get(tableName.toLowerCase());
        if (table != null) {
            table.pages.keySet().forEach(pageId -> table.change(pageId,
                    page -> page.removeIf(at -> page.deletedBy(at) < 0 && page.deletedBy(at) != PageVersions.FREEING)));
        }
    }

    public void removeEntry(String tableName, RecordId rid) {
        changeExisting(tableName, rid.pageId(), page -> page.removeIf(at -> page.slotId(at) == rid.slotId()));
    }

    /** @return the rows of a table that have a version */
    public List<RecordId> findVersionedRows(String tableName) {
        List<RecordId> rids = new ArrayList<>();
        copyTable(tableName).forEach((pageId, page) -> {
            for (int i = 0; i < page.size(); i++) {
                rids.add(new RecordId(pageId, page.slotId(i)));
            }
        });
        return rids;
    }

    public Map<Integer, PageVersions> copyTable(String tableName) {
        Map<Integer, PageVersions> copy = new HashMap<>();
        TableVersions table = tables.get(tableName.toLowerCase());
        if (table != null) {
            table.pages.forEach((pageId, page) -> copy.put(pageId, page.copy()));
        }
        return copy;
    }

    /** Replaces all versions of a table; the caller holds its write lock and keeps garbage collection out. */
    public void replaceTable(String tableName, Map<Integer, PageVersions> versions) {
        if (versions.isEmpty()) {
            clearTable(tableName);
            return;
        }
        TableVersions table = new TableVersions();
        versions.forEach((pageId, page) -> table.pages.put(pageId, page.copy()));
        table.pageCount.set(versions.size());
        tables.put(tableName.toLowerCase(), table);
    }

    /**
     * Carries the versions of a table over to its rewritten rows; the caller holds its write lock.
     * @param newRids new place of every row still in the heap; a version without one lost its slot and is dropped
     */
    public void rewriteTable(String tableName, Map<RecordId, RecordId> newRids) {
        TableVersions rewritten = new TableVersions();
        copyTable(tableName).forEach((pageId, page) -> {
            for (int i = 0; i < page.size(); i++) {
                RecordId newRid = newRids.get(new RecordId(pageId, page.slotId(i)));
                if (newRid != null) {
                    int index = i;
                    RecordId next = page.next(i) == null ? null : newRids.get(page.next(i));
                    rewritten.change(newRid.pageId(), newPage ->
                            newPage.put(newRid.slotId(), page.insertedBy(index), page.deletedBy(index), next));
                }
            }
        });
        tables.put(tableName.toLowerCase(), rewritten);
    }

    /** @return slots by page whose latest version is a delete; the row may still sit in the slot */
    public Map<Integer, List<Integer>> deletedSlots() {
        Map<Integer, List<Integer>> slots = new HashMap<>();
        for (String tableKey : tables.keySet()) {
            copyTable(tableKey).forEach((pageId, page) -> {
                for (int i = 0; i < page.size(); i++) {
                    if (page.deletedBy(i) != 0L) {
                        slots.computeIfAbsent(pageId, k -> new ArrayList<>()).add(page.slotId(i));
                    }
                }
            });
        }
        return slots;
    }

    public void clearTable(String tableName) {
        tables.remove(tableName.toLowerCase());
    }

    /**
     * Hands over the changes of a transaction that has just committed; must run before it lets go of its writer permit.
     * @param rewrittenTables lower-case names of tables whose rows may have moved; all their versions are looked up
     */
    public void addCommitted(long txId, RowChanges changes, Set<String> rewrittenTables) {
        synchronized (committed) {
            addPending(new CommittedChanges(txId, changes));
            if (!rewrittenTables.isEmpty()) {
                List<CommittedChanges> before = new ArrayList<>(committed);
                committed.clear();
                pendingDeletes = 0L;
                before.forEach(old -> addPending(new CommittedChanges(old.txId(), old.changes().without(rewrittenTables))));
                RowChanges present = new RowChanges();
                for (String tableKey : rewrittenTables) {
                    findVersionedRows(tableKey).forEach(rid -> present.add(tableKey, rid, getHead(tableKey, rid).deleted()));
                }
                addPending(new CommittedChanges(txId, present));
            }
        }
    }

    private void addPending(CommittedChanges changes) {
        if (!changes.changes().isEmpty()) {
            committed.addLast(changes);
            pendingDeletes += changes.changes().deleteCount();
        }
    }

    /**
     * Forgets the committed changes that every reader sees, oldest first, and frees the slots of deleted rows.
     * Must not run twice at a time, nor while a transaction holds the exclusive writer permit.
     * @param freeRow removes a row from the indexes and its slot; returns false, without a change, when it is locked
     * @return true when no row is left in its slot whose delete has committed
     */
    public boolean collectGarbage(LongPredicate isVisibleToAll, BiPredicate<String, RecordId> freeRow, TransactionManager txManager) {
        LongPredicate isSettled = new LastAnswer(txId -> txId == 0L || isVisibleToAll.test(txId));
        RowChanges locked = new RowChanges();
        try {
            while (true) {
                CommittedChanges oldest;
                synchronized (committed) {
                    oldest = committed.peekFirst();
                }
                // a reader that does not see one commit sees no later one either, so the rest can wait
                if (oldest == null || !isSettled.test(oldest.txId())) {
                    break;
                }
                RowChanges changes = oldest.changes();
                Set<Long> seenPages = new HashSet<>();
                for (int i = 0; i < changes.size(); i++) {
                    if (i > 0 && changes.pageKey(i) == changes.pageKey(i - 1) || !seenPages.add(changes.pageKey(i))) {
                        continue;
                    }
                    String tableKey = changes.tableKey(i);
                    int pageId = changes.rid(i).pageId();
                    List<Integer> dead = new ArrayList<>();
                    changeExisting(tableKey, pageId, page -> page.settle(isSettled, dead));
                    if (dead.isEmpty()) {
                        continue;
                    }
                    RowChanges freedRows = new RowChanges();
                    for (int slotId : dead) {
                        RecordId rid = new RecordId(pageId, slotId);
                        (freeRow.test(tableKey, rid) ? freedRows : locked).add(tableKey, rid, true);
                    }
                    if (!freedRows.isEmpty()) {
                        retire(freedRows, PageVersions.FREEING, txManager);
                    }
                }
                // not before: after a failure the rest of it is still to be done
                synchronized (committed) {
                    committed.removeFirst();
                    pendingDeletes -= changes.deleteCount();
                }
            }
        } finally {
            if (!locked.isEmpty()) {
                synchronized (committed) {
                    committed.addFirst(new CommittedChanges(0L, locked));
                    pendingDeletes += locked.size();
                }
            }
        }
        synchronized (committed) {
            return pendingDeletes == 0L;
        }
    }

    /** @return approximate count of pages currently holding MVCC version chains across all tables */
    public int versionedPageCount() {
        int total = 0;
        for (TableVersions tv : tables.values()) {
            total += tv.pageCount.get();
        }
        return total;
    }

    /** Clears all in-memory version chains; caller must hold the exclusive database writer barrier. */
    public void clearAll() {
        tables.clear();
        synchronized (committed) {
            committed.clear();
            pendingDeletes = 0L;
        }
        synchronized (freed) {
            freed.clear();
        }
    }

    /** @return what collectGarbage and dropFreedSlots still have to look at */
    List<RowChanges> findPending() {
        List<RowChanges> pending = new ArrayList<>();
        synchronized (committed) {
            committed.forEach(changes -> pending.add(changes.changes()));
        }
        synchronized (freed) {
            freed.forEach(slots -> pending.add(slots.rows()));
        }
        return pending;
    }

    private PageVersions pageOf(String tableName, int pageId) {
        TableVersions table = tables.get(tableName.toLowerCase());
        return table == null ? null : table.pages.get(pageId);
    }

    /** Does nothing when no row of the page has a version. */
    private void changeExisting(String tableName, int pageId, Consumer<PageVersions> change) {
        TableVersions table = tables.get(tableName.toLowerCase());
        if (table != null && table.pages.containsKey(pageId)) {
            table.change(pageId, change);
        }
    }

    private TableVersions versionsOf(String tableName) {
        return tables.computeIfAbsent(tableName.toLowerCase(), k -> new TableVersions());
    }
}
