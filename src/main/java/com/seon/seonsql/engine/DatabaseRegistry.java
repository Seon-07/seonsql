package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Open databases by key; a file database stays open until JVM shutdown, which checkpoints and closes it. */
public final class DatabaseRegistry {
    private static final Map<String, SeonDatabase> INSTANCES = new ConcurrentHashMap<>();
    private static final Map<String, InitGuard> INIT_GUARDS = new ConcurrentHashMap<>();
    private static final Map<String, Gate> GATES = new ConcurrentHashMap<>();
    private static final System.Logger LOG = System.getLogger(DatabaseRegistry.class.getName());
    private static volatile CloseListener closeListener;
    private static final List<CloseListener> EXTRA_CLOSE_LISTENERS = new CopyOnWriteArrayList<>();

    /** Ends outside users of a database before it closes; both calls may block for a bounded time. */
    public interface CloseListener {
        void beforeClose(String canonicalKey);

        void beforeCloseAll();
    }

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(DatabaseRegistry::closeAll));
    }

    private DatabaseRegistry() {
    }

    /** One listener per JVM. @return the listener this one replaces, or null */
    public static CloseListener setCloseListener(CloseListener listener) {
        CloseListener previous = closeListener;
        closeListener = listener;
        return previous;
    }

    /** Registers an additional close listener (e.g. embedded web console). */
    public static void addCloseListener(CloseListener listener) {
        if (listener != null && !EXTRA_CLOSE_LISTENERS.contains(listener)) {
            EXTRA_CLOSE_LISTENERS.add(listener);
        }
    }

    /** Unregisters an additional close listener. */
    public static void removeCloseListener(CloseListener listener) {
        EXTRA_CLOSE_LISTENERS.remove(listener);
    }

    /**
     * Runs a connect that opens a database and may serve it; no close of the key runs in between.
     * @implNote a remote login must not come through here: a close waits for the remote sessions to end
     */
    public static <T> T connecting(String canonicalKey, Supplier<T> connect) {
        Gate gate = enterGate(canonicalKey);
        try {
            gate.lock.readLock().lock();
            try {
                try {
                    return connect.get();
                } finally {
                    INSTANCES.computeIfPresent(canonicalKey, (k, db) -> {
                        if (gate.newcomers != null && gate.newcomers.contains(Thread.currentThread())) {
                            gate.newcomers = null;
                        }
                        return db;
                    });
                }
            } finally {
                gate.lock.readLock().unlock();
            }
        } finally {
            leaveGate(canonicalKey);
        }
    }

    /**
     * Gives the database of a failing connect back: closes it if a running connect opened it and nobody else has it.
     * @param cause why the connect fails; a failure to close is only added to it
     * @implNote runs under the shared lock the connect holds; waiting for the exclusive one would never end
     */
    public static void abandon(String canonicalKey, Throwable cause) {
        try {
            INSTANCES.computeIfPresent(canonicalKey, (k, db) -> {
                Gate gate = GATES.get(k);
                if (gate == null || gate.newcomers == null || !gate.newcomers.remove(Thread.currentThread())
                        || !gate.newcomers.isEmpty()) {
                    return db;
                }
                gate.newcomers = null;
                InitGuard guard = INIT_GUARDS.get(k);
                if (guard != null) {
                    guard.passed = null;
                }
                db.close();
                return null;
            });
        } catch (RuntimeException | Error closeFailure) {
            cause.addSuppressed(closeFailure);
        }
    }

    private static Gate enterGate(String canonicalKey) {
        return GATES.compute(canonicalKey, (k, existing) -> {
            Gate gate = existing == null ? new Gate() : existing;
            gate.users++;
            return gate;
        });
    }

    private static void leaveGate(String canonicalKey) {
        GATES.computeIfPresent(canonicalKey, (k, gate) -> --gate.users == 0 ? null : gate);
    }

    /**
     * Returns the shared instance; a poisoned file database is closed and reopened, which replays its WAL
     * and keeps its temporary tables, as the application goes on using them.
     * @implNote a poisoned in-memory database is kept as is: reopening it would silently drop all data
     */
    public static SeonDatabase getOrOpen(String canonicalKey, Path basePath) {
        return INSTANCES.compute(canonicalKey, (k, existing) -> {
            Gate gate = GATES.get(k);
            boolean isConnecting = gate != null && gate.lock.getReadHoldCount() > 0;
            if (existing != null && !existing.isClosed()) {
                if (!existing.isPoisoned() || existing.isInMemory()) {
                    if (gate != null && gate.newcomers != null) {
                        if (isConnecting) {
                            gate.newcomers.add(Thread.currentThread());
                        } else {
                            gate.newcomers = null;
                        }
                    }
                    return existing;
                }
                existing.close();
            }
            SeonDatabase opened = new SeonDatabase(canonicalKey, basePath,
                    SeonDatabase.bufferPoolSize(Long.getLong("seonsql.cacheMb"), Runtime.getRuntime().maxMemory()));
            if (existing != null && existing.isPoisoned()) {
                opened.tempTables.takeOver(existing.tempTables, opened.getCatalog());
            }
            if (gate != null) {
                gate.newcomers = isConnecting ? new HashSet<>(Set.of(Thread.currentThread())) : null;
            }
            return opened;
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

    /** Waits for running connects and initializers of the key, so none races an instance opened after the close. */
    public static void closeAndRemove(String canonicalKey) {
        Gate gate = enterGate(canonicalKey);
        try {
            gate.lock.writeLock().lock();
            try {
                InitGuard guard = INIT_GUARDS.get(canonicalKey);
                if (guard != null) {
                    guard.lock.lock();
                }
                try {
                    closeInstance(canonicalKey);
                } finally {
                    if (guard != null) {
                        guard.lock.unlock();
                    }
                }
            } finally {
                gate.lock.writeLock().unlock();
            }
        } finally {
            leaveGate(canonicalKey);
        }
    }

    /** Waits 3 seconds at most for running connects: the one that called System.exit never ends. */
    public static void closeAll() {
        notifyListener(CloseListener::beforeCloseAll);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (String key : INSTANCES.keySet()) {
            Gate gate = enterGate(key);
            boolean isLocked = false;
            try {
                isLocked = gate.lock.writeLock()
                        .tryLock(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                closeInstance(key);
            } catch (Exception ignored) {
            } finally {
                if (isLocked) {
                    gate.lock.writeLock().unlock();
                }
                leaveGate(key);
            }
        }
    }

    private static void closeInstance(String canonicalKey) {
        notifyListener(listener -> listener.beforeClose(canonicalKey));
        INIT_GUARDS.remove(canonicalKey);
        // closed inside the map operation, so a plain getOrOpen waits for the file lock to be free
        INSTANCES.computeIfPresent(canonicalKey, (k, db) -> {
            db.close();
            return null;
        });
    }

    private static void notifyListener(Consumer<CloseListener> call) {
        CloseListener listener = closeListener;
        if (listener != null) {
            try {
                call.accept(listener);
            } catch (RuntimeException | Error e) {
                LOG.log(System.Logger.Level.WARNING, "Close listener failed; the database is closed anyway", e);
            }
        }
        for (CloseListener extra : EXTRA_CLOSE_LISTENERS) {
            try {
                call.accept(extra);
            } catch (RuntimeException | Error e) {
                LOG.log(System.Logger.Level.WARNING, "Close listener failed; the database is closed anyway", e);
            }
        }
    }

    /** Shared by connects, exclusive for a close. */
    private static final class Gate {
        private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        // changed only inside map operations on its key
        private int users;
        // running connects that share an instance one of them opened, null once anyone keeps it;
        // changed only inside INSTANCES operations on its key
        private Set<Thread> newcomers;
    }

    private static final class InitGuard {
        private final ReentrantLock lock = new ReentrantLock();
        // set under the lock and replaced as a whole, so the fast path reads it without the lock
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
