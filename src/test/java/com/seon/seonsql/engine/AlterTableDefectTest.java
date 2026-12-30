package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class AlterTableDefectTest {
    private static final String ADD_SHORT = "ALTER TABLE t ADD COLUMN c VARCHAR(20) DEFAULT 'd'";
    private static final String ADD_LONG = "ALTER TABLE t ADD COLUMN c VARCHAR(400) DEFAULT '" + "d".repeat(300) + "'";
    private static final String ALL = "SELECT id, LENGTH(v) FROM t ORDER BY id";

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
    @DisplayName("An INSERT interrupted while it waits for the lock of its new row leaves no row behind")
    void interruptedInsertLeavesNoRow() throws Exception {
        assertRowsAfterInterruptedStatement("INSERT INTO t (id, v) VALUES (3, 'new')");
    }

    @Test
    @DisplayName("An UPDATE interrupted while it waits for the lock of its new row keeps the old row only")
    void interruptedUpdateKeepsOldRow() throws Exception {
        assertRowsAfterInterruptedStatement("UPDATE t SET v = 'new' WHERE id = 1");
    }

    @Test
    @DisplayName("A row that ALTER TABLE moves into a freed slot whose tombstone is still kept stays indexed and unique")
    void alterMovesRowIntoSlotWithTombstone() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        insert(db, null, 1, 10);
        insert(db, null, 2, 1800);
        insert(db, null, 3, 1800);
        insert(db, null, 4, 700);
        insert(db, null, 5, 100);
        RecordId freed = pkRid(db, "t", 4);
        Transaction before = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, before, "SELECT 1");
        autocommit(db, "DELETE FROM t WHERE id = 4");
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT 1");
        db.commit(before);
        db.runMvccGc();
        db.commit(reader);
        assertNull(db.getTableHeap("t").read(freed), "precondition: the slot is free");
        assertNotNull(db.getVersionStore().getHead("t", freed));

        // when
        autocommit(db, "ALTER TABLE t ADD COLUMN c VARCHAR(600) DEFAULT '" + "d".repeat(500) + "'");

        // then
        assertNotNull(db.getTableHeap("t").read(freed), "a moved row must have taken the freed slot");
        for (int id : new int[] {1, 2, 3, 5}) {
            assertEquals(List.of(Integer.toString(id)), rows(db, "SELECT id FROM t WHERE id = " + id));
        }
        assertDuplicate(db, 1);
        db.simulateCrashForTest();
        assertEquals(List.of("1", "2", "3", "5"), rows(open(dir.resolve("db")), "SELECT id FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("ADD COLUMN DEFAULT fills rows the same transaction inserted or updated before")
    void addColumnFillsOwnRows() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createTwoRows(db);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 'own')");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id = 1");

        // when
        exec(db, tx, ADD_SHORT);
        db.commit(tx);

        // then
        List<String> expected = List.of("1:changed:d", "2:b:d", "3:own:d");
        assertEquals(expected, rows(db, "SELECT id, v, c FROM t ORDER BY id"));
        assertEquals(List.of("changed:d"), rows(db, "SELECT v, c FROM t WHERE id = 1"));
        db.simulateCrashForTest();
        assertEquals(expected, rows(open(dir.resolve("db")), "SELECT id, v, c FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("ADD COLUMN DEFAULT fills committed rows that garbage collection could not reach yet, for old readers too")
    void addColumnFillsRowsWithKeptVersions() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createTwoRows(db);
        Transaction reader = repeatableRead(db);
        exec(db, reader, "SELECT id FROM t");
        autocommit(db, "INSERT INTO t (id, v) VALUES (3, 'late')");
        autocommit(db, "DELETE FROM t WHERE id = 2");

        // when
        autocommit(db, ADD_SHORT);

        // then
        assertEquals(List.of("1:a:d", "3:late:d"), rows(db, "SELECT id, v, c FROM t ORDER BY id"));
        assertEquals(List.of("1:a:d", "2:b:d"), rowsIn(db, reader, "SELECT id, v, c FROM t ORDER BY id"));
        assertEquals(List.of("2:b:d"), rowsIn(db, reader, "SELECT id, v, c FROM t WHERE id = 2"));
        assertEquals(List.of(), rowsIn(db, reader, "SELECT id FROM t WHERE id = 3"));
        db.commit(reader);
        db.runMvccGc();
        assertEquals(List.of("1:a:d", "3:late:d"), rows(db, "SELECT id, v, c FROM t ORDER BY id"));
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE id = 2"));
    }

    @Test
    @DisplayName("DROP COLUMN keeps the values of own rows and of rows garbage collection could not reach yet")
    void dropColumnRewritesRowsWithVersions() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR(20), b INT)");
        autocommit(db, "INSERT INTO t (id, a, b) VALUES (1, 'a1', 11), (2, 'a2', 12)");
        Transaction reader = repeatableRead(db);
        exec(db, reader, "SELECT id FROM t");
        autocommit(db, "INSERT INTO t (id, a, b) VALUES (3, 'a3', 13)");
        autocommit(db, "DELETE FROM t WHERE id = 2");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, a, b) VALUES (4, 'a4', 14)");

        // when
        exec(db, tx, "ALTER TABLE t DROP COLUMN a");
        List<String> own = rowsIn(db, tx, "SELECT id, b FROM t ORDER BY id");
        db.commit(tx);

        // then
        assertEquals(List.of("1:11", "3:13", "4:14"), own);
        assertEquals(List.of("1:11", "3:13", "4:14"), rows(db, "SELECT id, b FROM t ORDER BY id"));
        assertEquals(List.of("1:11", "2:12"), rowsIn(db, reader, "SELECT id, b FROM t ORDER BY id"));
        db.simulateCrashForTest();
        assertEquals(List.of("1:11", "3:13", "4:14"), rows(open(dir.resolve("db")), "SELECT id, b FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("ALTER TABLE rewrites rows that were committed while it waited for their writer")
    void alterRewritesRowsCommittedWhileWaiting() throws Exception {
        // given
        SeonDatabase db = open(null);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR(20), b INT)");
        autocommit(db, "INSERT INTO t (id, a, b) VALUES (1, 'a1', 11)");

        // when
        for (String ddl : List.of("ALTER TABLE t ADD COLUMN c INT DEFAULT 7", "ALTER TABLE t DROP COLUMN a")) {
            Transaction writer = db.beginTransaction();
            String columns = ddl.contains("ADD") ? "(id, a, b) VALUES (2, 'a2', 12)" : "(id, a, b, c) VALUES (3, 'a3', 13, 7)";
            exec(db, writer, "INSERT INTO t " + columns);
            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> alter = pool.submit(() -> {
                thread.set(Thread.currentThread());
                autocommit(db, ddl);
            });
            awaitWaiting(thread);
            db.commit(writer);
            alter.get(10, TimeUnit.SECONDS);
        }

        // then
        assertEquals(List.of("1:11:7", "2:12:7", "3:13:7"), rows(db, "SELECT id, b, c FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A rolled back ALTER TABLE restores rows, versions and indexes for old readers and for everyone else")
    void rolledBackAlterRestoresVersions() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createTwoRows(db);
        Transaction reader = repeatableRead(db);
        exec(db, reader, "SELECT id FROM t");
        autocommit(db, "INSERT INTO t (id, v) VALUES (3, 'late')");
        autocommit(db, "DELETE FROM t WHERE id = 2");

        // when
        for (String ddl : List.of(ADD_LONG, "ALTER TABLE t DROP COLUMN v", "DROP TABLE t")) {
            Transaction tx = db.beginTransaction();
            exec(db, tx, ddl);
            db.rollback(tx);

            // then
            assertFalse(db.isPoisoned(), ddl);
            assertEquals(List.of("1:a", "3:late"), rows(db, "SELECT id, v FROM t ORDER BY id"), ddl);
            assertEquals(List.of("1:a", "2:b"), rowsIn(db, reader, "SELECT id, v FROM t ORDER BY id"), ddl);
            assertEquals(List.of("2:b"), rowsIn(db, reader, "SELECT id, v FROM t WHERE id = 2"), ddl);
            assertDuplicate(db, 1);
        }
        db.commit(reader);
        db.checkpoint();
        db.simulateCrashForTest();
        assertEquals(List.of("1:a", "3:late"), rows(open(dir.resolve("db")), "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A failed ALTER TABLE keeps the earlier changes of its transaction and nothing of its own")
    void failedAlterKeepsEarlierChanges() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createTwoRows(db);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 'own')");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id = 1");
        exec(db, tx, "DELETE FROM t WHERE id = 2");

        // when
        SeonSqlException failure = assertThrows(SeonSqlException.class,
                () -> exec(db, tx, "ALTER TABLE t ADD COLUMN c VARCHAR(400) UNIQUE DEFAULT '" + "d".repeat(300) + "'"));
        exec(db, tx, "INSERT INTO t (id, v) VALUES (4, 'after')");
        db.commit(tx);

        // then
        List<String> expected = List.of("1:changed", "3:own", "4:after");
        assertEquals(SqlState.UNIQUE_VIOLATION, failure.getSqlState());
        assertEquals(expected, rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertDuplicate(db, 1);
        db.simulateCrashForTest();
        assertEquals(expected, rows(open(dir.resolve("db")), "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("Rows deleted or updated after ALTER TABLE in one transaction stay gone after a crash")
    void deadRowsStayGoneAfterCrash() {
        assertCommitSurvivesCrash("delete", List.of("DELETE FROM t WHERE id = 1"));
        assertCommitSurvivesCrash("update", List.of("UPDATE t SET v = 'new' WHERE id = 1"));
        assertCommitSurvivesCrash("own", List.of("INSERT INTO t (id, v) VALUES (9, 'x')", "DELETE FROM t WHERE id = 9"));
        assertCommitSurvivesCrash("overflow", List.of("INSERT INTO t (id, v) VALUES (9, '" + "y".repeat(9000) + "')",
                "UPDATE t SET v = '" + "z".repeat(6000) + "' WHERE id = 9", "DELETE FROM t WHERE id = 2"));
    }

    @Test
    @DisplayName("A page refilled after a delete in an ALTER TABLE transaction can be recovered")
    void refilledPageCanBeRecovered() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        insert(db, null, 1, 10);
        insert(db, null, 2, 1500);
        insert(db, null, 3, 1500);
        Transaction tx = db.beginTransaction();
        exec(db, tx, ADD_SHORT);
        exec(db, tx, "DELETE FROM t WHERE id <= 2");
        db.commit(tx);

        // when
        insert(db, null, 4, 2000);
        db.simulateCrashForTest();

        // then
        assertEquals(List.of("3:1500", "4:2000"), rows(open(dir.resolve("db")), ALL));
    }

    @Test
    @DisplayName("Rows deleted by an earlier transaction but kept for a reader do not come back through ALTER TABLE and a crash")
    void rowsKeptForReaderStayGoneAfterCrash() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createTwoRows(db);
        Transaction reader = repeatableRead(db);
        exec(db, reader, "SELECT id FROM t");
        autocommit(db, "DELETE FROM t WHERE id = 1");

        // when
        autocommit(db, ADD_SHORT);
        List<String> seenByReader = rowsIn(db, reader, "SELECT id FROM t ORDER BY id");
        db.simulateCrashForTest();

        // then
        assertEquals(List.of("1", "2"), seenByReader);
        assertEquals(List.of("2"), rows(open(dir.resolve("db")), "SELECT id FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("Committed rows survive the rollback of ALTER TABLE followed by inserts into slots it freed")
    void committedRowsSurviveRollbackOfAlterAndInsert() {
        assertUndone("insert", 2, List.of(ADD_LONG, insertSql(10, 1450), insertSql(11, 1000)), 11);
    }

    @Test
    @DisplayName("Row changes before, between and after ALTER TABLE are undone in reverse order")
    void mixedChangesAreUndone() {
        String addAgain = "ALTER TABLE t ADD COLUMN c2 VARCHAR(400) DEFAULT '" + "e".repeat(350) + "'";
        assertUndone("before-insert", 3, List.of(insertSql(10, 200), ADD_LONG, insertSql(11, 1000)), 11);
        assertUndone("before-delete", 3, List.of("DELETE FROM t WHERE id = 1", ADD_LONG, insertSql(11, 1000), insertSql(1, 50)), 11);
        assertUndone("before-update", 3, List.of("UPDATE t SET v = 'u' WHERE id = 1", ADD_LONG,
                "UPDATE t SET v = 'w' WHERE id = 1", insertSql(11, 1000)), 11);
        assertUndone("after-delete", 3, List.of(ADD_LONG, "DELETE FROM t WHERE id = 1", "UPDATE t SET v = 'u' WHERE id = 2",
                insertSql(11, 1000)), 11);
        assertUndone("twice", 4, List.of(insertSql(10, 100), ADD_LONG, insertSql(11, 1200), "DELETE FROM t WHERE id = 2", addAgain,
                insertSql(12, 900), "UPDATE t SET v = 'u' WHERE id = 3"), 12);
        assertUndone("dropped", 3, List.of(insertSql(10, 100), ADD_LONG, "ALTER TABLE t DROP COLUMN v",
                "INSERT INTO t (id, c) VALUES (11, 'x')", "DELETE FROM t WHERE id = 2"), 11);
        assertUndone("other-table", 3, List.of("INSERT INTO u (id, v) VALUES (5, 'five')", ADD_LONG,
                "UPDATE u SET v = 'changed' WHERE id = 1", insertSql(11, 1000), "ALTER TABLE u ADD COLUMN c INT DEFAULT 1",
                "INSERT INTO u (id, v) VALUES (6, 'six')", "DELETE FROM u WHERE id = 5"), 11);
        assertUndone("recreated", 3, List.of(insertSql(10, 100), "DROP TABLE t", "CREATE TABLE t (id VARCHAR(20) PRIMARY KEY)",
                "INSERT INTO t (id) VALUES ('1'), ('2')"), -1);
    }

    @Test
    @DisplayName("A failed statement after ALTER TABLE undoes only itself")
    void failedStatementAfterAlterUndoesOnlyItself() {
        // given
        SeonDatabase db = open(dir.resolve("db"));
        createPaddedRows(db, 3);
        Transaction tx = db.beginTransaction();
        exec(db, tx, insertSql(10, 100));
        exec(db, tx, ADD_LONG);
        exec(db, tx, "DELETE FROM t WHERE id = 1");

        // when
        assertThrows(SeonSqlException.class, () -> exec(db, tx,
                "INSERT INTO t (id, v) VALUES (11, '" + "x".repeat(1000) + "'), (12, 'x'), (2, 'dup')"));
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "UPDATE t SET id = 3 WHERE id >= 2"));
        exec(db, tx, insertSql(13, 700));
        db.commit(tx);

        // then
        List<String> expected = List.of("2:1900:300", "3:1900:300", "10:100:300", "13:700:300");
        String sql = "SELECT id, LENGTH(v), LENGTH(c) FROM t ORDER BY id";
        assertEquals(expected, rows(db, sql));
        db.simulateCrashForTest();
        assertEquals(expected, rows(open(dir.resolve("db")), sql));
    }

    private void assertRowsAfterInterruptedStatement(String sql) throws Exception {
        for (String end : List.of("commit", "rollback")) {
            // given
            Path base = dir.resolve(end);
            SeonDatabase db = open(base);
            createTwoRows(db);
            RecordId last = pkRid(db, "t", 2);
            RecordId next = new RecordId(last.pageId(), last.slotId() + 1);
            Transaction holder = db.beginTransaction();
            db.ensureDmlWriter(holder);
            long held = db.getLockManager().acquireRowLock(holder.getTxId(), "t", next, RowLockMode.EXCLUSIVE);
            Transaction tx = db.beginTransaction();
            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<SqlState> outcome = pool.submit(() -> {
                thread.set(Thread.currentThread());
                try {
                    exec(db, tx, sql);
                    return null;
                } catch (SeonSqlException e) {
                    return e.getSqlState();
                }
            });
            awaitWaiting(thread);

            // when
            thread.get().interrupt();
            SqlState failure = outcome.get(5, TimeUnit.SECONDS);
            db.getLockManager().releaseRowLock(holder.getTxId(), held);
            db.rollback(holder);
            if ("commit".equals(end)) {
                db.commit(tx);
            } else {
                db.rollback(tx);
            }

            // then
            assertEquals(SqlState.LOCK_TIMEOUT, failure);
            assertEquals(List.of("1:a", "2:b"), rows(db, "SELECT id, v FROM t ORDER BY id"), end);
            assertNull(db.getTableHeap("t").read(next), end + ": the slot must be free again");
            db.checkpoint();
            db.simulateCrashForTest();
            assertEquals(List.of("1:a", "2:b"), rows(open(base), "SELECT id, v FROM t ORDER BY id"), end + ", reopened");
        }
    }

    /** Runs ALTER TABLE and the statements in one committed transaction and compares the rows before and after a crash. */
    private void assertCommitSurvivesCrash(String name, List<String> statements) {
        Path base = dir.resolve(name);
        SeonDatabase db = open(base);
        createTwoRows(db);
        Transaction tx = db.beginTransaction();
        exec(db, tx, ADD_SHORT);
        statements.forEach(sql -> exec(db, tx, sql));
        db.commit(tx);
        List<String> live = rows(db, ALL);
        db.simulateCrashForTest();
        assertEquals(live, rows(open(base), ALL), name);
    }

    /** Undoes the statements by a rollback, by a crash, and by a rollback with a later commit and a crash. */
    private void assertUndone(String name, int rowCount, List<String> statements, int probeId) {
        for (String end : List.of("rollback", "crash", "rollback-crash")) {
            Path base = dir.resolve(name + "-" + end);
            String label = name + ", " + end;
            SeonDatabase db = open(base);
            createPaddedRows(db, rowCount);
            autocommit(db, "CREATE TABLE u (id INT PRIMARY KEY, v VARCHAR(20))");
            autocommit(db, "INSERT INTO u (id, v) VALUES (1, 'one'), (2, 'two')");
            db.checkpoint();
            List<String> expected = new ArrayList<>(rows(db, ALL));
            Transaction tx = db.beginTransaction();
            statements.forEach(sql -> exec(db, tx, sql));
            if (probeId >= 0) {
                assertEquals(1, rowsIn(db, tx, "SELECT id FROM t WHERE id = " + probeId).size(), label);
            }
            if ("crash".equals(end)) {
                db.getBufferPool().flushAll();
            } else {
                db.rollback(tx);
                assertFalse(db.isPoisoned(), label);
                if ("rollback-crash".equals(end)) {
                    insert(db, null, 50, 60);
                    expected.add("50:60");
                }
                assertRestored(db, expected, label);
                if ("rollback".equals(end)) {
                    db.checkpoint();
                }
            }
            db.simulateCrashForTest();
            assertRestored(open(base), expected, label + ", reopened");
        }
    }

    private static void assertRestored(SeonDatabase db, List<String> expected, String label) {
        assertEquals(expected, rows(db, ALL), label);
        for (String row : expected) {
            String id = row.substring(0, row.indexOf(':'));
            assertEquals(List.of(row), rows(db, "SELECT id, LENGTH(v) FROM t WHERE id = " + id), label);
        }
        assertEquals(List.of("1:one", "2:two"), rows(db, "SELECT id, v FROM u ORDER BY id"), label);
        assertEquals(List.of("one"), rows(db, "SELECT v FROM u WHERE id = 1"), label);
    }

    private static void assertDuplicate(SeonDatabase db, int id) {
        SeonSqlException duplicate = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "INSERT INTO t (id, v) VALUES (" + id + ", 'dup')"));
        assertEquals(SqlState.UNIQUE_VIOLATION, duplicate.getSqlState());
    }

    private static void createTwoRows(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20000))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        autocommit(db, "INSERT INTO t (id, v) VALUES (2, 'b')");
    }

    private static void createPaddedRows(SeonDatabase db, int count) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        for (int id = 1; id <= count; id++) {
            insert(db, null, id, 1900);
        }
    }

    private static void insert(SeonDatabase db, Transaction tx, int id, int length) {
        if (tx == null) {
            autocommit(db, insertSql(id, length));
        } else {
            exec(db, tx, insertSql(id, length));
        }
    }

    private static String insertSql(int id, int length) {
        return "INSERT INTO t (id, v) VALUES (" + id + ", '" + "x".repeat(length) + "')";
    }

    private static List<String> rowsIn(SeonDatabase db, Transaction tx, String sql) {
        return exec(db, tx, sql).getRows().stream()
                .map(row -> String.join(":", Arrays.stream(row).map(v -> v.isNull() ? "null" : v.asString()).toList()))
                .toList();
    }

    private static Transaction repeatableRead(SeonDatabase db) {
        return db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
    }

    private SeonDatabase open(Path basePath) {
        System.setProperty("seonsql.lockTimeoutMs", "5000");
        SeonDatabase db = new SeonDatabase("alter-defect-" + UUID.randomUUID(), basePath, 64);
        opened.add(db);
        return db;
    }

    private static void awaitWaiting(AtomicReference<Thread> holder) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Thread thread = holder.get();
            if (thread != null && thread.getState() == Thread.State.TIMED_WAITING) {
                return;
            }
            Thread.sleep(2);
        }
        fail("thread never waited");
    }
}
