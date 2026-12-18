package com.seonsql.tx;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.storage.RecordId;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Coordinates database-level DDL/checkpoint barrier, table locks, and S/X row-level locks with deadlock detection.
 * @implNote handles and row locks are owned by transaction id (not thread), so another thread may release them on commit/rollback.
 */
public final class LockManager {
    public static final int MAX_READERS = 65536;
    public static final int MAX_WRITERS = 65536;
    public static final long DEFAULT_LOCK_TIMEOUT_MS = 10_000L;

    /** Shared by concurrent DML writers (1 permit each), exclusive for DDL and checkpoint (MAX_WRITERS permits). */
    private final Semaphore writerBarrier = new Semaphore(MAX_WRITERS, true);
    private final Map<String, Semaphore> tableLocks = new ConcurrentHashMap<>();
    private final long lockTimeoutMs;

    private final ReentrantLock rowGraphLock = new ReentrantLock();
    private final Map<RowLockKey, RowLockEntry> rowLocks = new HashMap<>();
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

    /** Shared database writer permit for concurrent DML writers; blocks only while DDL or checkpoint holds the exclusive barrier. */
    public LockHandle acquireDmlWriterPermit() {
        acquire(writerBarrier, 1, deadline(), "database writer barrier");
        return new LockHandle(writerBarrier, 1);
    }

    /** Exclusive database writer permit for DDL and checkpoint; waits until every active DML writer finishes. */
    public LockHandle acquireWriterPermit() {
        acquire(writerBarrier, MAX_WRITERS, deadline(), "database exclusive barrier");
        return new LockHandle(writerBarrier, MAX_WRITERS);
    }

    /** @return the exclusive writer permit, or null when any writer currently holds the barrier (never waits) */
    public LockHandle tryAcquireWriterPermitNow() {
        return writerBarrier.tryAcquire(MAX_WRITERS) ? new LockHandle(writerBarrier, MAX_WRITERS) : null;
    }

    public LockHandle acquireRead(String tableName) {
        return acquireTable(tableName, 1);
    }

    public LockHandle acquireWrite(String tableName) {
        return acquireTable(tableName, MAX_READERS);
    }

    /** Drops the semaphore of a table name nobody holds, so names of missing tables do not pile up. */
    public void discardIfUnused(String tableName) {
        Semaphore[] retired = new Semaphore[1];
        tableLocks.computeIfPresent(tableName.toLowerCase(), (k, semaphore) -> {
            if (!semaphore.tryAcquire(MAX_READERS)) {
                return semaphore;
            }
            retired[0] = semaphore;
            return null;
        });
        if (retired[0] != null) {
            // released only after the mapping is gone: waiters wake up, see a stale semaphore and retry
            retired[0].release(MAX_READERS);
        }
    }

    int trackedTableCount() {
        return tableLocks.size();
    }

    /**
     * Acquires a SHARED or EXCLUSIVE lock on one row, detecting wait-for cycles immediately (40P01)
     * and timing out after lockTimeoutMs (55P03).
     */
    public RowLockKey acquireRowLock(long txId, String tableName, RecordId rid, RowLockMode mode) {
        RowLockKey key = RowLockKey.of(tableName, rid);
        long deadline = deadline();
        rowGraphLock.lock();
        try {
            RowLockEntry entry = rowLocks.computeIfAbsent(key, k -> new RowLockEntry());
            if (tryGrantImmediate(entry, txId, mode)) {
                return key;
            }
            Set<Long> blockers = blockingTxIds(entry, txId, mode);
            if (canReach(blockers, txId)) {
                cleanupIfEmpty(key, entry);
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
                    if (remaining <= 0L) {
                        removeWaiter(key, entry, waiter);
                        throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                                "Lock wait timeout on row " + tableName + " " + rid + " after " + lockTimeoutMs + " ms");
                    }
                    try {
                        waiter.condition.awaitNanos(remaining);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        removeWaiter(key, entry, waiter);
                        throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                                "Interrupted while waiting for row lock on " + tableName + " " + rid, e);
                    }
                }
                return key;
            } finally {
                waitingFor.remove(txId);
            }
        } finally {
            rowGraphLock.unlock();
        }
    }

    /** Non-blocking attempt used by MVCC GC so GC never waits on active transactions. */
    public boolean tryAcquireRowLockNow(long txId, String tableName, RecordId rid, RowLockMode mode) {
        RowLockKey key = RowLockKey.of(tableName, rid);
        rowGraphLock.lock();
        try {
            RowLockEntry entry = rowLocks.get(key);
            if (entry == null) {
                entry = new RowLockEntry();
                rowLocks.put(key, entry);
            }
            if (tryGrantImmediate(entry, txId, mode)) {
                return true;
            }
            cleanupIfEmpty(key, entry);
            return false;
        } finally {
            rowGraphLock.unlock();
        }
    }

    public void releaseRowLock(long txId, RowLockKey key) {
        rowGraphLock.lock();
        try {
            releaseRowLockLocked(txId, key);
        } finally {
            rowGraphLock.unlock();
        }
    }

    public void releaseRowLocks(long txId, Collection<RowLockKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        rowGraphLock.lock();
        try {
            for (RowLockKey key : keys) {
                releaseRowLockLocked(txId, key);
            }
        } finally {
            rowGraphLock.unlock();
        }
    }

    public int trackedRowLockCount() {
        rowGraphLock.lock();
        try {
            return rowLocks.size();
        } finally {
            rowGraphLock.unlock();
        }
    }

    private void releaseRowLockLocked(long txId, RowLockKey key) {
        RowLockEntry entry = rowLocks.get(key);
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
        cleanupIfEmpty(key, entry);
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

    private void removeWaiter(RowLockKey key, RowLockEntry entry, RowWaiter waiter) {
        entry.waiters.remove(waiter);
        waitingFor.remove(waiter.txId);
        grantWaiters(entry);
        refreshWaitEdges(entry);
        cleanupIfEmpty(key, entry);
    }

    private void cleanupIfEmpty(RowLockKey key, RowLockEntry entry) {
        if (entry.exclusiveHolder == -1L && entry.sharedHolders.isEmpty() && entry.waiters.isEmpty()) {
            rowLocks.remove(key);
        }
    }

    private LockHandle acquireTable(String tableName, int permits) {
        String key = tableName.toLowerCase();
        long deadline = deadline();
        while (true) {
            Semaphore semaphore = tableLocks.computeIfAbsent(key, k -> new Semaphore(MAX_READERS, true));
            acquire(semaphore, permits, deadline, "table " + tableName);
            if (tableLocks.get(key) == semaphore) {
                return new LockHandle(semaphore, permits);
            }
            semaphore.release(permits);
        }
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(lockTimeoutMs);
    }

    private void acquire(Semaphore semaphore, int permits, long deadline, String target) {
        if (semaphore.tryAcquire(permits)) {
            return;
        }
        try {
            long remaining = Math.max(0L, deadline - System.nanoTime());
            if (!semaphore.tryAcquire(permits, remaining, TimeUnit.NANOSECONDS)) {
                throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                        "Lock wait timeout on " + target + " after " + lockTimeoutMs + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SeonSqlException(SqlState.LOCK_TIMEOUT, "Interrupted while waiting for lock on " + target, e);
        }
    }

    private static final class RowLockEntry {
        final Set<Long> sharedHolders = new LinkedHashSet<>();
        long exclusiveHolder = -1L;
        final Deque<RowWaiter> waiters = new ArrayDeque<>();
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

    public record LockHandle(Semaphore semaphore, int permits) {
        public void release() {
            semaphore.release(permits);
        }
    }
}
