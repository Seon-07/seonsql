package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class TransactionConcurrencyTest {
    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("Plain SELECT reads the MVCC snapshot without waiting, while FOR UPDATE waits until a commit from another thread releases the row lock")
    void readerWaitsForWriterCommittedFromAnotherThread() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t1 (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE t2 (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t1 (id, v) VALUES (1, 10)");
        autocommit(db, "INSERT INTO t2 (id, v) VALUES (1, 20)");
        Transaction writer = db.beginTransaction();
        pool.submit(() -> exec(db, writer, "UPDATE t1 SET v = 11 WHERE id = 1")).get(5, TimeUnit.SECONDS);

        // when
        List<String> otherTable = pool.submit(() -> rows(db, "SELECT v FROM t2")).get(1, TimeUnit.SECONDS);
        List<String> snapshotRead = pool.submit(() -> rows(db, "SELECT v FROM t1 WHERE id = 1")).get(1, TimeUnit.SECONDS);
        AtomicReference<Thread> lockerThread = new AtomicReference<>();
        Future<List<String>> blockedLocker = pool.submit(() -> {
            lockerThread.set(Thread.currentThread());
            return rows(db, "SELECT v FROM t1 WHERE id = 1 FOR UPDATE");
        });
        awaitBlocked(lockerThread);
        boolean lockerFinishedEarly = blockedLocker.isDone();
        db.commit(writer);

        // then
        assertEquals(List.of("20"), otherTable);
        assertEquals(List.of("10"), snapshotRead);
        assertFalse(lockerFinishedEarly, "FOR UPDATE must wait while the writer holds the row lock");
        assertEquals(List.of("11"), blockedLocker.get(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("Concurrent writers on different tables proceed without blocking, while a conflicting row lock fails with LOCK_TIMEOUT")
    void secondWriterGetsLockTimeout() throws Exception {
        // given
        SeonDatabase db = open(null, 300);
        autocommit(db, "CREATE TABLE t1 (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE t2 (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t1 (id, v) VALUES (1, 1)");
        Transaction first = db.beginTransaction();
        exec(db, first, "UPDATE t1 SET v = 10 WHERE id = 1");

        // when
        int otherTableCount = pool.submit(() -> autocommit(db, "INSERT INTO t2 (id, v) VALUES (1, 2)").getUpdateCount())
                .get(5, TimeUnit.SECONDS);
        Future<QueryResult> conflicting = pool.submit(() -> autocommit(db, "UPDATE t1 SET v = 20 WHERE id = 1"));
        ExecutionException failure = assertThrows(ExecutionException.class, () -> conflicting.get(5, TimeUnit.SECONDS));
        db.commit(first);

        // then
        assertEquals(1, otherTableCount);
        SeonSqlException cause = assertInstanceOf(SeonSqlException.class, failure.getCause());
        assertEquals(SqlState.LOCK_TIMEOUT, cause.getSqlState());
        assertEquals("55P03", cause.toSQLException().getSQLState());
        assertEquals(1, autocommit(db, "UPDATE t1 SET v = 20 WHERE id = 1").getUpdateCount());
        assertEquals(List.of("1:20"), rows(db, "SELECT id, v FROM t1"));
        assertEquals(List.of("1:2"), rows(db, "SELECT id, v FROM t2"));
    }

    @Test
    @DisplayName("Plain SELECT sees the pre-image without blocking, while SELECT FOR UPDATE times out with LOCK_TIMEOUT and reads the committed value afterwards")
    void readerTimesOutWhileWriterHoldsTable() throws Exception {
        // given
        SeonDatabase db = open(null, 300);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 1)");
        Transaction writer = db.beginTransaction();
        exec(db, writer, "UPDATE t SET v = 2 WHERE id = 1");

        // when
        assertEquals(List.of("1"), pool.submit(() -> rows(db, "SELECT v FROM t")).get(1, TimeUnit.SECONDS));
        Future<List<String>> reader = pool.submit(() -> rows(db, "SELECT v FROM t FOR UPDATE"));
        ExecutionException failure = assertThrows(ExecutionException.class, () -> reader.get(5, TimeUnit.SECONDS));
        db.commit(writer);

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
        assertEquals(List.of("2"), pool.submit(() -> rows(db, "SELECT v FROM t")).get(5, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("One transaction reads a table, writes it, then reads it again without waiting on its own locks")
    void readThenWriteInSameTransaction() {
        // given
        SeonDatabase db = open(null, 300);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 1)");
        Transaction tx = db.beginTransaction();

        // when
        String before = exec(db, tx, "SELECT v FROM t WHERE id = 1").getRows().get(0)[0].asString();
        exec(db, tx, "UPDATE t SET v = 5 WHERE id = 1");
        String inside = exec(db, tx, "SELECT v FROM t WHERE id = 1").getRows().get(0)[0].asString();
        db.commit(tx);

        // then
        assertEquals("1", before);
        assertEquals("5", inside);
        assertEquals(List.of("1:5"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("Interrupting a writer that waits for a table lock keeps the WAL usable and the interrupt flag set")
    void interruptedLockWaitKeepsWalUsable() throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 1)");
        LockHandle heldWrite = db.getLockManager().acquireWrite("t");
        AtomicReference<Thread> writerThread = new AtomicReference<>();
        Future<String> interruptedWrite = pool.submit(() -> {
            writerThread.set(Thread.currentThread());
            try {
                autocommit(db, "INSERT INTO t (id, v) VALUES (2, 2)");
                return "inserted";
            } catch (SeonSqlException e) {
                return e.getSqlState() + " interrupted=" + Thread.currentThread().isInterrupted();
            }
        });
        awaitBlocked(writerThread);

        // when
        writerThread.get().interrupt();
        String outcome = interruptedWrite.get(5, TimeUnit.SECONDS);
        heldWrite.release();
        int inserted = autocommit(db, "INSERT INTO t (id, v) VALUES (3, 3)").getUpdateCount();
        db.simulateCrashForTest();
        SeonDatabase reopened = open(dir.resolve("db"), 5000);

        // then
        assertEquals(SqlState.LOCK_TIMEOUT + " interrupted=true", outcome);
        assertEquals(1, inserted);
        assertEquals(List.of("1:1", "3:3"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A checkpoint requested while a writer is active times out and never writes its uncommitted pages")
    void checkpointDuringActiveWriterKeepsUncommittedPagesOffDisk() throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 300);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'committed')");
        Transaction writer = db.beginTransaction();
        insertRange(db, writer, "t", 2, 200, "uncommitted");

        // when
        Future<?> checkpoint = pool.submit(db::checkpoint);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> checkpoint.get(5, TimeUnit.SECONDS));
        db.simulateCrashForTest();
        SeonDatabase reopened = open(dir.resolve("db"), 300);

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
        assertEquals(List.of("1:committed"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("close() with an active writer returns without waiting and the next open keeps only committed rows")
    void closeWithActiveWriterSkipsCheckpoint() {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'committed')");
        Transaction writer = db.beginTransaction();
        insertRange(db, writer, "t", 2, 100, "uncommitted");

        // when
        long started = System.nanoTime();
        db.close();
        long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        SeonDatabase reopened = open(dir.resolve("db"), 5000);

        // then
        assertTrue(closeMillis < 2000, "close() waited " + closeMillis + " ms for the writer");
        assertEquals(List.of("1:committed"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("NEXT VALUE FOR takes no writer permit: it returns at once beside an active writer, which can still update the table read")
    void nextValueDoesNotWaitForActiveWriter() throws Exception {
        // given
        SeonDatabase db = open(null, 2000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE u (id INT PRIMARY KEY)");
        autocommit(db, "CREATE SEQUENCE s");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 1)");
        Transaction writer = db.beginTransaction();
        exec(db, writer, "INSERT INTO u (id) VALUES (1)");

        // when
        List<String> standalone = pool.submit(() -> rows(db, "SELECT NEXT VALUE FOR s")).get(1, TimeUnit.SECONDS);
        List<String> withTable = pool.submit(() -> rows(db, "SELECT v, NEXT VALUE FOR s FROM t")).get(1, TimeUnit.SECONDS);
        exec(db, writer, "UPDATE t SET v = 2 WHERE id = 1");
        String writerValue = exec(db, writer, "SELECT NEXT VALUE FOR s").getRows().get(0)[0].asString();
        db.commit(writer);

        // then
        assertEquals(List.of("1"), standalone);
        assertEquals(List.of("1:2"), withTable);
        assertEquals("3", writerValue);
        assertEquals(List.of("1:2"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("DROP INDEX that waited for a writer which then rolled back DDL drops the index from the live catalog")
    void dropIndexAfterWaitingForRolledBackWriterDropsLiveIndex() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE users (id INT PRIMARY KEY, email VARCHAR(50))");
        autocommit(db, "CREATE UNIQUE INDEX uq_email ON users (email)");
        autocommit(db, "INSERT INTO users (id, email) VALUES (1, 'a@x')");
        Transaction writer = db.beginTransaction();
        exec(db, writer, "CREATE TABLE other (id INT)");
        AtomicReference<Thread> dropThread = new AtomicReference<>();
        Future<QueryResult> drop = pool.submit(() -> {
            dropThread.set(Thread.currentThread());
            return autocommit(db, "DROP INDEX uq_email");
        });
        awaitBlocked(dropThread);

        // when
        db.rollback(writer);
        drop.get(5, TimeUnit.SECONDS);
        int second = autocommit(db, "INSERT INTO users (id, email) VALUES (2, 'b@x')").getUpdateCount();
        int third = autocommit(db, "INSERT INTO users (id, email) VALUES (3, 'b@x')").getUpdateCount();

        // then
        assertEquals(List.of(), db.getCatalog().getTable("users").getIndexes());
        assertFalse(db.getIndexesForTable("users").containsKey("uq_email"));
        assertEquals(1, second);
        assertEquals(1, third);
        assertEquals(List.of("2", "3"), rows(db, "SELECT id FROM users WHERE email = 'b@x' ORDER BY id"));
    }

    @Test
    @DisplayName("A waiter that gets the row lock from a poisoned writer fails with DATABASE_POISONED instead of reading its uncommitted rows")
    void readerBehindPoisonedWriterDoesNotSeeUncommittedRows() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 1)");
        Transaction writer = db.beginTransaction();
        exec(db, writer, "UPDATE t SET v = 2 WHERE id = 1");
        AtomicReference<Thread> readerThread = new AtomicReference<>();
        Future<List<String>> reader = pool.submit(() -> {
            readerThread.set(Thread.currentThread());
            return rows(db, "SELECT id FROM t ORDER BY id FOR UPDATE");
        });
        awaitBlocked(readerThread);
        SeonDatabase.crashHookForTest(point -> {
            if ("restore.begin".equals(point)) {
                throw new IllegalStateException("injected restore failure");
            }
        });

        // when
        assertThrows(SeonSqlException.class, () -> exec(db, writer, "INSERT INTO t (id, v) VALUES (3, 3), (1, 1)"));
        SeonDatabase.crashHookForTest(null);
        db.rollback(writer);
        ExecutionException failure = assertThrows(ExecutionException.class, () -> reader.get(5, TimeUnit.SECONDS));

        // then
        assertEquals(SqlState.DATABASE_POISONED, assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
    }

    private SeonDatabase open(Path basePath, long lockTimeoutMs) {
        System.setProperty("seonsql.lockTimeoutMs", Long.toString(lockTimeoutMs));
        SeonDatabase db = new SeonDatabase("conc-" + UUID.randomUUID(), basePath, 64);
        opened.add(db);
        return db;
    }

    private static void awaitBlocked(AtomicReference<Thread> holder) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread thread = holder.get();
            if (thread != null && (thread.getState() == Thread.State.TIMED_WAITING || thread.getState() == Thread.State.WAITING)) {
                return;
            }
            Thread.sleep(5);
        }
        fail("thread never blocked on a lock");
    }
}
