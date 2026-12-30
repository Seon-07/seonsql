package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.SmallStack;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.LockManager.TableLockStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableLockTest {
    @Test
    @DisplayName("Every read lock is counted, more than a thread has slots for, and any thread may release it")
    void readersAreCounted() throws Exception {
        // given
        LockManager locks = new LockManager(200);
        List<LockHandle> readers = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            readers.add(locks.acquireRead(i % 2 == 0 ? "t" : "T"));
        }
        locks.acquireRead("other").release();

        // when
        List<TableLockStatus> held = locks.inspect().activeTableLocks();
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            other.submit(() -> readers.forEach(LockHandle::release)).get();
        }
        List<TableLockStatus> atRest = locks.inspect().activeTableLocks();
        LockHandle writer = locks.acquireWrite("t");
        List<TableLockStatus> written = locks.inspect().activeTableLocks();
        writer.release();

        // then
        assertEquals(List.of(new TableLockStatus("t", 100, false)), held);
        assertEquals(List.of(), atRest);
        assertEquals(List.of(new TableLockStatus("t", 0, true)), written);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("A waiting writer holds new readers back once, for a part of its wait, and gets the table after them")
    void writerHoldsReadersBackOnce(boolean isCancellable) throws Exception {
        // given: a cancellable wait looks up every 50 ms, which must not let readers in or start another pause
        LockManager locks = new LockManager(6000);
        StatementLimit limit = isCancellable ? new StatementLimit(0) : StatementLimit.NONE;
        LockHandle present = locks.acquireRead("t");
        AtomicReference<LockHandle> written = new AtomicReference<>();
        Thread writer = startAndAwaitWaiting(() -> written.set(locks.acquireWrite("t", limit)));

        // when
        AtomicReference<LockHandle> late = new AtomicReference<>();
        Thread reader = startAndAwaitWaiting(() -> late.set(locks.acquireRead("t", limit)));
        Thread.sleep(300);
        LockHandle whileHeldBack = late.get();
        List<TableLockStatus> whileWaiting = locks.inspect().activeTableLocks();
        reader.join(5000);
        LockHandle besideWaiting = late.get();
        LockHandle another = locks.acquireRead("t", limit);
        LockHandle whileRead = written.get();
        List.of(present, besideWaiting, another).forEach(LockHandle::release);
        writer.join(5000);

        // then
        assertNull(whileHeldBack);
        assertEquals(List.of(new TableLockStatus("t", 1, false)), whileWaiting);
        assertNull(whileRead);
        assertNotNull(written.get());
        written.get().release();
        assertEquals(List.of(), locks.inspect().activeTableLocks());
    }

    @Test
    @DisplayName("A statement that was refused a table does not count as its reader, and may ask again")
    void refusedReaderHoldsNothing() {
        // given
        LockManager locks = new LockManager(100);
        Transaction tx = new Transaction(1);
        LockHandle writer = locks.acquireWrite("t");

        // when
        assertThrows(SeonSqlException.class, () -> locks.acquireStatementRead(tx, "t"));
        boolean isHeldWhenRefused = tx.hasStatementReadLock("t");
        writer.release();
        locks.acquireStatementRead(tx, "t");
        boolean isHeldWhenGranted = tx.hasStatementReadLock("t");
        tx.releaseStatementLocks();

        // then
        assertFalse(isHeldWhenRefused);
        assertTrue(isHeldWhenGranted);
        assertEquals(List.of(), locks.inspect().activeTableLocks());
    }

    @Test
    @DisplayName("A statement that runs out of stack while it takes or releases a table can still release it")
    void outOfStack() throws Exception {
        // given: a counted reader first, so that the others use slots
        LockManager locks = new LockManager(1000);
        locks.acquireRead("t").release();
        Transaction tx = new Transaction(1);

        // when
        int overflows = SmallStack.repeat(2_000, 60, round -> {
            locks.acquireStatementRead(tx, "t");
            tx.releaseStatementLocks();
        }, tx::releaseStatementLocks);

        // then
        assertTrue(overflows > 20, "precondition: the stack has to run out, but only " + overflows + " times");
        assertEquals(List.of(), locks.inspect().activeTableLocks());
        locks.acquireWrite("t").release();
    }

    @ParameterizedTest
    @EnumSource(GiveUp.class)
    @DisplayName("A writer that gives up during its pause or after it leaves the table to readers and the next writer")
    void writerThatGivesUpLeavesNothing(GiveUp giveUp) throws Exception {
        // given
        LockManager locks = new LockManager(giveUp == GiveUp.TIMEOUT ? 400 : 20_000);
        LockHandle present = locks.acquireRead("t");
        StatementLimit limit = new StatementLimit(0);
        AtomicReference<SqlState> refusal = new AtomicReference<>();
        Thread writer = startAndAwaitWaiting(() -> {
            try {
                locks.acquireWrite("t", limit);
            } catch (SeonSqlException e) {
                refusal.set(e.getSqlState());
            }
        });
        AtomicReference<LockHandle> heldBack = new AtomicReference<>();
        Thread reader = new Thread(() -> heldBack.set(locks.acquireRead("t")));
        reader.start();

        // when
        switch (giveUp) {
            case CANCEL -> limit.cancel();
            case INTERRUPT -> writer.interrupt();
            case TIMEOUT -> { }
        }
        writer.join(3000);
        reader.join(3000);

        // then
        assertFalse(writer.isAlive());
        assertEquals(giveUp == GiveUp.CANCEL ? SqlState.QUERY_CANCELED : SqlState.LOCK_TIMEOUT, refusal.get());
        assertNotNull(heldBack.get());
        LockHandle next = locks.acquireRead("t");
        assertEquals(List.of(new TableLockStatus("t", 3, false)), locks.inspect().activeTableLocks());
        List.of(present, heldBack.get(), next).forEach(LockHandle::release);
        assertEquals(List.of(), locks.inspect().activeTableLocks());
        locks.acquireWrite("t").release();
        locks.discardIfUnused("t");
        assertEquals(0, locks.trackedTableCount());
    }

    @Test
    @DisplayName("A writer that gives up beside another writer does not free the table")
    void writerThatGivesUpKeepsOtherWriter() {
        // given
        LockManager locks = new LockManager(100);
        LockHandle holder = locks.acquireWrite("t");

        // when
        SeonSqlException second = assertThrows(SeonSqlException.class, () -> locks.acquireWrite("t"));
        locks.discardIfUnused("t");
        SeonSqlException reader = assertThrows(SeonSqlException.class, () -> locks.acquireRead("t"));
        holder.release();

        // then
        assertEquals(List.of(SqlState.LOCK_TIMEOUT, SqlState.LOCK_TIMEOUT), List.of(second.getSqlState(), reader.getSqlState()));
        locks.acquireRead("t").release();
        locks.acquireWrite("t").release();
    }

    @Test
    @DisplayName("Readers and writers never meet while writers give up, handles change threads and the lock is discarded")
    void readersAndWritersNeverMeet() throws Exception {
        // given
        LockManager locks = new LockManager(20_000);
        long[] pair = new long[2];
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        ExecutorService releasing = Executors.newFixedThreadPool(2);
        List<Future<Integer>> threads = new ArrayList<>();

        // when
        for (int thread = 0; thread < 8; thread++) {
            Random random = new Random(thread);
            boolean isWriter = thread < 2;
            threads.add(pool.submit(() -> {
                int wrong = 0;
                while (System.nanoTime() < end) {
                    if (random.nextInt(8) == 0) {
                        locks.discardIfUnused("t");
                    }
                    if (!isWriter) {
                        LockHandle read = locks.acquireRead("t");
                        long first = pair[0];
                        for (int i = random.nextInt(200); i > 0; i--) {
                            Thread.onSpinWait();
                        }
                        wrong += first == pair[1] && first == pair[0] ? 0 : 1;
                        if (random.nextInt(4) == 0) {
                            releasing.submit(read::release);
                        } else {
                            read.release();
                        }
                        continue;
                    }
                    StatementLimit limit = new StatementLimit(random.nextInt(3) == 0 ? 1 : 0);
                    try {
                        LockHandle write = locks.acquireWrite("t", limit);
                        long next = pair[0] + 1;
                        pair[0] = next;
                        Thread.yield();
                        wrong += pair[1] == next - 1 ? 0 : 1;
                        pair[1] = next;
                        write.release();
                    } catch (SeonSqlException e) {
                        wrong += e.getSqlState() == SqlState.QUERY_CANCELED ? 0 : 1;
                    }
                    Thread.sleep(0, random.nextInt(200_000));
                }
                return wrong;
            }));
        }
        int wrong = 0;
        for (Future<Integer> thread : threads) {
            wrong += thread.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        releasing.shutdown();
        assertTrue(releasing.awaitTermination(10, TimeUnit.SECONDS));

        // then
        assertEquals(0, wrong);
        assertTrue(pair[0] > 100, "precondition: " + pair[0] + " writes");
        assertEquals(List.of(), locks.inspect().activeTableLocks());
        locks.acquireWrite("t").release();
        locks.discardIfUnused("t");
        assertEquals(0, locks.trackedTableCount());
    }

    private enum GiveUp {
        CANCEL, INTERRUPT, TIMEOUT
    }

    private static Thread startAndAwaitWaiting(Runnable action) throws InterruptedException {
        Thread thread = new Thread(action);
        thread.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.nanoTime() < deadline, "thread never waited");
            Thread.sleep(2);
        }
        return thread;
    }
}
