package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates database-level DDL/checkpoint barrier, table locks, and S/X row-level locks with deadlock detection.
 * @implNote handles and row locks are owned by transaction id (not thread), so another thread may release them on commit/rollback.
 */
public final class LockManager {
    public static final long DEFAULT_LOCK_TIMEOUT_MS = 10_000L;
    private static final long IN_ENTRY = -1L;

    private final WriterBarrier writerBarrier = new WriterBarrier();
    private final Map<String, TableLock> tableLocks = new ConcurrentHashMap<>();
    private final long lockTimeoutMs;

    private final ReentrantLock rowGraphLock = new ReentrantLock();
    private final RowLockKeys rowLockKeys = new RowLockKeys(RowLockKeys.MAX_TABLES);
    /** Every locked row: the id of its exclusive holder, or IN_ENTRY when more has to be known. */
    private final RowLockTable rowLocks = new RowLockTable();
    /** Rows with shared holders or waiters. */
    private final Map<Long, RowLockEntry> rowLockEntries = new HashMap<>();
    /** Wait-for graph: waiterTxId -> set of blockerTxIds it is currently waiting on. */
    private final Map<Long, Set<Long>> waitingFor = new HashMap<>();

    public enum RowLockMode {
        SHARED,
        EXCLUSIVE
    }

    public record RowLockKey(String tableKey, RecordId rid) {
        public static RowLockKey of(String tableName, RecordId rid) {
            return new RowLockKey(tableName.toLowerCase(), rid);
        }
    }

    public LockManager() {
        this(Long.getLong("seonsql.lockTimeoutMs", DEFAULT_LOCK_TIMEOUT_MS));
    }

    public LockManager(long lockTimeoutMs) {
        this.lockTimeoutMs = lockTimeoutMs;
    }

    public long getLockTimeoutMs() {
        return lockTimeoutMs;
    }

    /** Shared permit for concurrent DML writers; waits while a DDL or checkpoint holds it, and briefly before that. */
    public LockHandle acquireDmlWriterPermit() {
        return acquireDmlWriterPermit(StatementLimit.NONE);
    }

    public LockHandle acquireDmlWriterPermit(StatementLimit limit) {
        acquire(nanos -> writerBarrier.acquire(false, nanos, limit), deadline(), "database writer barrier", limit);
        return writerBarrier::releaseShared;
    }

    /** Exclusive database writer permit for DDL and checkpoint; waits until every active DML writer finishes. */
    public LockHandle acquireWriterPermit() {
        return acquireWriterPermit(false);
    }

    public LockHandle acquireWriterPermit(boolean isSharedHeld) {
        return acquireWriterPermit(isSharedHeld, StatementLimit.NONE);
    }

    /**
     * Exclusive permit for a transaction that may hold the shared one: traded in on success, kept on failure.
     * @throws SeonSqlException DEADLOCK_DETECTED when another shared holder already waits for the exclusive permit
     */
    public LockHandle acquireWriterPermit(boolean isSharedHeld, StatementLimit limit) {
        acquire(nanos -> isSharedHeld ? writerBarrier.upgrade(nanos, limit) : writerBarrier.acquire(true, nanos, limit), deadline(),
                "database exclusive barrier", limit);
        return writerBarrier::releaseExclusive;
    }

    /** Undoes an upgrade: the exclusive handle becomes void and the shared one counts again. */
    public void downgradeWriterPermit() {
        writerBarrier.downgrade();
    }

    /** @return the exclusive writer permit, or null when any writer currently holds the barrier (never waits) */
    public LockHandle tryAcquireWriterPermitNow() {
        return tryAcquireWriterPermit(0L);
    }

