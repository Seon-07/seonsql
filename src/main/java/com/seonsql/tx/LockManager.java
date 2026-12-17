package com.seonsql.tx;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Database writer permit plus per-table reader/writer semaphores.
 * @implNote handles are not owned by a thread, so any thread may release them; every wait is bounded.
 */
public final class LockManager {
    public static final int MAX_READERS = 65536;
    public static final long DEFAULT_LOCK_TIMEOUT_MS = 10_000L;

    private final Semaphore writerPermit = new Semaphore(1, true);
    private final Map<String, Semaphore> tableLocks = new ConcurrentHashMap<>();
    private final long lockTimeoutMs;

    public LockManager() {
        this(Long.getLong("seonsql.lockTimeoutMs", DEFAULT_LOCK_TIMEOUT_MS));
    }

    public LockManager(long lockTimeoutMs) {
        this.lockTimeoutMs = lockTimeoutMs;
    }

    public long getLockTimeoutMs() {
        return lockTimeoutMs;
    }

    public LockHandle acquireWriterPermit() {
        acquire(writerPermit, 1, deadline(), "database writer permit");
        return new LockHandle(writerPermit, 1);
    }

    /** @return the writer permit, or null when a writer currently holds it (never waits) */
    public LockHandle tryAcquireWriterPermitNow() {
        return writerPermit.tryAcquire() ? new LockHandle(writerPermit, 1) : null;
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

    public record LockHandle(Semaphore semaphore, int permits) {
        public void release() {
            semaphore.release(permits);
        }
    }
}
