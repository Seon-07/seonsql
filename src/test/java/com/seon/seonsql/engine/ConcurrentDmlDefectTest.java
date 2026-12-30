package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.BufferFrame;
import com.seon.seonsql.storage.HeapCursor;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.tx.TransactionManager;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import com.seon.seonsql.wal.WalManager;
import com.seon.seonsql.wal.WalRecordType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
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
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ConcurrentDmlDefectTest {
    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("An UPDATE by primary key always reports its row while MVCC garbage collection runs beside it")
    void updateNeverMissesRowDuringGc() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 0), (2, 0), (3, 0), (4, 0)");
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);

        // when
        Future<?> gc = pool.submit(() -> {
            while (System.nanoTime() < end) {
                db.runMvccGc();
            }
        });
        List<Future<int[]>> updaters = new ArrayList<>();
        for (int id = 1; id <= 4; id++) {
            String sql = "UPDATE t SET v = v + 1 WHERE id = " + id;
            updaters.add(pool.submit(() -> {
                int[] result = new int[2];
                while (System.nanoTime() < end) {
                    result[0]++;
                    result[1] += 1 - autocommit(db, sql).getUpdateCount();
                }
                return result;
            }));
        }
        int updates = 0;
        int missed = 0;
        for (Future<int[]> updater : updaters) {
            int[] result = updater.get(30, TimeUnit.SECONDS);
            updates += result[0];
            missed += result[1];
        }
        gc.get(30, TimeUnit.SECONDS);

        // then
        assertEquals(0, missed, "of " + updates + " updates");
        assertEquals(List.of(Integer.toString(updates)), rows(db, "SELECT SUM(v) FROM t"));
    }

    @Test
    @DisplayName("A key whose DELETE is rolled back during the unique check of an INSERT is still a duplicate")
    void rolledBackDeleteStaysDuplicate() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction deleter = db.beginTransaction();
        exec(db, deleter, "DELETE FROM t WHERE id = 1");
        Transaction inserter = db.beginTransaction();
        // gets its id now, not behind the lock that is held below
        db.ensureDmlWriter(inserter);
        Field lockField = TransactionManager.class.getDeclaredField("lock");
        lockField.setAccessible(true);
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<SqlState> insert;

        // when
        synchronized (lockField.get(db.getTransactionManager())) {
            insert = pool.submit(() -> {
                thread.set(Thread.currentThread());
                try {
                    db.insertRow(inserter, db.getCatalog().getTable("t"), new Value[] {Value.ofInt(1), Value.ofInt(99)});
                    return null;
                } catch (SeonSqlException e) {
                    return e.getSqlState();
                }
            });
            awaitState(thread, Thread.State.BLOCKED);
            db.rollback(deleter);
        }
        SqlState outcome = insert.get(5, TimeUnit.SECONDS);
        db.rollback(inserter);

        // then
        assertEquals(SqlState.UNIQUE_VIOLATION, outcome);
        assertEquals(List.of("1:10"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("A scan that read rows of a transaction before its rollback does not return them afterwards")
    void scanDoesNotSeeRolledBackRows() {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        Transaction writer = db.beginTransaction();
        exec(db, writer, "INSERT INTO t (id, v) VALUES (2, 20)");
        exec(db, writer, "UPDATE t SET v = 11 WHERE id = 1");

        // when
        HeapCursor scanned = db.getTableHeap("t").newCursor(new RowReader());
        scanned.loadPage(db.getCatalog().getTable("t").lastPageId());
        db.rollback(writer);
        List<String> seen = resolve(db, reader, scanned);

        // then
        assertEquals(3, scanned.size());
        assertEquals(List.of("1:10"), seen);
        db.commit(reader);
    }

    @Test
    @DisplayName("A scan that read rows of a failing statement does not return them after the statement is undone")
    void scanDoesNotSeeRowsOfUndoneStatement() {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        Transaction writer = db.beginTransaction();
        HeapCursor scanned = db.getTableHeap("t").newCursor(new RowReader());
        SeonDatabase.crashHookForTest(point -> {
            if ("restore.begin".equals(point)) {
                scanned.loadPage(db.getCatalog().getTable("t").lastPageId());
            }
        });

        // when
        try {
            assertThrows(SeonSqlException.class, () -> exec(db, writer, "INSERT INTO t (id, v) VALUES (2, 20), (1, 99)"));
        } finally {
            SeonDatabase.crashHookForTest(null);
        }
        List<String> seen = resolve(db, reader, scanned);
        exec(db, writer, "INSERT INTO t (id, v) VALUES (3, 30)");
        db.commit(writer);
        List<String> seenAfterReuse = resolve(db, reader, scanned);

        // then
        assertEquals(3, scanned.size());
        assertEquals(List.of("1:10"), seen);
        assertEquals(List.of("1:10"), seenAfterReuse);
        db.commit(reader);
        assertEquals(List.of("1:10", "3:30"), rows(db, "SELECT id, v FROM t ORDER BY id"));
    }

    @ParameterizedTest(name = "{0} indexed={1}")
    @DisplayName("A statement that waits for its first row still judges all later rows by its own snapshot")
    @CsvSource(delimiter = '|', value = {
            "SELECT id FROM t WHERE v = 0 FOR UPDATE                                   | false",
            "SELECT id FROM t WHERE v = 0 FOR UPDATE                                   | true",
            "SELECT id FROM t WHERE v = 0 AND NEXT VALUE FOR s > 0 FOR UPDATE          | false",
            "UPDATE t SET v = v + 10 WHERE v = 0                                       | false",
            "UPDATE t SET v = v + 10 WHERE v = 0                                       | true",
            "UPDATE t SET v = v + 10 WHERE v = 0 AND NEXT VALUE FOR s > 0              | false",
            "UPDATE t SET v = v + 10 WHERE v = 0 AND NEXT VALUE FOR s > 0              | true",
            "DELETE FROM t WHERE v = 0                                                 | false",
            "DELETE FROM t WHERE v = 0                                                 | true",
            "DELETE FROM t WHERE v = 0 AND NEXT VALUE FOR s > 0                        | true"
    })
    void waitOnFirstRowKeepsSnapshot(String sql, boolean isIndexed) throws Exception {
        // given
        SeonDatabase db = openWithRows(5000, isIndexed);
        Transaction holder = db.beginTransaction();
        exec(db, holder, "UPDATE t SET v = 1 WHERE id = 1 OR id = 290");
        exec(db, holder, "UPDATE t SET p = 'moved' WHERE id = 280");
        exec(db, holder, "DELETE FROM t WHERE id = 270");
        exec(db, holder, "INSERT INTO t (id, v, p) VALUES (1000, 0, 'new')");
        Transaction waiter = db.beginTransaction();
        long hitsBefore = db.getIndexHitCount();

        // when
        Future<QueryResult> waiting = startAndAwait(db, waiter, sql, Thread.State.TIMED_WAITING);
        db.commit(holder);
        db.runMvccGc();
        QueryResult result = waiting.get(10, TimeUnit.SECONDS);
        db.commit(waiter);

        // then
        assertEquals(isIndexed ? 1 : 0, db.getIndexHitCount() - hitsBefore);
        if (sql.startsWith("SELECT")) {
            List<Integer> locked = result.getRows().stream().map(row -> row[0].asInt()).toList();
            assertEquals(297, locked.size());
            assertTrue(locked.contains(280) && !locked.contains(1) && !locked.contains(270) && !locked.contains(290) && !locked.contains(1000));
            return;
        }
        assertEquals(297, result.getUpdateCount());
        assertEquals(List.of("1:1", "290:1", "1000:0"), rows(db, "SELECT id, v FROM t WHERE v < 10 ORDER BY id"));
        assertEquals(sql.startsWith("UPDATE") ? List.of("10:moved") : List.of(), rows(db, "SELECT v, p FROM t WHERE id = 280"));
    }

    @ParameterizedTest(name = "{0} indexed={1}")
    @DisplayName("Under REPEATABLE READ the waiting statement fails when the holder commits and gets every row when it rolls back")
    @CsvSource(delimiter = '|', value = {
            "SELECT id FROM t WHERE v = 0 FOR UPDATE | false",
            "SELECT id FROM t WHERE v = 0 FOR UPDATE | true",
            "UPDATE t SET v = v + 10 WHERE v = 0     | false",
            "UPDATE t SET v = v + 10 WHERE v = 0     | true",
            "DELETE FROM t WHERE v = 0               | false",
            "DELETE FROM t WHERE v = 0               | true"
    })
    void waitUnderRepeatableRead(String sql, boolean isIndexed) throws Exception {
        SeonDatabase db = openWithRows(5000, isIndexed);
        for (boolean isCommitted : new boolean[] {false, true}) {
            // given
            Transaction holder = db.beginTransaction();
            exec(db, holder, "UPDATE t SET p = 'moved' WHERE id = 1 OR id = 290");
            exec(db, holder, "INSERT INTO t (id, v, p) VALUES (1000, 0, 'new')");
            Transaction waiter = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);

            // when
            Future<QueryResult> waiting = startAndAwait(db, waiter, sql, Thread.State.TIMED_WAITING);
            if (isCommitted) {
                db.commit(holder);
            } else {
                db.rollback(holder);
            }
            db.runMvccGc();

            // then
            if (isCommitted) {
                ExecutionException failure = assertThrows(ExecutionException.class, () -> waiting.get(10, TimeUnit.SECONDS));
                assertEquals(SqlState.SERIALIZATION_FAILURE, assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
            } else {
                QueryResult result = waiting.get(10, TimeUnit.SECONDS);
                assertEquals(300, sql.startsWith("SELECT") ? result.getRows().size() : result.getUpdateCount());
            }
            db.rollback(waiter);
        }
        assertEquals(List.of("301:0"), rows(db, "SELECT COUNT(*), SUM(v) FROM t"));
    }

    @ParameterizedTest(name = "{0} indexed={1}")
    @DisplayName("A statement holds no row lock while it still reads pages, or statements over the same rows deadlock more often")
    @CsvSource(delimiter = '|', value = {
            "SELECT id FROM t WHERE v = 0 FOR UPDATE                                   | false",
            "SELECT id FROM t WHERE v = 0 FOR UPDATE                                   | true",
            "SELECT t.id FROM t JOIN one ON t.v = one.id FOR UPDATE                    | false",
            "SELECT t.id FROM one JOIN t ON t.v = one.id FOR UPDATE                    | false",
            "UPDATE t SET v = v + 10                                                   | false",
            "UPDATE t SET v = v + 10 WHERE v = 0                                       | true",
            "UPDATE t SET v = v + 10 WHERE v + 1 = 1                                   | false",
            "DELETE FROM t WHERE v = (SELECT MIN(id) FROM one)                         | false",
            "DELETE FROM t WHERE v = 0                                                 | true"
    })
    void locksAfterTheLastPage(String sql, boolean isIndexed) throws Exception {
        // given
        SeonDatabase db = openWithRows(1500, isIndexed);
        List<String> readOrder = rows(db, "SELECT id FROM t WHERE v = 0 FOR UPDATE");
        RecordId firstRow = pkRid(db, "t", Integer.parseInt(readOrder.get(0)));
        int lastPageId = pkRid(db, "t", Integer.parseInt(readOrder.get(readOrder.size() - 1))).pageId();
        BufferFrame frame = db.getBufferPool().fetchPage(lastPageId);
        Transaction reading = db.beginTransaction();
        Transaction other = db.beginTransaction();
        Future<QueryResult> statement;

        // when
        try {
            synchronized (frame) {
                statement = startAndAwait(db, reading, sql, Thread.State.BLOCKED);
                db.acquireRowLock(other, "t", firstRow, RowLockMode.EXCLUSIVE);
                db.rollback(other);
            }
        } finally {
            db.getBufferPool().unpinPage(lastPageId, false);
        }

        // then
        QueryResult result = statement.get(10, TimeUnit.SECONDS);
        assertEquals(300, sql.startsWith("SELECT") ? result.getRows().size() : result.getUpdateCount());
        db.commit(reading);
    }

    @Test
    @DisplayName("A join FOR UPDATE follows and locks rows on every page of the joined table")
    void joinForUpdateLocksLaterPages() throws Exception {
        // given
        SeonDatabase db = open(null, 1500);
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO p (id) VALUES (0), (1)");
        autocommit(db, "CREATE TABLE c (id INT PRIMARY KEY, pid INT, v VARCHAR(200))");
        for (int id = 1; id <= 300; id++) {
            autocommit(db, "INSERT INTO c (id, pid, v) VALUES (" + id + ", " + id % 2 + ", '" + "x".repeat(150) + "')");
        }
        assertTrue(db.getCatalog().getTable("c").pageCount() > 5);
        Transaction holder = db.beginTransaction();
        exec(db, holder, "DELETE FROM c WHERE id = 1");
        exec(db, holder, "UPDATE c SET v = 'moved' WHERE id = 299");
        AtomicReference<Thread> thread = new AtomicReference<>();
        Transaction waiter = db.beginTransaction();

        // when
        Future<QueryResult> waiting = pool.submit(() -> {
            thread.set(Thread.currentThread());
            return exec(db, waiter, "SELECT c.id, c.v FROM p JOIN c ON c.pid = p.id WHERE p.id = 1 FOR UPDATE");
        });
        awaitState(thread, Thread.State.TIMED_WAITING);
        db.commit(holder);
        List<Value[]> joined = waiting.get(10, TimeUnit.SECONDS).getRows();

        // then
        assertEquals(149, joined.size());
        assertEquals(List.of("moved"), joined.stream().filter(row -> row[0].asInt() == 299).map(row -> row[1].asString()).toList());
        SeonSqlException blocked = assertThrows(SeonSqlException.class, () -> autocommit(db, "DELETE FROM c WHERE id = 297"));
        assertEquals(SqlState.LOCK_TIMEOUT, blocked.getSqlState());
        db.commit(waiter);
    }

    @Test
    @DisplayName("Rollbacks alone clean up what they leave for older readers once those readers are gone")
    void rollbacksLeaveNoVersionsBehind() {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        List<RecordId> used = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            Transaction writer = db.beginTransaction();
            for (int id = 2; id <= 30; id++) {
                exec(db, writer, "INSERT INTO t (id, v) VALUES (" + id + ", '" + "x".repeat(500) + "')");
                used.add(pkRid(db, "t", id));
            }
            db.rollback(writer);
        }

        // when
        db.commit(reader);
        Transaction last = db.beginTransaction();
        exec(db, last, "INSERT INTO t (id, v) VALUES (2, 'x')");
        db.rollback(last);

        // then
        assertEquals(0, used.stream().filter(rid -> db.getVersionStore().getHead("t", rid) != null).count());
        assertEquals(List.of("1:a"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("A row that ALTER TABLE moves into the slot of a rolled back INSERT stays visible")
    void alterMovesRowIntoRolledBackSlot() {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, '" + "x".repeat(10) + "')");
        autocommit(db, "INSERT INTO t (id, v) VALUES (2, '" + "x".repeat(1800) + "')");
        autocommit(db, "INSERT INTO t (id, v) VALUES (3, '" + "x".repeat(1800) + "')");
        autocommit(db, "INSERT INTO t (id, v) VALUES (5, '" + "x".repeat(700) + "')");
        Transaction undone = db.beginTransaction();
        exec(db, undone, "INSERT INTO t (id, v) VALUES (4, '" + "x".repeat(300) + "')");
        RecordId freed = pkRid(db, "t", 4);
        Transaction reader = db.beginTransaction();
        db.rollback(undone);
        assertNull(db.getTableHeap("t").read(freed));

        // when
        autocommit(db, "ALTER TABLE t ADD COLUMN c VARCHAR(600) DEFAULT '" + "d".repeat(500) + "'");
        db.commit(reader);

        // then
        assertNotNull(db.getTableHeap("t").read(freed), "a moved row must have taken the freed slot");
        assertEquals(List.of("1", "2", "3", "5"), rows(db, "SELECT id FROM t ORDER BY id"));
        assertEquals(List.of("1"), rows(db, "SELECT id FROM t WHERE id = 1"));
        SeonSqlException duplicate = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'dup')"));
        assertEquals(SqlState.UNIQUE_VIOLATION, duplicate.getSqlState());
    }

    @Test
    @DisplayName("A failed INSERT logs its compensation before the slot is free for other transactions")
    void insertCompensationIsLoggedBeforeSlotIsFree() throws Exception {
        assertCompensationLoggedBeforeSlotIsFree("INSERT INTO t (id, v) VALUES (3, 'x'), (1, 'dup')");
    }

    @Test
    @DisplayName("A failed UPDATE logs its compensation before the slot of the new version is free for other transactions")
    void updateCompensationIsLoggedBeforeSlotIsFree() throws Exception {
        assertCompensationLoggedBeforeSlotIsFree("UPDATE t SET id = 1 WHERE id = 2");
    }

    @Test
    @DisplayName("A row committed into the slot of a rolled back INSERT survives a crash")
    void rowInSlotOfRolledBackInsertSurvivesCrash() {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction undone = db.beginTransaction();
        exec(db, undone, "INSERT INTO t (id, v) VALUES (2, 20)");
        exec(db, undone, "UPDATE t SET v = 11 WHERE id = 1");
        RecordId freed = pkRid(db, "t", 2);
        db.rollback(undone);

        // when
        autocommit(db, "INSERT INTO t (id, v) VALUES (3, 30)");
        RecordId reused = pkRid(db, "t", 3);
        db.getBufferPool().flushAll();
        db.simulateCrashForTest();
        SeonDatabase reopened = open(dir.resolve("db"), 5000);

        // then
        assertEquals(freed, reused);
        assertEquals(List.of("1:10", "3:30"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("An INSERT that chose a page before a rollback dropped it from the table goes to another page")
    void insertDoesNotUseDroppedPage() throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        Transaction undone = db.beginTransaction();
        exec(db, undone, "INSERT INTO t (id, v) VALUES (1, 10)");
        int pageId = pkRid(db, "t", 1).pageId();
        BufferFrame frame = db.getBufferPool().fetchPage(pageId);
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<QueryResult> insert;

        // when
        synchronized (frame) {
            insert = pool.submit(() -> {
                thread.set(Thread.currentThread());
                return autocommit(db, "INSERT INTO t (id, v) VALUES (2, 20)");
            });
            awaitState(thread, Thread.State.BLOCKED);
            db.rollback(undone);
        }
        db.getBufferPool().unpinPage(pageId, false);
        insert.get(5, TimeUnit.SECONDS);

        // then
        assertEquals(List.of("2:20"), rows(db, "SELECT id, v FROM t"));
        db.checkpoint();
        db.simulateCrashForTest();
        assertEquals(List.of("2:20"), rows(open(dir.resolve("db"), 5000), "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("No row gets lost on a page between the empty check of a rollback and its removal from the table")
    void pageIsEmptyWhenRollbackDropsIt() throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE u (id INT PRIMARY KEY)");
        Transaction undone = db.beginTransaction();
        exec(db, undone, "INSERT INTO u (id) VALUES (1)");
        assertThrows(SeonSqlException.class, () -> exec(db, undone, "INSERT INTO t (id, v) VALUES (1, 10), (1, 11)"));
        TableMetadata meta = db.getCatalog().getTable("t");
        Thread rollback = new Thread(() -> db.rollback(undone));

        // when
        boolean isPageLocked;
        synchronized (meta) {
            rollback.start();
            awaitState(new AtomicReference<>(rollback), Thread.State.BLOCKED);
            isPageLocked = Arrays.stream(ManagementFactory.getThreadMXBean()
                            .getThreadInfo(new long[] {rollback.threadId()}, true, false)[0].getLockedMonitors())
                    .anyMatch(monitor -> monitor.getClassName().equals(BufferFrame.class.getName()));
            if (!isPageLocked) {
                autocommit(db, "INSERT INTO t (id, v) VALUES (2, 20)");
            }
        }
        rollback.join(5000);
        if (isPageLocked) {
            autocommit(db, "INSERT INTO t (id, v) VALUES (2, 20)");
        }

        // then
        assertFalse(rollback.isAlive());
        assertEquals(List.of("2:20"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("DDL after row changes goes ahead of a queued checkpoint, so a crash before the commit keeps none of the changes")
    void crashAfterDdlBehindQueuedCheckpoint() throws Exception {
        assertEquals(List.of("1:10"), rowsAfterDdlBehindQueuedCheckpoint("open"));
    }

    @Test
    @DisplayName("Row changes followed by DDL behind a queued checkpoint survive the commit and a crash")
    void commitAfterDdlBehindQueuedCheckpoint() throws Exception {
        assertEquals(List.of("1:11", "2:20"), rowsAfterDdlBehindQueuedCheckpoint("commit"));
    }

    @Test
    @DisplayName("Row changes followed by DDL behind a queued checkpoint are gone after the rollback and a crash")
    void rollbackAfterDdlBehindQueuedCheckpoint() throws Exception {
        assertEquals(List.of("1:10", "9:90"), rowsAfterDdlBehindQueuedCheckpoint("rollback"));
    }

    @Test
    @DisplayName("When two writers both ask for DDL the second fails at once with 40P01 and its rollback lets the first go on")
    void secondDdlUpgradeIsDeadlock() throws Exception {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        Transaction first = db.beginTransaction();
        exec(db, first, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction second = db.beginTransaction();
        exec(db, second, "INSERT INTO t (id, v) VALUES (2, 20)");
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<QueryResult> firstDdl = pool.submit(() -> {
            thread.set(Thread.currentThread());
            return exec(db, first, "CREATE TABLE a (id INT)");
        });
        awaitState(thread, Thread.State.TIMED_WAITING);

        // when
        long started = System.nanoTime();
        SeonSqlException failure = assertThrows(SeonSqlException.class, () -> exec(db, second, "CREATE TABLE b (id INT)"));
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        boolean isFirstStillWaiting = !firstDdl.isDone();
        db.rollback(second);
        firstDdl.get(5, TimeUnit.SECONDS);
        db.commit(first);

        // then
        assertEquals(SqlState.DEADLOCK_DETECTED, failure.getSqlState());
        assertEquals("40P01", failure.toSQLException().getSQLState());
        assertTrue(waitedMs < 1000, "failed after " + waitedMs + " ms");
        assertTrue(isFirstStillWaiting);
        assertEquals(List.of("1:10"), rows(db, "SELECT id, v FROM t"));
        assertTrue(db.getCatalog().hasTable("a"));
        assertFalse(db.getCatalog().hasTable("b"));
    }

    @Test
    @DisplayName("A writer whose DDL times out keeps checkpoints out until it is rolled back")
    void timedOutDdlKeepsWriterPermit() throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 300);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction other = db.beginTransaction();
        exec(db, other, "INSERT INTO t (id, v) VALUES (2, 20)");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1");

        // when
        SeonSqlException timeout = assertThrows(SeonSqlException.class, () -> exec(db, tx, "CREATE TABLE a (id INT)"));
        db.commit(other);
        ExecutionException checkpoint = assertThrows(ExecutionException.class,
                () -> pool.submit(db::checkpoint).get(5, TimeUnit.SECONDS));
        db.rollback(tx);
        db.checkpoint();
        db.simulateCrashForTest();

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, timeout.getSqlState());
        assertEquals("Lock wait timeout on database exclusive barrier after 300 ms", timeout.getMessage());
        assertEquals(SqlState.LOCK_TIMEOUT, assertInstanceOf(SeonSqlException.class, checkpoint.getCause()).getSqlState());
        assertEquals(List.of("1:10", "2:20"), rows(open(dir.resolve("db"), 300), "SELECT id, v FROM t ORDER BY id"));
    }

    private List<String> rowsAfterDdlBehindQueuedCheckpoint(String end) throws Exception {
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE u (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction other = db.beginTransaction();
        exec(db, other, "INSERT INTO u (id, v) VALUES (1, 1)");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (2, 20)");
        exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1");
        AtomicReference<Thread> checkpointThread = new AtomicReference<>();
        Future<?> checkpoint = pool.submit(() -> {
            checkpointThread.set(Thread.currentThread());
            db.checkpoint();
        });
        awaitState(checkpointThread, Thread.State.TIMED_WAITING);
        AtomicReference<Thread> ddlThread = new AtomicReference<>();
        Future<QueryResult> ddl = pool.submit(() -> {
            ddlThread.set(Thread.currentThread());
            return exec(db, tx, "CREATE TABLE other (id INT PRIMARY KEY)");
        });
        awaitState(ddlThread, Thread.State.TIMED_WAITING);
        db.commit(other);
        ddl.get(10, TimeUnit.SECONDS);
        if (!"open".equals(end)) {
            if ("commit".equals(end)) {
                db.commit(tx);
            } else {
                db.rollback(tx);
                autocommit(db, "INSERT INTO t (id, v) VALUES (9, 90)");
            }
            checkpoint.get(10, TimeUnit.SECONDS);
        }
        db.simulateCrashForTest();
        return rows(open(dir.resolve("db"), 5000), "SELECT id, v FROM t ORDER BY id");
    }

    private void assertCompensationLoggedBeforeSlotIsFree(String failingSql) throws Exception {
        // given
        SeonDatabase db = open(dir.resolve("db"), 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        Transaction holder = db.beginTransaction();
        exec(db, holder, "INSERT INTO t (id, v) VALUES (1, '" + "x".repeat(3700) + "')");
        autocommit(db, "INSERT INTO t (id, v) VALUES (2, '" + "y".repeat(500) + "')");
        int pageId = pkRid(db, "t", 2).pageId();
        assertNotEquals(pkRid(db, "t", 1).pageId(), pageId);
        Transaction failing = db.beginTransaction();
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<SqlState> outcome = pool.submit(() -> {
            thread.set(Thread.currentThread());
            try {
                exec(db, failing, failingSql);
                return null;
            } catch (SeonSqlException e) {
                return e.getSqlState();
            }
        });
        awaitState(thread, Thread.State.TIMED_WAITING);
        long loggedBefore = countRowDeletes();

        // when
        long loggedWhileSlotIsTaken;
        BufferFrame frame = db.getBufferPool().fetchPage(pageId);
        synchronized (frame) {
            db.commit(holder);
            awaitState(thread, Thread.State.BLOCKED);
            loggedWhileSlotIsTaken = countRowDeletes();
        }
        db.getBufferPool().unpinPage(pageId, false);

        // then
        assertEquals(SqlState.UNIQUE_VIOLATION, outcome.get(5, TimeUnit.SECONDS));
        assertEquals(loggedBefore + 1, loggedWhileSlotIsTaken);
        db.commit(failing);
        db.simulateCrashForTest();
        assertEquals(List.of("1", "2"), rows(open(dir.resolve("db"), 5000), "SELECT id FROM t ORDER BY id"));
    }

    private long countRowDeletes() throws Exception {
        Path copy = dir.resolve("copy.wal");
        Files.copy(dir.resolve("db.wal"), copy, StandardCopyOption.REPLACE_EXISTING);
        try (WalManager wal = new WalManager(copy)) {
            return wal.readRecordsSinceLastCheckpoint().stream().filter(r -> r.type() == WalRecordType.ROW_DELETE).count();
        }
    }

    private static List<String> resolve(SeonDatabase db, Transaction reader, HeapCursor scanned) {
        TableMetadata meta = db.getCatalog().getTable("t");
        List<String> seen = new ArrayList<>();
        boolean[] isHidden = db.getVersionStore().findHidden("t", scanned, reader.getTxSnapshot());
        for (int i = 0; i < scanned.size(); i++) {
            if (isHidden == null || !isHidden[i]) {
                Value[] values = RowCodec.decode(scanned.read(i).standalone(), meta.getColumns());
                seen.add(values[0].asString() + ":" + values[1].asString());
            }
        }
        return seen;
    }

    /** Table t with rows 1 to 300, v = 0, over several pages, table one with the row 0 and sequence s. */
    private SeonDatabase openWithRows(long lockTimeoutMs, boolean isIndexed) {
        SeonDatabase db = open(null, lockTimeoutMs);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT, p VARCHAR(200))");
        if (isIndexed) {
            autocommit(db, "CREATE INDEX ix_v ON t (v)");
        }
        for (int id = 1; id <= 300; id++) {
            autocommit(db, "INSERT INTO t (id, v, p) VALUES (" + id + ", 0, '" + "x".repeat(150) + "')");
        }
        assertTrue(db.getCatalog().getTable("t").pageCount() > 5);
        autocommit(db, "CREATE TABLE one (id INT)");
        autocommit(db, "INSERT INTO one (id) VALUES (0)");
        autocommit(db, "CREATE SEQUENCE s");
        return db;
    }

    private Future<QueryResult> startAndAwait(SeonDatabase db, Transaction tx, String sql, Thread.State state) throws InterruptedException {
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<QueryResult> running = pool.submit(() -> {
            thread.set(Thread.currentThread());
            return exec(db, tx, sql);
        });
        awaitState(thread, state);
        return running;
    }

    private SeonDatabase open(Path basePath, long lockTimeoutMs) {
        System.setProperty("seonsql.lockTimeoutMs", Long.toString(lockTimeoutMs));
        SeonDatabase db = new SeonDatabase("dml-defect-" + UUID.randomUUID(), basePath, 64);
        opened.add(db);
        return db;
    }

    private static void awaitState(AtomicReference<Thread> holder, Thread.State state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread thread = holder.get();
            if (thread != null && thread.getState() == state) {
                return;
            }
            Thread.sleep(2);
        }
        fail("thread never became " + state);
    }
}