    /**
     * Holds new DML writers back for a moment so that the active ones can finish, and lets them go on when that fails.
     * @param pauseMs longest wait, cut to half the lock timeout because the writers held back wait as long
     * @return the exclusive writer permit, or null when a writer is still active then or the thread was interrupted
     */
    public LockHandle tryAcquireWriterPermit(long pauseMs) {
        try {
            long nanos = TimeUnit.MILLISECONDS.toNanos(Math.min(pauseMs, lockTimeoutMs / 2));
            return writerBarrier.tryAcquireExclusive(nanos) ? writerBarrier::releaseExclusive : null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    public LockHandle acquireRead(String tableName) {
        return acquireRead(tableName, StatementLimit.NONE);
    }

    public LockHandle acquireRead(String tableName, StatementLimit limit) {
        TableLock.Reader reader = new TableLock.Reader();
        acquireRead(tableName, limit, reader);
        return reader;
    }

    /** Same as acquireRead, and registers the lock with the running statement of tx. */
    public void acquireStatementRead(Transaction tx, String tableName) {
        TableLock.Reader reader = new TableLock.Reader();
        // first: a thread that runs out of stack once it has the lock would lose it
        tx.registerStatementReadLock(tableName, reader);
        acquireRead(tableName, tx.getLimit(), reader);
    }

    /** Waits while the table is locked exclusively, and at most a quarter of the timeout while a request for that waits. */
    private void acquireRead(String tableName, StatementLimit limit, TableLock.Reader reader) {
        String key = tableName.toLowerCase();
        long deadline = deadline();
        while (true) {
            TableLock tableLock = tableLockOf(key);
            if (!tableLock.tryLockRead(reader)) {
                acquire(nanos -> tableLock.lockRead(reader, nanos, limit), deadline, "table " + tableName, limit);
            }
            if (tableLocks.get(key) == tableLock) {
                return;
            }
            reader.release();
        }
    }

    public LockHandle acquireWrite(String tableName) {
        return acquireWrite(tableName, StatementLimit.NONE);
    }

    public LockHandle acquireWrite(String tableName, StatementLimit limit) {
        String key = tableName.toLowerCase();
        long deadline = deadline();
        while (true) {
            TableLock tableLock = tableLockOf(key);
            acquire(nanos -> tableLock.lockWrite(nanos, limit), deadline, "table " + tableName, limit);
            if (tableLocks.get(key) == tableLock) {
                return tableLock::unlockWrite;
            }
            tableLock.unlockWrite();
        }
    }

    private TableLock tableLockOf(String key) {
        TableLock known = tableLocks.get(key);
        // computeIfAbsent may lock out those who look up another table
        return known != null ? known : tableLocks.computeIfAbsent(key, k -> new TableLock());
    }

    /** Drops the lock of a table name nobody holds, so names of missing tables do not pile up. */
    public void discardIfUnused(String tableName) {
        TableLock[] retired = new TableLock[1];
        tableLocks.computeIfPresent(tableName.toLowerCase(), (k, tableLock) -> {
            if (!tableLock.tryLockWrite()) {
                return tableLock;
            }
            retired[0] = tableLock;
            return null;
        });
        if (retired[0] != null) {
            // released only after the mapping is gone: whoever gets the lock then sees that it is stale and retries
            retired[0].unlockWrite();
        }
    }

    int trackedTableCount() {
        return tableLocks.size();
    }

    /**
     * Acquires a SHARED or EXCLUSIVE lock on one row, detecting wait-for cycles immediately (40P01)
     * and timing out after lockTimeoutMs (55P03).
     * @return the key of the lock, negative when the transaction already held a lock on the row
     */
    public long acquireRowLock(long txId, String tableName, RecordId rid, RowLockMode mode) {
        return acquireRowLock(txId, tableName, rid, mode, Long.MAX_VALUE, StatementLimit.NONE);
    }

    /**
     * @param maxWaitNanos 0 to fail at once with 55P03 on a lock that is not free; the lock timeout still applies
     * @return the key of the lock, negative when the transaction already held a lock on the row
     */
    public long acquireRowLock(
            long txId,
            String tableName,
            RecordId rid,
            RowLockMode mode,
            long maxWaitNanos,
            StatementLimit limit
    ) {
        String tableKey = tableName.toLowerCase();
        long waitNanos = Math.min(maxWaitNanos, TimeUnit.MILLISECONDS.toNanos(lockTimeoutMs));
        long deadline = System.nanoTime() + waitNanos;
        rowGraphLock.lock();
        try {
            long key = rowLockKeys.keyOf(tableKey, rid);
            long granted = tryGrantImmediate(key, txId, mode);
            if (granted != 0) {
                return granted;
            }
            if (maxWaitNanos == 0) {
                throw new SeonSqlException(SqlState.LOCK_TIMEOUT, "Row " + tableName + " " + rid + " is locked by another transaction");
            }
            RowLockEntry entry = entryOf(key);
            boolean isHeld = entry.isHeldBy(txId);
            Set<Long> blockers = blockingTxIds(entry, txId, mode);
            if (canReach(blockers, txId)) {
                compact(key, entry);
                throw new SeonSqlException(SqlState.DEADLOCK_DETECTED,
                        "Deadlock detected while transaction " + txId + " requested " + mode
                                + " row lock on " + tableName + " " + rid);
            }
            RowWaiter waiter = new RowWaiter(txId, mode, rowGraphLock.newCondition());
            entry.waiters.addLast(waiter);
            waitingFor.put(txId, new HashSet<>(blockers));
            try {
                while (!waiter.granted) {
                    long remaining = deadline - System.nanoTime();
                    try {
                        limit.check();
                        if (remaining <= 0L) {
                            throw new SeonSqlException(SqlState.LOCK_TIMEOUT, "Lock wait timeout on row " + tableName + " " + rid
                                    + " after " + TimeUnit.NANOSECONDS.toMillis(waitNanos) + " ms");
                        }
                    } catch (SeonSqlException e) {
                        removeWaiter(key, entry, waiter);
                        throw e;
                    }
                    try {
                        waiter.condition.awaitNanos(Math.min(remaining, Math.min(limit.remainingNanos(), limit.pollNanos())));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        removeWaiter(key, entry, waiter);
                        throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                                "Interrupted while waiting for row lock on " + tableName + " " + rid, e);
                    }
                }
                return isHeld ? -key : key;
            } finally {
                waitingFor.remove(txId);
            }
        } finally {
            rowGraphLock.unlock();
        }
    }

    /**
     * Non-blocking attempt used by MVCC GC so GC never waits on active transactions.
     * @return the same as acquireRowLock, or 0 when the lock is not free
     */
    public long tryAcquireRowLockNow(long txId, String tableName, RecordId rid, RowLockMode mode) {
        String tableKey = tableName.toLowerCase();
        rowGraphLock.lock();
        try {
            return tryGrantImmediate(rowLockKeys.keyOf(tableKey, rid), txId, mode);
        } finally {
            rowGraphLock.unlock();
        }
    }

    public void releaseRowLock(long txId, long key) {
        rowGraphLock.lock();
        try {
            releaseRowLockLocked(txId, key);
            rowLocks.shrink();
        } finally {
            rowGraphLock.unlock();
        }
    }

    /** @param keys positive ones, up to the first 0 if there is any */
    public void releaseRowLocks(long txId, long[] keys) {
        if (keys.length == 0) {
            return;
        }
        rowGraphLock.lock();
        try {
            for (int i = 0; i < keys.length && keys[i] != 0; i++) {
                releaseRowLockLocked(txId, keys[i]);
            }
            rowLocks.shrink();
        } finally {
            rowGraphLock.unlock();
        }
    }

    public record WaitEdge(long waiterTxId, List<Long> blockerTxIds) {
    }

    public record TableLockStatus(String tableName, int activeReaders, boolean writeLocked) {
    }

    public record LockStats(
            int trackedRowLockCount,
            int contendedRowLockCount,
            long lockTimeoutMs,
            List<WaitEdge> waitForEdges,
            List<TableLockStatus> activeTableLocks
    ) {
    }

    /** Read-only snapshot of active row locks, wait-for edges, and table locks. */
    public LockStats inspect() {
        int tracked;
        int contended;
        List<WaitEdge> edges = new ArrayList<>();
        rowGraphLock.lock();
        try {
            tracked = rowLocks.size();
            contended = rowLockEntries.size();
            for (Map.Entry<Long, Set<Long>> entry : waitingFor.entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    List<Long> blockers = new ArrayList<>(entry.getValue());
                    blockers.sort(null);
                    edges.add(new WaitEdge(entry.getKey(), blockers));
                }
            }
        } finally {
            rowGraphLock.unlock();
        }
        edges.sort(Comparator.comparingLong(WaitEdge::waiterTxId));

        List<TableLockStatus> activeTables = new ArrayList<>();
        for (Map.Entry<String, TableLock> entry : tableLocks.entrySet()) {
            TableLockStatus status = entry.getValue().inspect(entry.getKey());
            if (status != null) {
                activeTables.add(status);
            }
        }
        activeTables.sort(Comparator.comparing(TableLockStatus::tableName));
        return new LockStats(tracked, contended, lockTimeoutMs, edges, activeTables);
    }

