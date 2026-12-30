package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.LockManager.TableLockStatus;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(180)
class TransactionEndTest {
    private static final int ROUNDS = 20_000;

    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private SeonDatabase db;

    @BeforeEach
    void setUp() {
        db = new SeonDatabase("tx-end-" + UUID.randomUUID(), dir.resolve("db"), 64);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10), (2, 20)");
    }

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        pool.shutdownNow();
        db.close();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CREATE TABLE other (id INT PRIMARY KEY) | SELECT * FROM t                   | UPDATE t SET v = 11 WHERE id = 1          | 2:20 | true",
            "UPDATE t SET v = 21 WHERE id = 2        | UPDATE t SET v = 11 WHERE id = 1  | CREATE TABLE more (id INT PRIMARY KEY)    | 2:21 | true",
            "UPDATE t SET v = 21 WHERE id = 2        | SELECT * FROM t                   | UPDATE t SET v = 22 WHERE id = 2          | 2:21 | true",
            "UPDATE t SET v = 21 WHERE id = 2        | SELECT * FROM t                   | UPDATE t SET v = 22 WHERE id = 2          | 2:20 | false",
            "UPDATE t SET v = 21 WHERE id = 2        | SELECT * FROM t                   | SELECT * FROM t WHERE id = 2 FOR UPDATE   | 2:20 | false",
            "ALTER TABLE t ADD COLUMN w INT          | SELECT 1                          | SELECT * FROM t                           | 2:20 | true"
    })
    @DisplayName("A transaction that another thread ends while it waits for a lock changes nothing afterwards and leaves nothing behind")
    void endedWhileWaiting(String inOther, String first, String waiting, String secondRow,
            boolean isOtherCommitted) throws Exception {
        // given
        Transaction other = db.beginTransaction();
        Transaction tx = db.beginTransaction();
        exec(db, other, inOther);
        exec(db, tx, first);
        Future<QueryResult> late = startAndAwaitWait(tx, waiting);

        // when
        db.rollback(tx);
        LockHandle besideOther = db.getLockManager().tryAcquireWriterPermitNow();
        assertThrows(TimeoutException.class, () -> late.get(50, TimeUnit.MILLISECONDS), "it must not pass the other transaction");
        end(other, isOtherCommitted);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> late.get(20, TimeUnit.SECONDS));

        // then
        assertEquals(SqlState.INVALID_TRANSACTION_STATE, ((SeonSqlException) failure.getCause()).getSqlState());
        assertNull(besideOther, "the other transaction is still a writer");
        assertNothingIsLeft(0);
        assertEquals(List.of("1:10", secondRow), rows(db, "SELECT id, v FROM t ORDER BY id"));
        autocommit(db, "ALTER TABLE t ADD COLUMN x INT");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("While one thread commits or rolls back, the other of the two does nothing")
    void secondEndDoesNothing(boolean isCommitFirst) throws Exception {
        // given
        Transaction reader = openReader();
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 30)");
        Halt halfway = haltAt(isCommitFirst ? "commit.beforeCommitRecord" : "restore.begin");

        // when
        Future<?> first = pool.submit(() -> end(tx, isCommitFirst));
        try {
            halfway.await();
            pool.submit(() -> end(tx, !isCommitFirst)).get(20, TimeUnit.SECONDS);
        } finally {
            halfway.goOn().countDown();
        }
        first.get(20, TimeUnit.SECONDS);

        // then
        assertNothingIsLeft(1);
        assertEquals(isCommitFirst ? "3" : "2", rows(db, "SELECT COUNT(*) FROM t").getFirst());
        assertEquals("2", exec(db, reader, "SELECT COUNT(*) FROM t").getRows().getFirst()[0].asString());
    }

    @Test
    @DisplayName("Of two threads that end the same transactions, only one counts for each; an open one keeps being counted")
    void eachTransactionEndsOnce() throws Exception {
        // given
        Transaction reader = openReader();
        List<Transaction> open = new ArrayList<>();
        for (int i = 0; i < 20_000; i++) {
            open.add(db.beginTransaction());
        }

        // when
        List<Future<?>> enders = new ArrayList<>();
        for (boolean isCommit : new boolean[] {true, false}) {
            enders.add(pool.submit(() -> open.forEach(tx -> end(tx, isCommit))));
        }
        for (Future<?> ender : enders) {
            ender.get(20, TimeUnit.SECONDS);
        }

        // then
        assertNothingIsLeft(1);
        assertEquals("2", exec(db, reader, "SELECT COUNT(*) FROM t").getRows().getFirst()[0].asString());
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("While one thread undoes or commits a transaction, another that waited for DDL in it lets no checkpoint in")
    void noCheckpointBesideEnd(boolean isCommit, boolean isPromoted) throws Exception {
        // given
        Transaction other = db.beginTransaction();
        Transaction tx = db.beginTransaction();
        exec(db, other, "UPDATE t SET v = 21 WHERE id = 2");
        exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1");
        StatementLimit limit = new StatementLimit(0);
        tx.setLimit(limit);
        Future<QueryResult> ddl = startAndAwaitWait(tx, "CREATE TABLE more (id INT PRIMARY KEY)");
        Halt halfway = haltAt(isCommit ? "commit.afterCommitRecord" : "restore.begin");

        // when
        Future<?> ender = pool.submit(() -> end(tx, isCommit));
        LockHandle checkpoint;
        try {
            halfway.await();
            if (isPromoted) {
                db.rollback(other);
            } else {
                limit.cancel();
            }
            assertThrows(ExecutionException.class, () -> ddl.get(20, TimeUnit.SECONDS));
            db.rollback(other);
            checkpoint = db.getLockManager().tryAcquireWriterPermitNow();
        } finally {
            halfway.goOn().countDown();
        }
        ender.get(20, TimeUnit.SECONDS);

        // then
        assertNull(checkpoint, "the changes were neither undone nor handed over yet");
        assertNothingIsLeft(0);
        assertEquals(List.of(isCommit ? "1:11" : "1:10", "2:20"), rows(db, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A statement keeps its snapshot and its tables until it ends, also when another thread ends its transaction")
    void statementKeepsItsTables() throws Exception {
        // given
        Transaction tx = db.beginTransaction();
        db.beginStatement(tx);
        db.acquireStatementReadLock(tx, "t");

        // when
        pool.submit(() -> db.rollback(tx)).get(20, TimeUnit.SECONDS);
        List<TableLockStatus> besideStatement = db.getLockManager().inspect().activeTableLocks();
        int snapshots = db.getTransactionManager().inspect().openSnapshotCount();
        db.endStatement(tx, true);

        // then
        assertEquals(List.of(new TableLockStatus("t", 1, false)), besideStatement);
        assertEquals(1, snapshots);
        assertNothingIsLeft(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("A statement whose end failed for lack of stack is ended by the commit or rollback on its thread")
    void transactionEndsBrokenStatement(boolean isCommit) {
        // given
        Transaction tx = db.beginTransaction();
        db.beginStatement(tx);
        db.acquireStatementReadLock(tx, "t");

        // when
        end(tx, isCommit);

        // then
        assertNothingIsLeft(0);
        autocommit(db, "ALTER TABLE t ADD COLUMN x INT");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("A session also ends a statement that failed to end on another thread")
    void sessionEndsBrokenStatementOfOtherThread(boolean isCommit) throws Exception {
        // given
        Transaction tx = db.beginTransaction();
        EmbeddedSession session = new EmbeddedSession(db);
        Field activeTx = EmbeddedSession.class.getDeclaredField("activeTx");
        activeTx.setAccessible(true);
        activeTx.set(session, tx);
        pool.submit(() -> {
            db.beginStatement(tx);
            db.acquireStatementReadLock(tx, "t");
        }).get(20, TimeUnit.SECONDS);

        // when
        if (isCommit) {
            session.commit();
        } else {
            session.rollback();
        }

        // then
        assertNothingIsLeft(0);
    }

    private enum Work {
        BECOME_DML_WRITER, BECOME_DDL_WRITER, BECOME_DDL_WRITER_AFTER_DML, READ_TABLES, STOP_READING, LOCK_TABLES, LOCK_ROW_OR_SKIP,
        LOCK_ROW_AGAIN, TAKE_SNAPSHOT
    }

    @ParameterizedTest
    @EnumSource(Work.class)
    @DisplayName("Whenever another thread ends a transaction at work, nothing stays behind and nothing is released twice")
    void endedWhileAtWork(Work work) throws Exception {
        // given
        List<String> tables = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            tables.add("t" + i);
            autocommit(db, "CREATE TABLE t" + i + " (id INT PRIMARY KEY)");
        }
        Consumer<Transaction> read = tx -> {
            db.beginStatement(tx);
            try {
                tables.forEach(table -> db.acquireStatementReadLock(tx, table));
            } finally {
                db.endStatement(tx, true);
            }
        };
        Consumer<Transaction> readNothing = tx -> {
            db.beginStatement(tx);
            db.endStatement(tx, true);
        };
        Consumer<Transaction> before = switch (work) {
            case BECOME_DDL_WRITER_AFTER_DML -> tx -> exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1");
            case STOP_READING -> tx -> {
                db.beginStatement(tx);
                tables.forEach(table -> db.acquireStatementReadLock(tx, table));
            };
            case LOCK_TABLES -> db::ensureWriter;
            case LOCK_ROW_AGAIN -> tx -> exec(db, tx, "SELECT * FROM t WHERE id = 1 FOR UPDATE");
            default -> tx -> { };
        };
        Consumer<Transaction> action = switch (work) {
            case BECOME_DML_WRITER -> db::ensureDmlWriter;
            case BECOME_DDL_WRITER, BECOME_DDL_WRITER_AFTER_DML -> db::ensureWriter;
            case READ_TABLES -> read;
            case STOP_READING -> tx -> {
                db.endStatement(tx, true);
                readNothing.accept(tx);
            };
            case TAKE_SNAPSHOT -> readNothing;
            case LOCK_TABLES -> tx -> tables.forEach(table -> db.acquireWriteLock(tx, table));
            case LOCK_ROW_OR_SKIP -> tx -> exec(db, tx, "SELECT * FROM t WHERE id = 1 FOR UPDATE SKIP LOCKED");
            case LOCK_ROW_AGAIN -> tx -> exec(db, tx, "SELECT * FROM t WHERE id = 1 FOR UPDATE");
        };
        int isolation = work == Work.TAKE_SNAPSHOT ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_READ_COMMITTED;
        AtomicBoolean isDone = new AtomicBoolean();
        Future<?> checkpoints = work != Work.BECOME_DDL_WRITER_AFTER_DML ? null : pool.submit(() -> lookForWriters(isDone));

        // when
        try {
            endDuring(ROUNDS, isolation, before, action);
        } finally {
            isDone.set(true);
        }
        if (checkpoints != null) {
            checkpoints.get(20, TimeUnit.SECONDS);
        }

        // then
        assertNothingIsLeft(0);
        tables.forEach(table -> autocommit(db, "ALTER TABLE " + table + " ADD COLUMN x INT"));
        autocommit(db, "ALTER TABLE t ADD COLUMN x INT");
        assertEquals(List.of("1:10", "2:20"), rows(db, "SELECT id, v FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"commit.beforeCommitRecord", "commit.afterCommitRecord"})
    @DisplayName("A rollback after a commit that failed does nothing more")
    void rollbackAfterFailedCommit(String failingPoint) {
        // given
        openReader();
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 30)");
        SeonDatabase.crashHookForTest(point -> {
            if (failingPoint.equals(point)) {
                throw new IllegalStateException("no luck at " + point);
            }
        });

        // when
        assertThrows(RuntimeException.class, () -> db.commit(tx));
        SeonDatabase.crashHookForTest(null);
        db.rollback(tx);

        // then
        assertEquals("commit.afterCommitRecord".equals(failingPoint), db.isPoisoned());
        assertNothingIsLeft(1);
    }

    /** Rolls each transaction back at another point of its action, from the start to a little after the usual end. */
    private void endDuring(int rounds, int isolation, Consumer<Transaction> before, Consumer<Transaction> action) throws Exception {
        AtomicReference<Transaction> atWork = new AtomicReference<>();
        AtomicLong usualNanos = new AtomicLong();
        AtomicBoolean isDone = new AtomicBoolean();
        Future<?> ender = pool.submit(() -> {
            for (int round = 0; !isDone.get(); ) {
                Transaction tx = atWork.get();
                if (tx != null) {
                    long end = System.nanoTime() + usualNanos.get() * (round++ % 64) / 48;
                    while (System.nanoTime() < end) {
                        Thread.onSpinWait();
                    }
                    db.rollback(tx);
                    atWork.set(null);
                }
            }
        });
        int ended = 0;
        int refused = 0;
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (ended < rounds || (refused == 0 || refused == ended) && System.nanoTime() < deadline) {
                ended++;
                Transaction tx = db.beginTransaction(isolation);
                before.accept(tx);
                long start = System.nanoTime();
                atWork.set(tx);
                try {
                    action.accept(tx);
                    usualNanos.set(System.nanoTime() - start);
                } catch (SeonSqlException e) {
                    assertEquals(SqlState.INVALID_TRANSACTION_STATE, e.getSqlState(), e.getMessage());
                    usualNanos.set(Math.max(usualNanos.get(), System.nanoTime() - start));
                    refused++;
                }
                while (atWork.get() != null) {
                    assertFalse(ender.isDone(), "the other thread failed");
                    if (Thread.interrupted()) {
                        throw new InterruptedException("stopped at the time limit of the test");
                    }
                    Thread.onSpinWait();
                }
            }
        } finally {
            isDone.set(true);
        }
        ender.get(20, TimeUnit.SECONDS);
        assertTrue(refused > 0 && refused < ended, "precondition: some come too late, but " + refused + " of " + ended);
    }

    /** Whoever holds the exclusive permit must find no transaction that may still have changes to undo. */
    private void lookForWriters(AtomicBoolean isDone) {
        while (!isDone.get()) {
            LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();
            if (permit != null) {
                List<Long> writers = db.getTransactionManager().inspect().activeTxIds();
                permit.release();
                assertEquals(List.of(), writers);
            }
            LockSupport.parkNanos(10_000L);
        }
    }

    /** Stops the first thread that gets to a point there until it may go on. */
    private record Halt(CountDownLatch isThere, CountDownLatch goOn) {
        void await() throws InterruptedException {
            assertTrue(isThere.await(20, TimeUnit.SECONDS), "it never got there");
        }
    }

    private static Halt haltAt(String haltingPoint) {
        Halt halt = new Halt(new CountDownLatch(1), new CountDownLatch(1));
        SeonDatabase.crashHookForTest(point -> {
            if (haltingPoint.equals(point) && halt.isThere().getCount() > 0) {
                halt.isThere().countDown();
                awaitQuietly(halt.goOn());
            }
        });
        return halt;
    }

    private Transaction openReader() {
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT COUNT(*) FROM t");
        return reader;
    }

    private void end(Transaction tx, boolean isCommit) {
        if (isCommit) {
            db.commit(tx);
        } else {
            db.rollback(tx);
        }
    }

    private void assertNothingIsLeft(int openReaders) {
        assertEquals(openReaders, db.getTransactionManager().openTransactionCount());
        assertEquals(openReaders, db.getTransactionManager().inspect().openSnapshotCount());
        assertEquals(List.of(), db.getTransactionManager().inspect().activeTxIds());
        assertEquals(0, db.getLockManager().trackedRowLockCount());
        LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();
        assertNotNull(permit, "the writer permit is not free");
        permit.release();
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
    }

    private Future<QueryResult> startAndAwaitWait(Transaction tx, String sql) throws InterruptedException {
        AtomicReference<Thread> runner = new AtomicReference<>();
        Future<QueryResult> result = pool.submit(() -> {
            runner.set(Thread.currentThread());
            return exec(db, tx, sql);
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (runner.get() == null || runner.get().getState() != Thread.State.TIMED_WAITING) {
            assertTrue(!result.isDone() && System.nanoTime() < deadline, "it never waited");
            Thread.sleep(1);
        }
        return result;
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
