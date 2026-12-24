package com.seon.seonsql.wal;

import com.seon.seonsql.engine.QueryExecutor;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.BufferFrame;
import com.seon.seonsql.storage.SlottedPage;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WalFailureTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        WalManager.clearFaultForTest();
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("A torn append is cut off again, so a commit logged after it survives recovery")
    void tornAppendIsCutOff() {
        // given
        Path walPath = dir.resolve("unit.wal");
        try (WalManager wal = new WalManager(walPath)) {
            wal.append(1, WalRecordType.BEGIN, -1, null, true);
            WalManager.injectFaultForTest(WalRecordType.PAGE_AFTER, WalManager.FaultKind.TORN_WRITE);

            // when
            assertThrows(SeonSqlException.class, () -> wal.append(1, WalRecordType.PAGE_AFTER, 3, new byte[4096], false));
            wal.append(2, WalRecordType.BEGIN, -1, null, false);
            wal.append(2, WalRecordType.COMMIT, -1, null, true);
        }

        // then
        try (WalManager reopened = new WalManager(walPath)) {
            List<WalRecordType> types = reopened.readRecordsSinceLastCheckpoint().stream().map(WalRecord::type).toList();
            assertEquals(List.of(WalRecordType.BEGIN, WalRecordType.BEGIN, WalRecordType.COMMIT), types);
        }
    }

    @Test
    @DisplayName("A torn append that cannot be cut off marks the WAL broken and refuses later appends")
    void unrepairableTornAppendBreaksWal() {
        try (WalManager wal = new WalManager(dir.resolve("broken.wal"))) {
            // given
            WalManager.injectFaultForTest(WalRecordType.BEGIN, WalManager.FaultKind.TORN_WRITE_UNREPAIRABLE);

            // when
            SeonSqlException first = assertThrows(SeonSqlException.class, () -> wal.append(1, WalRecordType.BEGIN, -1, null, false));
            SeonSqlException next = assertThrows(SeonSqlException.class, () -> wal.append(2, WalRecordType.BEGIN, -1, null, true));

            // then
            assertTrue(wal.isBroken());
            assertEquals(SqlState.DATABASE_POISONED, first.getSqlState());
            assertEquals(SqlState.DATABASE_POISONED, next.getSqlState());
        }
    }

    @Test
    @DisplayName("Appends, syncs and a truncate on an interrupted thread keep the WAL open and leave the interrupt flag set")
    void interruptedThreadKeepsWalOpen() {
        // given
        Path walPath = dir.resolve("interrupt.wal");
        boolean flagKept;
        boolean broken;
        try (WalManager wal = new WalManager(walPath)) {
            Thread.currentThread().interrupt();

            // when
            try {
                wal.append(1, WalRecordType.BEGIN, -1, null, true);
                wal.truncate();
                wal.append(2, WalRecordType.BEGIN, -1, null, false);
                wal.append(2, WalRecordType.COMMIT, -1, null, true);
                flagKept = Thread.currentThread().isInterrupted();
            } finally {
                Thread.interrupted();
            }
            broken = wal.isBroken();
        }

        // then
        assertTrue(flagKept);
        assertFalse(broken);
        try (WalManager reopened = new WalManager(walPath)) {
            List<WalRecordType> types = reopened.readRecordsSinceLastCheckpoint().stream().map(WalRecord::type).toList();
            assertEquals(List.of(WalRecordType.BEGIN, WalRecordType.COMMIT), types);
        }
    }

    @Test
    @DisplayName("A failed fsync of the COMMIT record poisons the database; reopen settles the unknown outcome from the WAL")
    void commitForceFailurePoisonsDatabase() {
        // given
        SeonDatabase db = open();
        run(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        run(db, "INSERT INTO t (id) VALUES (1)");
        Transaction tx = db.beginTransaction();
        new QueryExecutor(db).executeSql("INSERT INTO t (id) VALUES (2)", tx, List.of());
        WalManager.injectFaultForTest(WalRecordType.COMMIT, WalManager.FaultKind.FORCE_FAILURE);

        // when
        SeonSqlException commit = assertThrows(SeonSqlException.class, () -> db.commit(tx));
        SeonSqlException next = assertThrows(SeonSqlException.class, () -> run(db, "SELECT id FROM t"));
        db.close();
        SeonDatabase reopened = open();

        // then
        assertEquals(SqlState.DATABASE_POISONED, commit.getSqlState());
        assertEquals(SqlState.DATABASE_POISONED, next.getSqlState());
        assertEquals(List.of("1", "2"), ids(reopened));
    }

    @Test
    @DisplayName("A torn COMMIT record poisons the database; reopen treats the transaction as rolled back")
    void tornCommitRecordPoisonsDatabase() {
        // given
        SeonDatabase db = open();
        run(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        run(db, "INSERT INTO t (id) VALUES (1)");
        Transaction tx = db.beginTransaction();
        new QueryExecutor(db).executeSql("INSERT INTO t (id) VALUES (2)", tx, List.of());
        WalManager.injectFaultForTest(WalRecordType.COMMIT, WalManager.FaultKind.TORN_WRITE);

        // when
        SeonSqlException commit = assertThrows(SeonSqlException.class, () -> db.commit(tx));
        boolean poisoned = db.isPoisoned();
        db.close();
        SeonDatabase reopened = open();

        // then
        assertEquals(SqlState.DATABASE_POISONED, commit.getSqlState());
        assertTrue(poisoned);
        assertEquals(List.of("1"), ids(reopened));
    }

    @Test
    @DisplayName("A ROW_INSERT that breaks the WAL leaves its page unchanged, and no dirty page is written while the database is poisoned")
    void brokenPageBeforeLeavesPageUnchangedAndUnflushed() {
        // given
        SeonDatabase db = open();
        run(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        run(db, "INSERT INTO t (id) VALUES (1)");
        int pageId = db.getCatalog().getTable("t").pageIdAt(0);
        Transaction tx = db.beginTransaction();
        WalManager.injectFaultForTest(WalRecordType.ROW_INSERT, WalManager.FaultKind.TORN_WRITE_UNREPAIRABLE);

        // when
        SeonSqlException insert = assertThrows(SeonSqlException.class,
                () -> new QueryExecutor(db).executeSql("INSERT INTO t (id) VALUES (2)", tx, List.of()));
        BufferFrame frame = db.getBufferPool().fetchPage(pageId);
        int liveRows = new SlottedPage(frame.getData()).getLiveRowCount();
        db.getBufferPool().unpinPage(pageId, false);
        SeonSqlException flush = assertThrows(SeonSqlException.class, () -> db.getBufferPool().flushPage(pageId));
        db.rollback(tx);
        db.close();
        SeonDatabase reopened = open();

        // then
        assertEquals(SqlState.DATABASE_POISONED, insert.getSqlState());
        assertEquals(1, liveRows);
        assertEquals(SqlState.DATABASE_POISONED, flush.getSqlState());
        assertEquals(List.of("1"), ids(reopened));
    }

    @Test
    @DisplayName("An IDENTITY number whose record could not be logged is not taken, so nobody commits a smaller one relying on it")
    void unloggedIdentityNumberIsNotTaken() {
        // given
        SeonDatabase db = open();
        run(db, "CREATE TABLE t (id INT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY)");
        WalManager.injectFaultForTest(WalRecordType.AUTO_INC_ADVANCE, WalManager.FaultKind.TORN_WRITE);

        // when
        SeonSqlException explicit = assertThrows(SeonSqlException.class, () -> run(db, "INSERT INTO t (id) VALUES (100)"));
        long afterExplicit = db.getCatalog().getTable("t").getAutoIncrementCounter();
        WalManager.injectFaultForTest(WalRecordType.AUTO_INC_ADVANCE, WalManager.FaultKind.TORN_WRITE);
        assertThrows(SeonSqlException.class, () -> run(db, "INSERT INTO t (id) VALUES (DEFAULT)"));
        long afterGenerated = db.getCatalog().getTable("t").getAutoIncrementCounter();
        run(db, "INSERT INTO t (id) VALUES (DEFAULT)");

        // then
        assertEquals(SqlState.INTERNAL_ERROR, explicit.getSqlState());
        assertEquals(0, afterExplicit);
        assertEquals(0, afterGenerated);
        assertEquals(List.of("1"), ids(db));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("wal-failure", dir.resolve("db"), 16);
        opened.add(db);
        return db;
    }

    private static QueryResult run(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        try {
            QueryResult result = new QueryExecutor(db).executeSql(sql, tx, List.of());
            db.commit(tx);
            return result;
        } catch (RuntimeException e) {
            db.rollback(tx);
            throw e;
        }
    }

    private static List<String> ids(SeonDatabase db) {
        List<String> ids = new ArrayList<>();
        for (Value[] row : run(db, "SELECT id FROM t ORDER BY id").getRows()) {
            ids.add(row[0].asString());
        }
        return ids;
    }
}
