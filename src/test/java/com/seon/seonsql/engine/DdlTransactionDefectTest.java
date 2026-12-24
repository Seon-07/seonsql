package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.OverflowPage;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.wal.WalManager;
import com.seon.seonsql.wal.WalRecordType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class DdlTransactionDefectTest {
    private static final int COMMITS_PER_CHECKPOINT = 64;
    private static final String ADD_LONG = "ALTER TABLE t ADD COLUMN d VARCHAR(400) DEFAULT '" + "d".repeat(300) + "'";

    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        pool.shutdownNow();
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    private enum LateChange {
        CREATE_INDEX("INSERT INTO t (id, v) VALUES (2, 'late')", "CREATE INDEX ix ON t (v)", null),
        CREATE_UNIQUE_INDEX("INSERT INTO t (id, v) VALUES (2, 'a')", "CREATE UNIQUE INDEX ix ON t (v)", SqlState.UNIQUE_VIOLATION),
        ADD_UNIQUE("INSERT INTO t (id, v) VALUES (2, 'a')", "ALTER TABLE t ADD CONSTRAINT uq UNIQUE (v)", SqlState.UNIQUE_VIOLATION),
        ADD_PRIMARY_KEY_DUPLICATE("INSERT INTO t (id, v) VALUES (1, 'b')", "ALTER TABLE t ADD PRIMARY KEY (id)",
                SqlState.UNIQUE_VIOLATION),
        ADD_PRIMARY_KEY_NULL("INSERT INTO t (id, v) VALUES (NULL, 'b')", "ALTER TABLE t ADD PRIMARY KEY (id)",
                SqlState.NOT_NULL_VIOLATION),
        ADD_NOT_NULL_COLUMN("INSERT INTO e (id) VALUES (1)", "ALTER TABLE e ADD COLUMN n INT NOT NULL", SqlState.NOT_NULL_VIOLATION),
        ADD_CHECK("INSERT INTO t (id, v) VALUES (-2, 'b')", "ALTER TABLE t ADD CONSTRAINT pos CHECK (id > 0)", SqlState.CHECK_VIOLATION),
        ADD_COLUMN_WITH_CHECK("INSERT INTO t (id, v) VALUES (-2, 'b')", "ALTER TABLE t ADD COLUMN n INT DEFAULT 1 CHECK (id > 0)",
                SqlState.CHECK_VIOLATION),
        SHORTEN_COLUMN("INSERT INTO t (id, v) VALUES (2, 'too long')", "ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(4)",
                SqlState.VALUE_TOO_LONG),
        ADD_FOREIGN_KEY("INSERT INTO t (id, v) VALUES (2, 'b')", "ALTER TABLE t ADD FOREIGN KEY (id) REFERENCES p (id)",
                SqlState.FOREIGN_KEY_VIOLATION),
        ADD_FOREIGN_KEY_TO_LATE_PARENT("INSERT INTO p (id) VALUES (3)", "ALTER TABLE c ADD FOREIGN KEY (id) REFERENCES p (id)", null),
        OFFENDING_ROW_REMOVED("DELETE FROM c WHERE id = 3", "ALTER TABLE c ADD CONSTRAINT low CHECK (id < 3)", null);

        private final String change;
        private final String ddl;
        private final SqlState refusal;

        LateChange(String change, String ddl, SqlState refusal) {
            this.change = change;
            this.ddl = ddl;
            this.refusal = refusal;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"crash", "rollback"})
    @DisplayName("A page an INSERT opened and ALTER TABLE then filled holds none of the moved rows after the transaction is undone")
    void movedRowsAreUndoneInNewPage(String end) {
        // given
        SeonDatabase db = open("moved");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(400))");
        for (int id = 0; id < 40; id++) {
            autocommit(db, insert(id, 300));
        }
        db.checkpoint();
        List<String> expected = rows(db, "SELECT id, LENGTH(v) FROM t ORDER BY id");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "CREATE TABLE other (id INT PRIMARY KEY)");
        for (int id = 50; id < 61; id++) {
            exec(db, tx, insert(id, 390));
        }
        exec(db, tx, ADD_LONG);
        db.getBufferPool().flushAll();

        // when
        if ("rollback".equals(end)) {
            db.rollback(tx);
            autocommit(db, insert(100, 5));
            expected = new ArrayList<>(expected);
            expected.add("100:5");
        }
        db.simulateCrashForTest();
        SeonDatabase reopened = open("moved");

        // then
        assertEquals(expected, rows(reopened, "SELECT id, LENGTH(v) FROM t ORDER BY id"));
        assertEquals(List.of("0"), rows(reopened, "SELECT id FROM t WHERE id = 0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nothing", "commit", "rollback"})
    @DisplayName("A new page written after its transaction rolled back brings none of the moved rows back after a crash")
    void movedRowsStayUndoneWhenPageIsWrittenAfterRollback(String nextExclusiveWriter) {
        // given
        SeonDatabase db = open("late");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(400))");
        for (int id = 0; id < 40; id++) {
            autocommit(db, insert(id, 300));
        }
        db.checkpoint();
        List<String> expected = rows(db, "SELECT id, LENGTH(v) FROM t ORDER BY id");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "CREATE TABLE other (id INT PRIMARY KEY)");
        for (int id = 50; id < 61; id++) {
            exec(db, tx, insert(id, 390));
        }
        writeEachPage(db);
        exec(db, tx, ADD_LONG);
        db.rollback(tx);

        // when
        if (!"nothing".equals(nextExclusiveWriter)) {
            Transaction next = db.beginTransaction();
            exec(db, next, "DROP TABLE IF EXISTS missing");
            db.ensureWriter(next);
            if ("commit".equals(nextExclusiveWriter)) {
                db.commit(next);
            } else {
                db.rollback(next);
            }
        }
        writeEachPage(db);
        db.simulateCrashForTest();
        SeonDatabase reopened = open("late");

        // then
        assertEquals(expected, rows(reopened, "SELECT id, LENGTH(v) FROM t ORDER BY id"));
        assertEquals(List.of("0"), rows(reopened, "SELECT id FROM t WHERE id = 0"));
    }

    @ParameterizedTest
    @ValueSource(ints = {8000, 20000})
    @DisplayName("A committed long row that no checkpoint wrote yet survives a failed ALTER TABLE, its commit and a crash")
    void longRowSurvivesFailedAlterAndCrash(int length) {
        // given
        SeonDatabase db = open("long");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20000))");
        db.checkpoint();
        autocommit(db, insert(1, length));
        autocommit(db, insert(2, 1));
        Transaction tx = db.beginTransaction();
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "ALTER TABLE t ADD COLUMN c VARCHAR(10) UNIQUE DEFAULT 'q'"));
        exec(db, tx, insert(3, 1));

        // when
        db.commit(tx);
        db.simulateCrashForTest();
        List<String> found = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> rows(open("long"), "SELECT id, LENGTH(v), v = '" + "x".repeat(length) + "' FROM t ORDER BY id"));

        // then
        assertEquals(List.of("1:" + length + ":true", "2:1:false", "3:1:false"), found);
    }

    @Test
    @DisplayName("A commit does not log the overflow pages again that a checkpoint has already written")
    void checkpointedChainIsNotLoggedAgain() {
        // given
        SeonDatabase db = open("chain");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20000))");
        autocommit(db, insert(1, 8000));
        autocommit(db, insert(2, 1));
        db.checkpoint();
        int checkpointedPages = db.getBufferPool().getDiskManager().getTotalPageCount();
        autocommit(db, insert(3, 6000));
        int committedPages = db.getBufferPool().getDiskManager().getTotalPageCount();
        Transaction tx = db.beginTransaction();
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "ALTER TABLE t ADD COLUMN c VARCHAR(10) UNIQUE DEFAULT 'q'"));

        // when
        db.commit(tx);
        db.simulateCrashForTest();
        List<Integer> loggedChainPages = new ArrayList<>();
        try (WalManager wal = new WalManager(Path.of(dir.resolve("chain") + ".wal"))) {
            wal.readRecordsSinceLastCheckpoint().stream()
                    .filter(r -> r.type() == WalRecordType.PAGE_AFTER && r.payload()[0] == OverflowPage.TYPE_OVERFLOW)
                    .forEach(r -> loggedChainPages.add(r.pageId()));
        }

        // then
        assertEquals(List.of(), loggedChainPages.stream().filter(id -> id < checkpointedPages).toList());
        assertEquals(2, loggedChainPages.stream().filter(id -> id < committedPages).count(), "both pages of row 3");
        assertEquals(loggedChainPages.stream().distinct().count(), loggedChainPages.size());
        assertEquals(List.of("1:8000", "2:1", "3:6000"), rows(open("chain"), "SELECT id, LENGTH(v) FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Rows deleted in a DDL transaction whose commit triggers a checkpoint stay deleted after a crash")
    void deletesSurviveCheckpointOfDdlCommit(boolean hasOldReader) {
        // given
        SeonDatabase db = open("due");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(400))");
        AtomicInteger checkpoints = commitUntilCheckpointIsDue(db);
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        if (hasOldReader) {
            exec(db, reader, "SELECT id FROM t");
        }
        Transaction tx = db.beginTransaction();
        exec(db, tx, "CREATE TABLE other (id INT PRIMARY KEY)");
        exec(db, tx, "DELETE FROM t WHERE id > 2");
        exec(db, tx, "UPDATE t SET v = 'new' WHERE id = 2");

        // when
        db.commit(tx);
        int checkpointsByCommit = checkpoints.get();
        if (hasOldReader) {
            // writes the pages like the automatic one, but the WAL stays for the reader
            db.checkpoint();
        }
        db.simulateCrashForTest();
        SeonDatabase reopened = open("due");

        // then
        assertEquals(hasOldReader ? 0 : 1, checkpointsByCommit);
        assertEquals(List.of("1:x", "2:new"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("new"), rows(reopened, "SELECT v FROM t WHERE id = 2"));
    }

    @Test
    @DisplayName("A checkpoint that another writer or an old reader held up runs with the next commit")
    void heldUpCheckpointRunsWithNextCommit() {
        // given
        SeonDatabase db = open("retry");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(400))");
        AtomicInteger checkpoints = commitUntilCheckpointIsDue(db);
        Path wal = Path.of(dir.resolve("retry") + ".wal");
        Transaction writer = db.beginTransaction();
        exec(db, writer, insert(1000, 1));

        // when
        autocommit(db, "DELETE FROM t WHERE id = 1");
        int besideWriter = checkpoints.get();
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        exec(db, writer, "DELETE FROM t WHERE id = 2");
        db.commit(writer);
        int besideReader = checkpoints.get();
        long walBesideReader = wal.toFile().length();
        db.commit(reader);
        autocommit(db, "CREATE TABLE other (id INT PRIMARY KEY)");
        int afterDdl = checkpoints.get();

        // then
        assertEquals(0, besideWriter);
        assertEquals(0, besideReader);
        assertTrue(walBesideReader > 0, "a deleted row is still kept for the reader, so the WAL must be kept too");
        assertEquals(1, afterDdl);
        assertEquals(0, wal.toFile().length());
        db.simulateCrashForTest();
        assertEquals(List.of("3"), rows(open("retry"), "SELECT id FROM t WHERE id <= 3 ORDER BY id"));
    }

    @ParameterizedTest
    @EnumSource(LateChange.class)
    @DisplayName("DDL checks and indexes the rows committed while it waited for their writer")
    void ddlSeesRowsCommittedWhileWaiting(LateChange late) throws Exception {
        // given
        SeonDatabase db = open(null);
        createTables(db);
        Transaction writer = db.beginTransaction();
        exec(db, writer, late.change);
        AtomicReference<Thread> thread = new AtomicReference<>();

        // when
        Future<SqlState> refusal = pool.submit(() -> {
            thread.set(Thread.currentThread());
            return refusalOf(db, db.beginTransaction(), late.ddl);
        });
        awaitWaiting(thread);
        db.commit(writer);

        // then
        assertEquals(late.refusal, refusal.get(10, TimeUnit.SECONDS));
        if (late == LateChange.CREATE_INDEX) {
            assertEquals(List.of("2"), rows(db, "SELECT id FROM t WHERE v = 'late'"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE TABLE u (id INT)", "ALTER TABLE t ADD COLUMN w INT", "INSERT then CREATE TABLE", "checkpoint"})
    @DisplayName("DDL and a checkpoint get their turn although some writer transaction is open at any moment")
    void exclusiveWorkGetsThroughOverlappingWriters(String work) throws Exception {
        // given
        SeonDatabase db = open("overlap");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20))");
        Transaction current = db.beginTransaction();
        exec(db, current, "INSERT INTO t (id, v) VALUES (0, 'first')");
        int writers = 1;

        // when
        Future<?> exclusive = pool.submit(() -> {
            if ("checkpoint".equals(work)) {
                db.checkpoint();
                return;
            }
            Transaction tx = db.beginTransaction();
            if (work.startsWith("INSERT")) {
                exec(db, tx, "INSERT INTO t (id, v) VALUES (-1, 'ddl')");
            }
            exec(db, tx, work.startsWith("INSERT") ? "CREATE TABLE u (id INT)" : work);
            db.commit(tx);
        });
        while (!exclusive.isDone()) {
            Transaction next = db.beginTransaction();
            String insert = "INSERT INTO t (id, v) VALUES (" + writers++ + ", 'next')";
            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<QueryResult> started = pool.submit(() -> {
                thread.set(Thread.currentThread());
                return exec(db, next, insert);
            });
            awaitWaiting(thread);
            db.commit(current);
            started.get(20, TimeUnit.SECONDS);
            current = next;
        }
        db.commit(current);

        // then
        exclusive.get();
        assertEquals(List.of(Integer.toString(writers)), rows(db, "SELECT COUNT(*) FROM t WHERE id >= 0"));
        assertEquals(!"checkpoint".equals(work) && !work.startsWith("ALTER"), db.getCatalog().hasTable("u"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("A writer transaction whose thread runs further transactions meanwhile is not blocked by a waiting DDL")
    void waitingDdlLetsNestedTransactionsPass(boolean isDdlInWriter) throws Exception {
        // given
        SeonDatabase db = open(null);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        Transaction outer = db.beginTransaction();
        exec(db, outer, "INSERT INTO t (id) VALUES (0)");
        AtomicReference<Thread> thread = new AtomicReference<>();
        Future<SqlState> ddl = pool.submit(() -> {
            Transaction tx = db.beginTransaction();
            if (isDdlInWriter) {
                exec(db, tx, "INSERT INTO t (id) VALUES (-1)");
            }
            thread.set(Thread.currentThread());
            return refusalOf(db, tx, "CREATE TABLE u (id INT)");
        });
        awaitWaiting(thread);

        // when
        for (int id = 1; id <= 6; id++) {
            autocommit(db, "INSERT INTO t (id) VALUES (" + id + ")");
        }
        boolean isDdlDone = ddl.isDone();
        db.commit(outer);

        // then
        assertFalse(isDdlDone);
        assertNull(ddl.get(10, TimeUnit.SECONDS));
        assertEquals(List.of("7"), rows(db, "SELECT COUNT(*) FROM t WHERE id >= 0"));
    }

    @ParameterizedTest
    @EnumSource(LateChange.class)
    @DisplayName("DDL in a REPEATABLE READ transaction checks and indexes rows its own queries do not see")
    void repeatableReadDdlSeesLatestRows(LateChange late) {
        // given
        SeonDatabase db = open(null);
        createTables(db);
        Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        String count = "SELECT COUNT(*), MAX(id), (SELECT COUNT(*) FROM c), (SELECT COUNT(*) FROM p) FROM t";
        String seen = first(exec(db, tx, count));
        autocommit(db, late.change);

        // when
        SqlState refusal = null;
        String seenAfter = seen;
        try {
            exec(db, tx, late.ddl);
            seenAfter = first(exec(db, tx, count));
            db.commit(tx);
        } catch (SeonSqlException e) {
            refusal = e.getSqlState();
            db.rollback(tx);
        }

        // then
        assertEquals(late.refusal, refusal);
        assertEquals(seen, seenAfter);
        if (late == LateChange.CREATE_INDEX) {
            assertEquals(List.of("2"), rows(db, "SELECT id FROM t WHERE v = 'late'"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"CREATE INDEX ix ON t (v)", "CREATE UNIQUE INDEX ix ON t (v)", "ALTER TABLE t ADD CONSTRAINT ix UNIQUE (v)"})
    @DisplayName("An older reader finds deleted and updated rows through an index created after they were gone")
    void olderReaderFindsGoneRowsThroughNewIndex(String ddl) {
        // given
        SeonDatabase db = open(null);
        createTables(db);
        autocommit(db, "INSERT INTO t (id, v) VALUES (2, 'b'), (3, 'c')");
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        autocommit(db, "DELETE FROM t WHERE id = 1");
        autocommit(db, "UPDATE t SET v = 'changed' WHERE id = 2");
        autocommit(db, "INSERT INTO t (id, v) VALUES (4, 'a')");

        // when
        autocommit(db, ddl);

        // then
        assertEquals("1", first(exec(db, reader, "SELECT id FROM t WHERE v = 'a'")));
        assertEquals("2", first(exec(db, reader, "SELECT id FROM t WHERE v = 'b'")));
        assertEquals(List.of("4"), rows(db, "SELECT id FROM t WHERE v = 'a'"));
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE v = 'b'"));
        db.commit(reader);
        db.runMvccGc();
        assertEquals(List.of("4"), rows(db, "SELECT id FROM t WHERE v = 'a'"));
        assertEquals(List.of("2"), rows(db, "SELECT id FROM t WHERE v = 'changed'"));
        autocommit(db, "INSERT INTO t (id, v) VALUES (5, 'b')");
        assertEquals(List.of("5"), rows(db, "SELECT id FROM t WHERE v = 'b'"));
    }

    /** Writes the dirty pages one by one as an eviction does; only the log records a page needs are forced first. */
    private static void writeEachPage(SeonDatabase db) {
        for (int pageId = 0; pageId < db.getBufferPool().getDiskManager().getTotalPageCount(); pageId++) {
            db.getBufferPool().flushPage(pageId);
        }
    }

    /** Leaves rows 1 to 63 in table t and makes the next commit the one that triggers a checkpoint. */
    private static AtomicInteger commitUntilCheckpointIsDue(SeonDatabase db) {
        db.checkpoint();
        for (int id = 1; id < COMMITS_PER_CHECKPOINT; id++) {
            autocommit(db, insert(id, 1));
        }
        AtomicInteger checkpoints = new AtomicInteger();
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterCatalogSave".equals(point)) {
                checkpoints.incrementAndGet();
            }
        });
        return checkpoints;
    }

    private static void createTables(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT, v VARCHAR(20))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        autocommit(db, "CREATE TABLE e (id INT)");
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO p (id) VALUES (1)");
        autocommit(db, "CREATE TABLE c (id INT)");
        autocommit(db, "INSERT INTO c (id) VALUES (3)");
    }

    /** Runs and ends the transaction; null means the statement was accepted. */
    private static SqlState refusalOf(SeonDatabase db, Transaction tx, String sql) {
        try {
            exec(db, tx, sql);
            db.commit(tx);
            return null;
        } catch (SeonSqlException e) {
            db.rollback(tx);
            return e.getSqlState();
        }
    }

    private static String first(QueryResult result) {
        return result.getRows().isEmpty() ? "no row" : String.join(":", Arrays.stream(result.getRows().get(0))
                .map(v -> v.isNull() ? "null" : v.asString()).toList());
    }

    private static String insert(int id, int length) {
        return "INSERT INTO t (id, v) VALUES (" + id + ", '" + "x".repeat(length) + "')";
    }

    private SeonDatabase open(String name) {
        SeonDatabase db = new SeonDatabase("ddl-defect-" + UUID.randomUUID(), name == null ? null : dir.resolve(name), 64);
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
