package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class RowLockTest {
    private static final RecordId ROW = new RecordId(5, 6);

    private final LockManager locks = new LockManager(5000);

    @Test
    @DisplayName("A lock on a row the transaction has locked before comes back with a negative key, an upgrade too")
    void heldBefore() {
        // when
        long shared = locks.acquireRowLock(1, "t", ROW, RowLockMode.SHARED);
        long upgraded = locks.acquireRowLock(1, "T", ROW, RowLockMode.EXCLUSIVE);
        long again = locks.tryAcquireRowLockNow(1, "t", ROW, RowLockMode.SHARED);
        long refused = locks.tryAcquireRowLockNow(2, "t", ROW, RowLockMode.SHARED);
        int tracked = locks.trackedRowLockCount();
        locks.releaseRowLock(1, shared);
        long free = locks.tryAcquireRowLockNow(2, "t", ROW, RowLockMode.EXCLUSIVE);

        // then
        assertTrue(shared > 0);
        assertEquals(-shared, upgraded);
        assertEquals(-shared, again);
        assertEquals(0, refused);
        assertEquals(1, tracked);
        assertEquals(shared, free);
    }

    @ParameterizedTest
    @EnumSource(RowLockMode.class)
    @DisplayName("A row lock without a transaction id is refused, because all without one would share it")
    void refusedWithoutId(RowLockMode mode) {
        // when
        assertThrows(IllegalArgumentException.class, () -> locks.acquireRowLock(0, "t", ROW, mode));
        assertThrows(IllegalArgumentException.class, () -> locks.tryAcquireRowLockNow(0, "t", ROW, mode));

        // then
        assertEquals(0, locks.trackedRowLockCount());
    }

    @Test
    @DisplayName("Shared holders exclude an exclusive request until the last of them is gone")
    void sharedHolders() {
        // given
        long key = locks.acquireRowLock(1, "t", ROW, RowLockMode.SHARED);
        locks.acquireRowLock(2, "t", ROW, RowLockMode.SHARED);

        // when
        long besideTwo = locks.tryAcquireRowLockNow(1, "t", ROW, RowLockMode.EXCLUSIVE);
        locks.releaseRowLock(2, key);
        long alone = locks.tryAcquireRowLockNow(1, "t", ROW, RowLockMode.EXCLUSIVE);
        locks.releaseRowLock(1, key);

        // then
        assertEquals(0, besideTwo);
        assertEquals(-key, alone);
        assertEquals(0, locks.trackedRowLockCount());
    }

    @Test
    @DisplayName("Threads that lock and release at random never share an exclusive lock, never hang and leave no lock behind")
    void randomThreads() throws Exception {
        // given
        int threads = 8;
        int rows = 24;
        String[] tables = {"a", "A", "b"};
        AtomicLongArray exclusive = new AtomicLongArray(2 * rows);
        AtomicIntegerArray shared = new AtomicIntegerArray(2 * rows);
        AtomicLong nextTxId = new AtomicLong();
        AtomicLong refusals = new AtomicLong();
        List<Callable<Integer>> work = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Random random = new Random(t);
            work.add(() -> {
                int violations = 0;
                for (int i = 0; i < 20_000; i++) {
                    Transaction tx = new Transaction(nextTxId.incrementAndGet());
                    // 0 not held, 1 shared, 2 exclusive
                    int[] held = new int[2 * rows];
                    try {
                        for (int n = random.nextInt(6); n >= 0; n--) {
                            int row = random.nextInt(rows);
                            String table = tables[random.nextInt(tables.length)];
                            RowLockMode mode = random.nextInt(3) == 0 ? RowLockMode.SHARED : RowLockMode.EXCLUSIVE;
                            RecordId rid = new RecordId(row / 4, row % 4);
                            long key = random.nextInt(4) == 0 ? locks.tryAcquireRowLockNow(tx.getTxId(), table, rid, mode)
                                    : locks.acquireRowLock(tx.getTxId(), table, rid, mode);
                            if (key == 0) {
                                continue;
                            }
                            tx.registerRowLock(key);
                            int at = "b".equals(table) ? rows + row : row;
                            violations += key < 0 == (held[at] == 0) ? 1 : 0;
                            if (mode == RowLockMode.EXCLUSIVE && held[at] != 2) {
                                violations += exclusive.compareAndSet(at, 0, tx.getTxId()) ? 0 : 1;
                                violations += shared.get(at) == (held[at] == 1 ? 1 : 0) ? 0 : 1;
                                if (held[at] == 1) {
                                    shared.decrementAndGet(at);
                                }
                                held[at] = 2;
                            } else if (mode == RowLockMode.SHARED && held[at] == 0) {
                                shared.incrementAndGet(at);
                                violations += exclusive.get(at) == 0 ? 0 : 1;
                                held[at] = 1;
                            }
                        }
                    } catch (SeonSqlException e) {
                        assertEquals(SqlState.DEADLOCK_DETECTED, e.getSqlState());
                        refusals.incrementAndGet();
                    }
                    for (int at = 0; at < held.length; at++) {
                        if (held[at] == 2) {
                            violations += exclusive.compareAndSet(at, tx.getTxId(), 0) ? 0 : 1;
                        } else if (held[at] == 1) {
                            shared.decrementAndGet(at);
                        }
                    }
                    locks.releaseRowLocks(tx.getTxId(), tx.takeAllRowLocks());
                }
                return violations;
            });
        }

        // when
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        int violations = 0;
        try {
            for (Future<Integer> done : pool.invokeAll(work, 100, TimeUnit.SECONDS)) {
                violations += done.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // then
        assertEquals(0, violations);
        assertEquals(0, locks.trackedRowLockCount());
        assertTrue(refusals.get() > 0, "precondition: deadlocks happened");
    }
}