    public int trackedRowLockCount() {
        rowGraphLock.lock();
        try {
            return rowLocks.size();
        } finally {
            rowGraphLock.unlock();
        }
    }

    private void releaseRowLockLocked(long txId, long key) {
        if (rowLocks.remove(key, txId)) {
            rowLockKeys.countReleased(key);
            return;
        }
        RowLockEntry entry = rowLockEntries.get(key);
        if (entry == null) {
            return;
        }
        boolean changed = false;
        if (entry.exclusiveHolder == txId) {
            entry.exclusiveHolder = -1L;
            changed = true;
        }
        if (entry.sharedHolders.remove(txId)) {
            changed = true;
        }
        if (changed) {
            grantWaiters(entry);
            refreshWaitEdges(entry);
        }
        compact(key, entry);
    }

    /** @return the key when the lock is new to the transaction, the negative key when it held one, 0 when it must wait */
    private long tryGrantImmediate(long key, long txId, RowLockMode mode) {
        if (txId == 0L) {
            // 0 stands for a free row, so the lock would hold nobody back
            throw new IllegalArgumentException("A row lock needs a transaction id");
        }
        long holder = mode == RowLockMode.EXCLUSIVE ? rowLocks.putIfAbsent(key, txId) : rowLocks.get(key);
        if (holder == txId) {
            return -key;
        }
        if (holder == 0) {
            if (mode == RowLockMode.SHARED) {
                RowLockEntry entry = new RowLockEntry();
                entry.sharedHolders.add(txId);
                rowLockEntries.put(key, entry);
                rowLocks.putIfAbsent(key, IN_ENTRY);
            }
            rowLockKeys.countLocked(key);
            return key;
        }
        if (holder != IN_ENTRY) {
            return 0;
        }
        RowLockEntry entry = rowLockEntries.get(key);
        boolean isHeld = entry.isHeldBy(txId);
        if (!tryGrantImmediate(entry, txId, mode)) {
            return 0;
        }
        compact(key, entry);
        return isHeld ? -key : key;
    }

