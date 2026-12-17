package com.seonsql.engine;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/** Open databases by key; a file database stays open until JVM shutdown, which checkpoints and closes it. */
public final class DatabaseRegistry {
    private static final Map<String, SeonDatabase> INSTANCES = new ConcurrentHashMap<>();
    private static final Map<String, InitGuard> INIT_GUARDS = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(DatabaseRegistry::closeAll));
    }

    private DatabaseRegistry() {
    }

    /**
     * Returns the shared instance; a poisoned file database is closed and reopened, which replays its WAL.
     * @implNote a poisoned in-memory database is kept as is: reopening it would silently drop all data
     */
    public static SeonDatabase getOrOpen(String canonicalKey, Path basePath) {
        return INSTANCES.compute(canonicalKey, (k, existing) -> {
            if (existing != null && !existing.isClosed()) {
                if (!existing.isPoisoned() || existing.isInMemory()) {
                    return existing;
                }
                existing.close();
            }
            return new SeonDatabase(canonicalKey, basePath, SeonDatabase.DEFAULT_BUFFER_POOL_SIZE);
        });
    }

    /**
     * Opens like {@link #getOrOpen(String, Path)} and runs the initializer once per instance and initId.
     * @implNote initializers of one key run one at a time; a call without an initializer never waits for them
     * @throws SeonSqlException LOCK_TIMEOUT when another initializer of the key runs past the lock timeout
     */
    public static SeonDatabase getOrOpen(String canonicalKey, Path basePath, String initId,
            Consumer<SeonDatabase> initializer) {
        SeonDatabase db = getOrOpen(canonicalKey, basePath);
        InitGuard current = INIT_GUARDS.get(canonicalKey);
        if (current != null && current.hasPassed(db, initId)) {
            return db;
        }
        long timeoutMs = db.getLockManager().getLockTimeoutMs();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        InitGuard guard;
        while (true) {
            guard = INIT_GUARDS.computeIfAbsent(canonicalKey, k -> new InitGuard());
            try {
                if (!guard.lock.tryLock(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    throw new SeonSqlException(SqlState.LOCK_TIMEOUT, "Lock wait timeout on the init script check of "
                            + canonicalKey + " after " + timeoutMs + " ms");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new SeonSqlException(SqlState.LOCK_TIMEOUT,
                        "Interrupted while waiting for the init script check of " + canonicalKey, e);
            }
            // closeAndRemove may have retired this guard while we waited
            if (INIT_GUARDS.get(canonicalKey) == guard) {
                break;
            }
            guard.lock.unlock();
        }
        try {
            db = getOrOpen(canonicalKey, basePath);
            if (!guard.hasPassed(db, initId)) {
                initializer.accept(db);
                guard.markPassed(db, initId);
            }
            return db;
        } finally {
            guard.lock.unlock();
        }
    }

    /** Waits for a running initializer of the key, so it never races a new instance opened after the close. */
    public static void closeAndRemove(String canonicalKey) {
        InitGuard guard = INIT_GUARDS.get(canonicalKey);
        if (guard != null) {
            guard.lock.lock();
        }
        try {
            INIT_GUARDS.remove(canonicalKey);
            SeonDatabase db = INSTANCES.remove(canonicalKey);
            if (db != null) {
                db.close();
            }
        } finally {
            if (guard != null) {
                guard.lock.unlock();
            }
        }
    }

    public static void closeAll() {
        for (String key : INSTANCES.keySet()) {
            SeonDatabase db = INSTANCES.remove(key);
            if (db != null) {
                try {
                    db.close();
                } catch (Exception ignored) {
                }
            }
        }
        INIT_GUARDS.clear();
    }

    private static final class InitGuard {
        private final ReentrantLock lock = new ReentrantLock();
        // replaced as a whole under the lock, so the fast path reads it without the lock
        private volatile Passed passed;

        private boolean hasPassed(SeonDatabase db, String initId) {
            Passed snapshot = passed;
            return snapshot != null && snapshot.db() == db && snapshot.initIds().contains(initId);
        }

        private void markPassed(SeonDatabase db, String initId) {
            Set<String> ids = new HashSet<>();
            Passed snapshot = passed;
            if (snapshot != null && snapshot.db() == db) {
                ids.addAll(snapshot.initIds());
            }
            ids.add(initId);
            passed = new Passed(db, Set.copyOf(ids));
        }
    }

    private record Passed(SeonDatabase db, Set<String> initIds) {
    }
}
