package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.storage.PageTemplate;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.SlottedPage;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;
import com.seon.seonsql.wal.WalManager;
import com.seon.seonsql.wal.WalRecordType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.payload;
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static com.seon.seonsql.support.RandomRows.textRow;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrashRecoveryTest {
    private static final int SEED_ROWS = 50;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    /** The page for which the log holds two rows that do not fit together. */
    private enum CrowdedPage {
        IN_NO_TABLE,
        IMAGE_IN_NO_TABLE,
        ADDED_TO_MISSING_TABLE,
        GONE_FROM_LATER_CATALOG,
        OF_DROPPED_TABLE,
        ADDED_TO_TABLE,
        ONLY_IN_LOGGED_CATALOG
    }

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("Uncommitted pages evicted from an 8-frame pool are undone after a crash; indexes stay consistent")
    void uncommittedEvictedPagesAreUndoneAfterCrash() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, SEED_ROWS + 1000, "ghost");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= " + SEED_ROWS);

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(seedRows(), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(payload("base", 7)), rows(reopened, "SELECT v FROM t WHERE id = 7"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id = 500"));
        assertEquals(1, autocommit(reopened, "INSERT INTO t (id, v) VALUES (500, 'fresh')").getUpdateCount());
        assertThrows(SeonSqlException.class, () -> autocommit(reopened, "INSERT INTO t (id, v) VALUES (7, 'dup')"));
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ})
    @DisplayName("After a crash, transactions that read before they wrote are kept or undone as a whole, in whatever order they got their ids")
    void crashAfterReadsBeforeWrites(int isolation) {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction reader = db.beginTransaction(isolation);
        Transaction early = db.beginTransaction(isolation);
        Transaction late = db.beginTransaction(isolation);
        Transaction lost = db.beginTransaction(isolation);
        for (Transaction tx : List.of(reader, early, late, lost)) {
            exec(db, tx, "SELECT COUNT(*) FROM t");
        }

        // when
        exec(db, lost, "UPDATE t SET v = 'lost' WHERE id = 4");
        exec(db, late, "UPDATE t SET v = 'late' WHERE id = 2");
        exec(db, early, "UPDATE t SET v = 'early' WHERE id = 1");
        exec(db, early, "DELETE FROM t WHERE id = 3");
        db.commit(early);
        exec(db, late, "INSERT INTO t (id, v) VALUES (51, 'late')");
        db.commit(late);
        exec(db, lost, "INSERT INTO t (id, v) VALUES (52, 'lost')");
        // makes the log durable up to here
        autocommit(db, "INSERT INTO t (id, v) VALUES (53, 'last')");
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertTrue(lost.getTxId() < late.getTxId() && late.getTxId() < early.getTxId());
        assertEquals(0L, reader.getTxId());
        List<String> expected = seedRows();
        expected.set(0, "1:early");
        expected.set(1, "2:late");
        expected.remove(2);
        expected.add("51:late");
        expected.add("53:last");
        assertEquals(expected, rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(payload("base", 4)), rows(reopened, "SELECT v FROM t WHERE id = 4"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id IN (3, 52)"));
    }

    @Test
    @DisplayName("A crash right before the COMMIT record leaves only the previously committed state")
    void crashBeforeCommitRecord() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, SEED_ROWS + 1000, "ghost");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= " + SEED_ROWS);
        armCrash(db, "commit.beforeCommitRecord");

        // when
        assertThrows(IllegalStateException.class, () -> db.commit(tx));
        SeonDatabase reopened = open();

        // then
        assertEquals(seedRows(), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id = 60"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"checkpoint.afterFlush", "checkpoint.afterCatalogSave"})
    @DisplayName("A crash inside a checkpoint keeps exactly the committed rows, index and statement rollbacks")
    void crashInsideCheckpoint(String crashPoint) {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (51, 'kept-51'), (52, 'kept-52')");
        assertThrows(SeonSqlException.class,
                () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (53, 'gone-53'), (54, 'gone-54'), (1, 'dup')"));
        exec(db, tx, "CREATE INDEX ix_v ON t (v)");
        db.commit(tx);
        armCrash(db, crashPoint);

        // when
        assertThrows(IllegalStateException.class, db::checkpoint);
        SeonDatabase reopened = open();

        // then
        List<String> expected = seedRows();
        expected.add("51:kept-51");
        expected.add("52:kept-52");
        assertEquals(expected, rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertTrue(reopened.getCatalog().getTable("t").getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase("ix_v")));
        assertEquals(List.of("52"), rows(reopened, "SELECT id FROM t WHERE v = 'kept-52'"));
        assertThrows(SeonSqlException.class, () -> autocommit(reopened, "INSERT INTO t (id, v) VALUES (51, 'dup')"));
    }

    @Test
    @DisplayName("A rolled back row-moving UPDATE does not resurface after a crash that follows a later commit")
    void rolledBackRowMoveDoesNotResurfaceAfterCrash() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE m (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO m (id, v) VALUES (1, '" + "a".repeat(300) + "'), (2, '" + "b".repeat(3000) + "')");
        RecordId original = pkRid(db, "m", 1);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE m SET v = '" + "c".repeat(1500) + "' WHERE id = 1");
        assertNotEquals(original.pageId(), pkRid(db, "m", 1).pageId(), "precondition: UPDATE moves the row");
        db.rollback(tx);
        autocommit(db, "INSERT INTO m (id, v) VALUES (3, 'tail')");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1:300", "2:3000", "3:4"), rows(reopened, "SELECT id, LENGTH(v) FROM m ORDER BY id"));
    }

    @Test
    @DisplayName("A committed row is kept when its page on disk is already ahead of the log being replayed")
    void replayOntoNewerPageKeepsCommittedRow() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        db.checkpoint();
        insertSized(db, 1, 10);
        insertSized(db, 2, 1500);
        autocommit(db, "DELETE FROM p WHERE id = 1");
        insertSized(db, 3, 1200);
        autocommit(db, "DELETE FROM p WHERE id = 2");
        insertSized(db, 4, 10);
        insertSized(db, 5, 1500);
        int pageId = pkRid(db, "p", 3).pageId();
        assertEquals(List.of(new RecordId(pageId, 0), new RecordId(pageId, 1), new RecordId(pageId, 2)),
                List.of(pkRid(db, "p", 3), pkRid(db, "p", 4), pkRid(db, "p", 5)), "precondition: rows 3 and 4 reuse slots");
        db.getBufferPool().flushPage(pageId);

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("3:1200", "4:10", "5:1500"), rows(reopened, "SELECT id, LENGTH(v) FROM p ORDER BY id"));
        assertEquals(List.of("1200"), rows(reopened, "SELECT LENGTH(v) FROM p WHERE id = 3"));
    }

    @Test
    @DisplayName("A crash during recovery is repaired by the next open, and a third open sees the same data")
    void crashDuringRecoveryThenReopenTwice() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, 300, "kept");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= 10");
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (301, 'gone'), (5, 'dup')"));
        db.commit(tx);
        db.simulateCrashForTest();
        SeonDatabase.crashHookForTest(point -> {
            if ("recovery.afterPages".equals(point)) {
                throw new IllegalStateException("simulated crash at " + point);
            }
        });

        // when
        assertThrows(IllegalStateException.class, this::open);
        SeonDatabase.crashHookForTest(null);
        SeonDatabase second = open();
        List<String> afterSecondOpen = rows(second, "SELECT id, v FROM t ORDER BY id");
        second.close();
        SeonDatabase third = open();

        // then
        List<String> expected = new ArrayList<>();
        for (int id = 1; id <= 300; id++) {
            expected.add(id + ":" + (id <= 10 ? "changed" : payload(id <= SEED_ROWS ? "base" : "kept", id)));
        }
        assertEquals(expected, afterSecondOpen);
        assertEquals(expected, rows(third, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(payload("kept", 200)), rows(third, "SELECT v FROM t WHERE id = 200"));
    }

    @Test
    @DisplayName("Recovery that keeps dying after a few page writes still ends with exactly the committed rows")
    void crashBetweenRecoveryPageWrites() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(20000))");
        insertSized(db, 1, 9000);
        insertSized(db, 2, 1000);
        db.checkpoint();
        for (int id = 3; id <= 8; id++) {
            insertSized(db, id, 1500);
        }
        insertSized(db, 9, 9000);
        autocommit(db, "UPDATE p SET v = '" + "y".repeat(5000) + "' WHERE id = 3");
        autocommit(db, "DELETE FROM p WHERE id = 4");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "DELETE FROM p WHERE id = 1");
        exec(db, tx, "UPDATE p SET v = 'ghost' WHERE id = 9");
        exec(db, tx, "INSERT INTO p (id, v) VALUES (10, 'ghost')");
        db.getBufferPool().flushAll();
        db.simulateCrashForTest();

        // when
        int crashes = 0;
        SeonDatabase reopened = null;
        while (reopened == null) {
            AtomicInteger writesLeft = new AtomicInteger(crashes + 1);
            SeonDatabase.crashHookForTest(point -> {
                if ("recovery.afterPageWrite".equals(point) && writesLeft.decrementAndGet() == 0) {
                    throw new IllegalStateException("simulated crash at " + point);
                }
            });
            try {
                reopened = open();
            } catch (IllegalStateException e) {
                crashes++;
            }
        }
        SeonDatabase.crashHookForTest(null);

        // then
        assertTrue(crashes >= 8, "recovery wrote only " + crashes + " pages");
        List<String> expected = List.of("1:9000", "2:1000", "3:5000", "5:1500", "6:1500", "7:1500", "8:1500", "9:9000");
        assertEquals(expected, rows(reopened, "SELECT id, LENGTH(v) FROM p ORDER BY id"));
        assertEquals(List.of("x".repeat(9000)), rows(reopened, "SELECT v FROM p WHERE id = 9"));
        assertEquals(List.of("y".repeat(5000)), rows(reopened, "SELECT v FROM p WHERE id = 3"));
        reopened.close();
        assertEquals(expected, rows(open(), "SELECT id, LENGTH(v) FROM p ORDER BY id"));
    }

    @Test
    @DisplayName("A log whose final rows do not fit into a page fails the open and changes no file")
    void unrecoverableLogLeavesFilesUntouched() throws IOException {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE a (id INT PRIMARY KEY, v VARCHAR(20000))");
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO a (id, v) VALUES (1, 'first')");
        insertSized(db, 1, 10);
        int goodPage = pkRid(db, "a", 1).pageId();
        int fullPage = pkRid(db, "p", 1).pageId();
        assertTrue(goodPage < fullPage, "precondition: the page that fits is built first");
        int newPage = db.getBufferPool().getDiskManager().getTotalPageCount();
        db.close();
        try (WalManager wal = new WalManager(dir.resolve("db.wal"))) {
            wal.append(0L, WalRecordType.PAGE_INIT, newPage, null, false);
            wal.append(1L, WalRecordType.ROW_INSERT, goodPage, 1, textRow(1, 9000), false);
            wal.append(1L, WalRecordType.ROW_INSERT, fullPage, 1, textRow(1, 3000), false);
            wal.append(1L, WalRecordType.ROW_INSERT, fullPage, 2, textRow(2, 2000), false);
            wal.append(1L, WalRecordType.CATALOG_SNAPSHOT, -1, new byte[] {1}, false);
            wal.append(1L, WalRecordType.COMMIT, -1, null, true);
        }
        List<Path> files = List.of(dir.resolve("db.db"), dir.resolve("db.cat"), dir.resolve("db.wal"));
        List<byte[]> before = new ArrayList<>();
        for (Path file : files) {
            before.add(Files.readAllBytes(file));
        }

        // when
        SeonSqlException first = assertThrows(SeonSqlException.class, this::open);
        SeonSqlException second = assertThrows(SeonSqlException.class, this::open);

        // then
        assertTrue(first.getMessage().contains("page " + fullPage + " ") && first.getMessage().contains("2000 bytes"), first.getMessage());
        assertEquals(first.getMessage(), second.getMessage());
        for (int i = 0; i < files.size(); i++) {
            assertArrayEquals(before.get(i), Files.readAllBytes(files.get(i)), files.get(i).toString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("A page only an undone ALTER TABLE used does not keep the database from opening after a crash")
    void pageOfUndoneAlterDoesNotBlockRecovery(boolean isRolledBack) {
        // given
        List<String> expected = crashWithPageOfUndoneAlter(isRolledBack);

        // when
        SeonDatabase reopened = open();

        // then
        assertEquals(expected, rows(reopened, "SELECT id, LENGTH(v) FROM p ORDER BY id"));
        assertEquals(List.of("2400"), rows(reopened, "SELECT LENGTH(v) FROM p WHERE id = 1"));
        assertEquals(2, reopened.getCatalog().getTable("p").getColumns().size());
        reopened.close();
        assertEquals(expected, rows(open(), "SELECT id, LENGTH(v) FROM p ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"recovery.afterPageWrite", "recovery.afterPages", "checkpoint.afterFlush", "checkpoint.afterCatalogSave"})
    @DisplayName("Recovery that leaves out a page of no table can be repeated after it was cut off")
    void recoveryWithoutPageOfUndoneAlterIsRepeatable(String crashPoint) {
        // given
        List<String> expected = crashWithPageOfUndoneAlter(true);
        SeonDatabase.crashHookForTest(point -> {
            if (crashPoint.equals(point)) {
                throw new IllegalStateException("simulated crash at " + point);
            }
        });
        assertThrows(IllegalStateException.class, this::open);
        assertThrows(IllegalStateException.class, this::open);
        SeonDatabase.crashHookForTest(null);

        // when
        SeonDatabase reopened = open();

        // then
        assertEquals(expected, rows(reopened, "SELECT id, LENGTH(v) FROM p ORDER BY id"));
        assertEquals(List.of("1000"), rows(reopened, "SELECT LENGTH(v) FROM p WHERE id = 3"));
    }

    @ParameterizedTest
    @EnumSource(value = CrowdedPage.class, mode = EnumSource.Mode.EXCLUDE, names = {"ADDED_TO_TABLE", "ONLY_IN_LOGGED_CATALOG"})
    @DisplayName("Rows that do not fit into a page of no table are left out and all others are recovered")
    void crowdedPageOfNoTableIsLeftOut(CrowdedPage crowded) {
        // given
        logCrowdedPage(crowded);

        // when
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1:first", "2:logged"), rows(reopened, "SELECT id, v FROM a ORDER BY id"));
        assertEquals(crowded != CrowdedPage.OF_DROPPED_TABLE, reopened.getCatalog().hasTable("p"));
        reopened.close();
        assertEquals(List.of("logged"), rows(open(), "SELECT v FROM a WHERE id = 2"));
    }

    @ParameterizedTest
    @EnumSource(value = CrowdedPage.class, names = {"ADDED_TO_TABLE", "ONLY_IN_LOGGED_CATALOG"})
    @DisplayName("Rows that do not fit into a page a table got only through the log fail the open and change no file")
    void crowdedPageOfTableFailsOpen(CrowdedPage crowded) throws IOException {
        // given
        int pageId = logCrowdedPage(crowded);
        List<byte[]> before = fileContents();

        // when
        SeonSqlException e = assertThrows(SeonSqlException.class, this::open);

        // then
        assertTrue(e.getMessage().contains("page " + pageId + " ") && e.getMessage().contains("2000 bytes"), e.getMessage());
        assertSameContents(before, fileContents());
    }

    @Test
    @DisplayName("Opening without the catalog file still writes the logged rows, so they are back once the file is put back")
    void loggedRowsSurviveOpenWithoutCatalogFile() throws IOException {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        insertSized(db, 1, 10);
        db.checkpoint();
        insertSized(db, 2, 20);
        db.simulateCrashForTest();
        Path catalogFile = dir.resolve("db.cat");
        byte[] catalog = Files.readAllBytes(catalogFile);
        Files.delete(catalogFile);

        // when
        SeonDatabase withoutCatalog = open();
        boolean hasTable = withoutCatalog.getCatalog().hasTable("p");
        withoutCatalog.close();
        Files.write(catalogFile, catalog);

        // then
        assertFalse(hasTable);
        assertEquals(List.of("1:10", "2:20"), rows(open(), "SELECT id, LENGTH(v) FROM p ORDER BY id"));
    }

    @Test
    @DisplayName("A log whose catalog cannot be read fails the open and changes no file")
    void unreadableLoggedCatalogLeavesFilesUntouched() throws IOException {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        insertSized(db, 1, 10);
        int pageId = pkRid(db, "p", 1).pageId();
        db.close();
        try (WalManager wal = new WalManager(dir.resolve("db.wal"))) {
            wal.append(1L, WalRecordType.ROW_INSERT, pageId, 1, textRow(1, 2000), false);
            wal.append(1L, WalRecordType.CATALOG_SNAPSHOT, -1, new byte[] {1}, false);
            wal.append(1L, WalRecordType.COMMIT, -1, null, true);
        }
        List<byte[]> before = fileContents();

        // when
        SeonSqlException e = assertThrows(SeonSqlException.class, this::open);

        // then
        assertTrue(e.getMessage().contains("catalog"), e.getMessage());
        assertSameContents(before, fileContents());
    }

    @Test
    @DisplayName("Overflow rows rewritten by a committed ALTER TABLE are read back from their page images after a crash")
    void overflowRowsOfCommittedAlterSurviveCrash() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(20000))");
        insertSized(db, 1, 9000);
        insertSized(db, 2, 100);
        db.checkpoint();
        autocommit(db, "ALTER TABLE p ADD COLUMN w VARCHAR(10) DEFAULT 'w'");
        autocommit(db, "INSERT INTO p (id, v) VALUES (3, 'after')");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1:9000:w", "2:100:w", "3:5:w"), rows(reopened, "SELECT id, LENGTH(v), w FROM p ORDER BY id"));
        assertEquals(List.of("x".repeat(9000)), rows(reopened, "SELECT v FROM p WHERE id = 1"));
    }

    @Test
    @DisplayName("A sequence value stored by a committed row is not issued again after a crash, though NEXT VALUE FOR is not transactional")
    void sequenceValueOfCommittedRowSurvivesCrash() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id BIGINT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "CREATE SEQUENCE s");
        autocommit(db, "INSERT INTO t (id, v) VALUES (0, 'seed')");
        List<String> handedOut = rows(db, "SELECT NEXT VALUE FOR s");
        autocommit(db, "INSERT INTO t (id, v) VALUES (NEXT VALUE FOR s, 'row')");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1"), handedOut);
        assertEquals(List.of("0:seed", "2:row"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("3"), rows(reopened, "SELECT NEXT VALUE FOR s"));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("crash", dir.resolve("db"), 8);
        opened.add(db);
        return db;
    }

    /**
     * Crashes with a page on disk that belongs to no table and has no room for a row the log puts back into it.
     * @return id and length of the committed rows of table p
     */
    private List<String> crashWithPageOfUndoneAlter(boolean isRolledBack) {
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        insertSized(db, 1, 2400);
        insertSized(db, 2, 1500);
        insertSized(db, 3, 1000);
        insertSized(db, 4, 2900);
        db.checkpoint();
        List<String> committed = rows(db, "SELECT id, LENGTH(v) FROM p ORDER BY id");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "ALTER TABLE p ADD COLUMN c VARCHAR(300) DEFAULT '" + "c".repeat(300) + "'");
        int newPage = pkRid(db, "p", 1).pageId();
        assertEquals(List.of(new RecordId(newPage, 0), new RecordId(newPage, 1)), List.of(pkRid(db, "p", 1), pkRid(db, "p", 3)),
                "precondition: ALTER moves rows 1 and 3 into a new page");
        // logs row 1 as deleted from the new page and put back, though nothing in the log created that page
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "UPDATE p SET id = 2 WHERE id = 1"));
        exec(db, tx, "ALTER TABLE p ADD COLUMN d VARCHAR(300) DEFAULT '" + "d".repeat(300) + "'");
        assertNotEquals(newPage, pkRid(db, "p", 1).pageId(), "precondition: row 1 leaves the new page");
        assertEquals(new RecordId(newPage, 1), pkRid(db, "p", 3), "precondition: row 3 grows inside the new page");
        db.getBufferPool().flushAll();
        if (isRolledBack) {
            db.rollback(tx);
            insertSized(db, 5, 10);
            committed.add("5:10");
        }
        db.simulateCrashForTest();
        return committed;
    }

    /** @return the page for which the log now holds two rows that do not fit together, next to a new row 2 of table a */
    private int logCrowdedPage(CrowdedPage crowded) {
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE a (id INT PRIMARY KEY, v VARCHAR(100))");
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO a (id, v) VALUES (1, 'first')");
        insertSized(db, 1, 10);
        int goodPage = pkRid(db, "a", 1).pageId();
        int newPage = db.getBufferPool().getDiskManager().getTotalPageCount();
        int pageId = crowded == CrowdedPage.OF_DROPPED_TABLE ? pkRid(db, "p", 1).pageId() : newPage;
        byte[] row = RowCodec.encode(new Value[] {Value.ofInt(2), Value.ofVarchar("logged")}, db.getCatalog().getTable("a").getColumns());
        db.close();
        CatalogManager catalog = new CatalogManager(dir.resolve("db.cat"));
        try (WalManager wal = new WalManager(dir.resolve("db.wal"))) {
            wal.append(0L, WalRecordType.PAGE_INIT, newPage, null, false);
            switch (crowded) {
                case IMAGE_IN_NO_TABLE -> {
                    byte[] image = new byte[DiskManager.PAGE_SIZE];
                    SlottedPage.init(image, PageTemplate.EMPTY).insertInline(textRow(1, 3000));
                    wal.append(1L, WalRecordType.PAGE_AFTER, newPage, image, false);
                }
                case ADDED_TO_MISSING_TABLE -> wal.append(0L, WalRecordType.TABLE_ADD_PAGE, newPage, "gone".getBytes(StandardCharsets.UTF_8), false);
                case ADDED_TO_TABLE, GONE_FROM_LATER_CATALOG ->
                        wal.append(0L, WalRecordType.TABLE_ADD_PAGE, newPage, "p".getBytes(StandardCharsets.UTF_8), false);
                case ONLY_IN_LOGGED_CATALOG -> catalog.getTable("p").addPageId(newPage);
                case OF_DROPPED_TABLE -> catalog.dropTable("p");
                default -> {
                }
            }
            wal.append(1L, WalRecordType.ROW_INSERT, goodPage, 1, row, false);
            wal.append(1L, WalRecordType.ROW_INSERT, pageId, 1, textRow(1, 3000), false);
            wal.append(1L, WalRecordType.ROW_INSERT, pageId, 2, textRow(2, 2000), false);
            if (crowded != CrowdedPage.ADDED_TO_TABLE && crowded != CrowdedPage.ADDED_TO_MISSING_TABLE) {
                wal.append(1L, WalRecordType.CATALOG_SNAPSHOT, -1, catalog.serializeToBytes(), false);
            }
            wal.append(1L, WalRecordType.COMMIT, -1, null, true);
        }
        return pageId;
    }

    private List<byte[]> fileContents() throws IOException {
        List<byte[]> contents = new ArrayList<>();
        for (String file : List.of("db.db", "db.cat", "db.wal")) {
            contents.add(Files.readAllBytes(dir.resolve(file)));
        }
        return contents;
    }

    private static void assertSameContents(List<byte[]> expected, List<byte[]> actual) {
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), actual.get(i), "file " + i);
        }
    }

    private static void seed(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", 1, SEED_ROWS, "base");
        db.commit(tx);
    }

    private static void insertSized(SeonDatabase db, int id, int length) {
        autocommit(db, "INSERT INTO p (id, v) VALUES (" + id + ", '" + "x".repeat(length) + "')");
    }

    private static List<String> seedRows() {
        List<String> expected = new ArrayList<>();
        for (int id = 1; id <= SEED_ROWS; id++) {
            expected.add(id + ":" + payload("base", id));
        }
        return expected;
    }

    private static void armCrash(SeonDatabase db, String crashPoint) {
        SeonDatabase.crashHookForTest(point -> {
            if (crashPoint.equals(point)) {
                SeonDatabase.crashHookForTest(null);
                db.simulateCrashForTest();
                throw new IllegalStateException("simulated crash at " + point);
            }
        });
    }
}