    private boolean tryGrantImmediate(RowLockEntry entry, long txId, RowLockMode mode) {
        if (entry.exclusiveHolder == txId) {
            return true;
        }
        if (mode == RowLockMode.SHARED) {
            if (entry.sharedHolders.contains(txId)) {
                return true;
            }
            if (entry.exclusiveHolder == -1L && entry.waiters.isEmpty()) {
                entry.sharedHolders.add(txId);
                return true;
            }
            return false;
        }
        // EXCLUSIVE
        if (entry.exclusiveHolder != -1L) {
            return false;
        }
        boolean onlySelfShared = entry.sharedHolders.size() == 1 && entry.sharedHolders.contains(txId);
        if (entry.sharedHolders.isEmpty() && entry.waiters.isEmpty()) {
            entry.exclusiveHolder = txId;
            return true;
        }
        if (onlySelfShared) {
            entry.sharedHolders.remove(txId);
            entry.exclusiveHolder = txId;
            return true;
        }
        return false;
    }

    private void grantWaiters(RowLockEntry entry) {
        while (!entry.waiters.isEmpty()) {
            RowWaiter next = entry.waiters.peekFirst();
            if (canGrantQueued(entry, next.txId, next.mode)) {
                entry.waiters.pollFirst();
                applyGrant(entry, next.txId, next.mode);
                next.granted = true;
                next.condition.signal();
            } else {
                // Allow a lock-upgrade waiter (already holding SHARED) ahead of other waiters when it's the sole holder
                RowWaiter upgrade = findGrantableUpgrade(entry);
                if (upgrade != null) {
                    entry.waiters.remove(upgrade);
                    applyGrant(entry, upgrade.txId, upgrade.mode);
                    upgrade.granted = true;
                    upgrade.condition.signal();
                } else {
                    break;
                }
            }
        }
    }

    private RowWaiter findGrantableUpgrade(RowLockEntry entry) {
        if (entry.exclusiveHolder != -1L || entry.sharedHolders.size() != 1) {
            return null;
        }
        long sole = entry.sharedHolders.iterator().next();
        for (RowWaiter w : entry.waiters) {
            if (w.mode == RowLockMode.EXCLUSIVE && w.txId == sole) {
                return w;
            }
        }
        return null;
    }

    private boolean canGrantQueued(RowLockEntry entry, long txId, RowLockMode mode) {
        if (entry.exclusiveHolder == txId) {
            return true;
        }
        if (mode == RowLockMode.SHARED) {
            return entry.exclusiveHolder == -1L;
        }
        if (entry.exclusiveHolder != -1L) {
            return false;
        }
        return entry.sharedHolders.isEmpty()
                || (entry.sharedHolders.size() == 1 && entry.sharedHolders.contains(txId));
    }

    private void applyGrant(RowLockEntry entry, long txId, RowLockMode mode) {
        if (mode == RowLockMode.SHARED) {
            if (entry.exclusiveHolder != txId) {
                entry.sharedHolders.add(txId);
            }
        } else {
            entry.sharedHolders.remove(txId);
            entry.exclusiveHolder = txId;
        }
    }

    private Set<Long> blockingTxIds(RowLockEntry entry, long txId, RowLockMode mode) {
        Set<Long> blockers = new HashSet<>();
        if (entry.exclusiveHolder != -1L && entry.exclusiveHolder != txId) {
            blockers.add(entry.exclusiveHolder);
        }
        if (mode == RowLockMode.EXCLUSIVE) {
            for (long sh : entry.sharedHolders) {
                if (sh != txId) {
                    blockers.add(sh);
                }
            }
        }
        // Account for FIFO queue dependencies ahead of us
        for (RowWaiter w : entry.waiters) {
            if (w.txId != txId && (mode == RowLockMode.EXCLUSIVE || w.mode == RowLockMode.EXCLUSIVE)) {
                blockers.add(w.txId);
            }
        }
        return blockers;
    }

    private void refreshWaitEdges(RowLockEntry entry) {
        Set<Long> preceding = new HashSet<>();
        for (RowWaiter w : entry.waiters) {
            Set<Long> blockers = new HashSet<>();
            if (entry.exclusiveHolder != -1L && entry.exclusiveHolder != w.txId) {
                blockers.add(entry.exclusiveHolder);
            }
            if (w.mode == RowLockMode.EXCLUSIVE) {
                for (long sh : entry.sharedHolders) {
                    if (sh != w.txId) {
                        blockers.add(sh);
                    }
                }
            }
            for (long prev : preceding) {
                if (prev != w.txId) {
                    blockers.add(prev);
                }
            }
            waitingFor.put(w.txId, blockers);
            if (w.mode == RowLockMode.EXCLUSIVE) {
                preceding.add(w.txId);
            }
        }
    }

    private boolean canReach(Set<Long> starts, long targetTxId) {
        if (starts.isEmpty()) {
            return false;
        }
        Deque<Long> queue = new ArrayDeque<>(starts);
        Set<Long> visited = new HashSet<>(starts);
        while (!queue.isEmpty()) {
            long cur = queue.poll();
            if (cur == targetTxId) {
                return true;
            }
            Set<Long> nexts = waitingFor.get(cur);
            if (nexts == null) {
                continue;
            }
            for (long next : nexts) {
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
        }
        return false;
    }

    private void removeWaiter(long key, RowLockEntry entry, RowWaiter waiter) {
        entry.waiters.remove(waiter);
        waitingFor.remove(waiter.txId);
        grantWaiters(entry);
        refreshWaitEdges(entry);
        compact(key, entry);
    }

    /** @return the entry of a locked row, made for this call when an exclusive holder was all there was to know */
    private RowLockEntry entryOf(long key) {
        RowLockEntry entry = rowLockEntries.get(key);
        if (entry == null) {
            entry = new RowLockEntry();
            entry.exclusiveHolder = rowLocks.get(key);
            rowLockEntries.put(key, entry);
            rowLocks.replace(key, IN_ENTRY);
        }
        return entry;
    }

    /** Drops an entry without shared holders and waiters, and with it the lock when it has no holder at all. */
    private void compact(long key, RowLockEntry entry) {
        if (!entry.sharedHolders.isEmpty() || !entry.waiters.isEmpty()) {
            return;
        }
        rowLockEntries.remove(key);
        if (entry.exclusiveHolder != -1L) {
            rowLocks.replace(key, entry.exclusiveHolder);
        } else {
            rowLocks.remove(key, IN_ENTRY);
            rowLockKeys.countReleased(key);
        }
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lockTimeoutMs);
    }

    /** @param request looks at limit itself while it waits */
    private void acquire(TimedRequest request, long deadline, String target, StatementLimit limit) {
        try {
            if (request.isGrantedWithin(Math.max(0L, Math.min(deadline - System.nanoTime(), limit.remainingNanos())))) {
                return;
            }
            limit.check();
            throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                    "Lock wait timeout on " + target + " after " + lockTimeoutMs + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SeonSqlException(SqlState.LOCK_TIMEOUT, "Interrupted while waiting for lock on " + target, e);
        }
    }

    private static final class RowLockEntry {
        final Set<Long> sharedHolders = new HashSet<>(2);
        long exclusiveHolder = -1L;
        final Deque<RowWaiter> waiters = new ArrayDeque<>(1);

        boolean isHeldBy(long txId) {
            return exclusiveHolder == txId || sharedHolders.contains(txId);
        }
    }

    private static final class RowWaiter {
        final long txId;
        final RowLockMode mode;
        final Condition condition;
        boolean granted;

        RowWaiter(long txId, RowLockMode mode, Condition condition) {
            this.txId = txId;
            this.mode = mode;
            this.condition = condition;
        }
    }

    private interface TimedRequest {
        boolean isGrantedWithin(long nanos) throws InterruptedException;
    }

    public interface LockHandle {
        void release();

        /** @return false when it was never granted or is released */
        default boolean isHeld() {
            return true;
        }
    }
}
