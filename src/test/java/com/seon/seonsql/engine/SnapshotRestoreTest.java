package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.payload;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class SnapshotRestoreTest {
    private static final int SNAPSHOT_ROWS = 50;
    private static final int LIVE_ROWS = 285;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    /** Why a snapshot cannot be restored. */
    private enum Damage {
        NO_DATA_FILE("data.db"),
        NO_CATALOG("data.cat"),
        CUT_OFF_PAGE("data.db"),
        MISSING_PAGES("data.db"),
        OTHER_FORMAT("data.cat"),
        CUT_OFF_CATALOG("data.cat");

        private final String fileName;

        Damage(String fileName) {
            this.fileName = fileName;
        }

        private byte[] apply(byte[] content) {
            return switch (this) {
                case NO_DATA_FILE, NO_CATALOG -> null;
                case CUT_OFF_PAGE, CUT_OFF_CATALOG -> Arrays.copyOf(content, content.length - 10);
                case MISSING_PAGES -> Arrays.copyOf(content, content.length - DiskManager.PAGE_SIZE);
                case OTHER_FORMAT -> ByteBuffer.wrap(content.clone()).putInt(4, 3).array();
            };
        }
    }

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        System.clearProperty("seonsql.lockTimeoutMs");
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"..", ".", "...", " .. "})
    @DisplayName("A snapshot name of dots only is rejected and no file next to the snapshots is touched")
    void nameOfDotsOnlyIsRejected(String name) throws IOException {
        // given
        SeonDatabase db = openWithSnapshot();
        Path bystander = Files.writeString(dir.resolve("notes.txt"), "keep me");

        // when
        SeonSqlException delete = assertThrows(SeonSqlException.class, () -> db.deleteSnapshot(name));
        boolean isBystanderKept = Files.exists(bystander);
        boolean isDatabaseKept = Files.exists(dir.resolve("db.db")) && Files.exists(dir.resolve("db.cat"));
        SeonSqlException restore = assertThrows(SeonSqlException.class, () -> db.restoreSnapshot(name));
        SeonSqlException create = assertThrows(SeonSqlException.class, () -> db.createSnapshot(name));

        // then
        assertTrue(isBystanderKept, "notes.txt was deleted");
        assertTrue(isDatabaseKept, "the database files were deleted");
        assertEquals(List.of(SqlState.INVALID_ARGUMENT, SqlState.INVALID_ARGUMENT, SqlState.INVALID_ARGUMENT),
                List.of(delete.getSqlState(), restore.getSqlState(), create.getSqlState()));
        assertEquals("keep me", Files.readString(bystander));
        assertEquals(List.of("snap"), db.listSnapshots().stream().map(SeonDatabase.SnapshotInfo::name).toList());
        db.close();
        assertEquals(List.of(String.valueOf(LIVE_ROWS)), rows(open(), "SELECT COUNT(*) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {".hidden", "..a", "a..", "v1.0", "-"})
    @DisplayName("Other names with dots stay valid, so snapshots that have them can still be restored and deleted")
    void otherNamesWithDotsStayValid(String name) {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        db.createSnapshot(name);
        autocommit(db, "INSERT INTO t (id) VALUES (1)");

        // when
        db.restoreSnapshot(name);
        boolean isDeleted = db.deleteSnapshot(name);

        // then
        assertEquals(List.of(), rows(db, "SELECT id FROM t"));
        assertTrue(isDeleted);
        assertEquals(List.of(), db.listSnapshots());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("A restored table takes its name back from a temporary table, and temporary tables of other names stay")
    void restoredTableReplacesTemporaryOne(boolean isFile) {
        // given
        SeonDatabase db = isFile ? open() : new SeonDatabase("restore_temporary", null, 64);
        opened.add(db);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO t (id) VALUES (1)");
        db.createSnapshot("snap");
        autocommit(db, "DROP TABLE t");
        autocommit(db, "CREATE GLOBAL TEMPORARY TABLE T (id INT PRIMARY KEY)");
        autocommit(db, "CREATE GLOBAL TEMPORARY TABLE HT_t (id INT PRIMARY KEY)");

        // when
        db.restoreSnapshot("snap");
        autocommit(db, "INSERT INTO t (id) VALUES (2)");

        // then
        assertEquals(List.of("1", "2"), rows(db, "SELECT id FROM t ORDER BY id"));
        Transaction tx = db.beginTransaction();
        EngineTestSupport.exec(db, tx, "INSERT INTO HT_t (id) VALUES (5)");
        assertEquals("5", EngineTestSupport.exec(db, tx, "SELECT id FROM HT_t").getRows().get(0)[0].toString());
        db.rollback(tx);
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshotRestore.afterMarker", "snapshotRestore.afterDataFile",
            "snapshotRestore.afterCatalogSave", "snapshotRestore.afterWalTruncate"})
    @DisplayName("A crash at any point of a restore opens with exactly the snapshot, and later writes survive a reopen")
    void crashDuringRestoreOpensWithSnapshot(String crashPoint) {
        // given
        crashRestore(crashPoint);

        // when
        SeonDatabase reopened = open();

        // then
        assertUsableSnapshot(reopened);
    }

    @ParameterizedTest
    @ValueSource(strings = {"snapshotRestore.afterDataFile", "snapshotRestore.afterCatalogSave",
            "snapshotRestore.afterWalTruncate"})
    @DisplayName("A restore that is repeated by the open can be cut off and repeated again")
    void crashWhileRepeatingRestore(String crashPoint) {
        // given
        crashRestore("snapshotRestore.afterDataFile");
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
        assertUsableSnapshot(reopened);
    }

    @Test
    @DisplayName("A data file that a restore had written only halfway is replaced as a whole by the next open")
    void halfWrittenDataFileIsReplaced() throws IOException {
        // given
        crashRestore("snapshotRestore.afterMarker");
        byte[] source = Files.readAllBytes(snapshotFile("data.db"));
        int written = source.length / 2 + DiskManager.PAGE_SIZE / 3;
        try (RandomAccessFile file = new RandomAccessFile(dir.resolve("db.db").toFile(), "rw")) {
            file.setLength(source.length);
            file.write(source, 0, written);
        }

        // when
        SeonDatabase reopened = open();

        // then
        assertUsableSnapshot(reopened);
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    @DisplayName("An unfinished restore with an unusable snapshot fails the open, changes no file and ends once it is back")
    void unusableSnapshotFailsOpen(Damage damage) throws IOException {
        // given
        crashRestore("snapshotRestore.afterDataFile");
        Path damaged = snapshotFile(damage.fileName);
        byte[] intact = Files.readAllBytes(damaged);
        replace(damaged, damage.apply(intact));
        List<byte[]> before = fileContents();

        // when
        SeonSqlException first = assertThrows(SeonSqlException.class, this::open);
        SeonSqlException second = assertThrows(SeonSqlException.class, this::open);

        // then
        assertTrue(first.getMessage().contains("restore of snapshot 'snap'"), first.getMessage());
        assertEquals(first.getMessage(), second.getMessage());
        List<byte[]> after = fileContents();
        for (int i = 0; i < before.size(); i++) {
            assertArrayEquals(before.get(i), after.get(i), "file " + i);
        }
        replace(damaged, intact);
        assertUsableSnapshot(open());
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    @DisplayName("Restoring an unusable snapshot fails before anything changes and leaves the database usable")
    void unusableSnapshotIsRefusedBeforeAnyChange(Damage damage) throws IOException {
        // given
        SeonDatabase db = openWithSnapshot();
        Path damaged = snapshotFile(damage.fileName);
        replace(damaged, damage.apply(Files.readAllBytes(damaged)));

        // when
        assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));

        // then
        assertFalse(db.isPoisoned());
        assertFalse(Files.exists(dir.resolve("db.restore")));
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
        autocommit(db, "INSERT INTO t (id, v) VALUES (1000, 'after')");
        db.simulateCrashForTest();
        assertEquals(List.of(String.valueOf(LIVE_ROWS + 1)), rows(open(), "SELECT COUNT(*) FROM t"));
    }

    @Test
    @DisplayName("A restore that cannot write its marker changes nothing and leaves the database usable")
    void failedMarkerChangesNothing() throws IOException {
        // given
        SeonDatabase db = openWithSnapshot();
        Path blocker = Files.createDirectory(dir.resolve("db.restore.tmp"));

        // when
        assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));

        // then
        assertFalse(db.isPoisoned());
        assertFalse(Files.exists(dir.resolve("db.restore")));
        assertEquals(List.of(String.valueOf(LIVE_ROWS)), rows(db, "SELECT COUNT(*) FROM t"));
        Files.delete(blocker);
        db.restoreSnapshot("snap");
        assertUsableSnapshot(db);
    }

    @Test
    @DisplayName("A failure halfway poisons the database and keeps the snapshot until a reopen ends the restore")
    void failureHalfwayPoisonsAndKeepsSnapshot() {
        // given
        SeonDatabase db = openWithSnapshot();
        db.createSnapshot("other");
        SeonDatabase.crashHookForTest(point -> {
            if ("snapshotRestore.afterDataFile".equals(point)) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "simulated disk failure");
            }
        });

        // when
        SeonSqlException failure = assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));
        SeonDatabase.crashHookForTest(null);

        // then
        assertTrue(db.isPoisoned());
        assertEquals(SqlState.DATABASE_POISONED, failure.getSqlState());
        assertTrue(failure.getMessage().contains("simulated disk failure"), failure.getMessage());
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
        for (String sameSnapshot : List.of("snap", "SNAP")) {
            SeonSqlException delete = assertThrows(SeonSqlException.class, () -> db.deleteSnapshot(sameSnapshot));
            assertEquals(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, delete.getSqlState());
        }
        assertThrows(SeonSqlException.class, () -> db.createSnapshot("snap"));
        assertTrue(db.deleteSnapshot("other"));
        db.close();
        assertUsableSnapshot(open());
        assertTrue(opened.getLast().deleteSnapshot("snap"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("Reads that start while the content is being replaced wait and then see the snapshot")
    void readsWaitForRestore(boolean isInMemory) throws Exception {
        // given
        SeonDatabase db = isInMemory ? new SeonDatabase("restore", null, 8) : open();
        fillAndSnapshot(db);
        List<String> queries = List.of("SELECT COUNT(*) FROM t",
                "SELECT id FROM t WHERE v = '" + payload("base", 7) + "'", "SELECT NEXT VALUE FOR s");
        List<FutureTask<List<String>>> reads = new ArrayList<>();
        List<String> finishedEarly = new ArrayList<>();
        SeonDatabase.crashHookForTest(point -> {
            if (!"snapshotRestore.afterDataFile".equals(point)) {
                return;
            }
            for (String query : queries) {
                reads.add(start(() -> rows(db, query)));
            }
            for (int i = 0; i < queries.size(); i++) {
                if (endsWithin(reads.get(i), 200)) {
                    finishedEarly.add(queries.get(i));
                }
            }
        });

        // when
        db.restoreSnapshot("snap");
        SeonDatabase.crashHookForTest(null);

        // then
        assertEquals(List.of(), finishedEarly);
        List<List<String>> results = new ArrayList<>();
        for (FutureTask<List<String>> read : reads) {
            results.add(read.get(10, TimeUnit.SECONDS));
        }
        assertEquals(List.of(List.of(String.valueOf(SNAPSHOT_ROWS)), List.of("7"), List.of("2")), results);
        assertEquals(List.of("1"), rows(db, "SELECT id FROM dropped"));
        assertFalse(db.getCatalog().hasTable("extra"));
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
    }

    @Test
    @DisplayName("A transaction that begins while the restore waits for a reader is noticed and nothing is replaced")
    void transactionBegunDuringLockWaitStopsRestore() throws Exception {
        // given
        SeonDatabase db = openWithSnapshot();
        LockHandle reader = db.getLockManager().acquireRead("t");
        FutureTask<SeonDatabase.SnapshotInfo> restore = startRestoreAndAwaitLockWait(db);

        // when
        Transaction tx = db.beginTransaction();
        reader.release();
        ExecutionException failure = assertThrows(ExecutionException.class, () -> restore.get(20, TimeUnit.SECONDS));
        db.rollback(tx);

        // then
        assertEquals(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE,
                assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
        assertFalse(db.isPoisoned());
        assertFalse(Files.exists(dir.resolve("db.restore")));
        assertEquals(List.of(String.valueOf(LIVE_ROWS)), rows(db, "SELECT COUNT(*) FROM t"));
        db.restoreSnapshot("snap");
        assertUsableSnapshot(db);
    }

    @Test
    @DisplayName("A transaction that has only read so far stops a restore until it ends")
    void openReadTransactionStopsRestore() {
        // given
        SeonDatabase db = openWithSnapshot();
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT COUNT(*) FROM t");

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));
        QueryResult seen = exec(db, reader, "SELECT COUNT(*) FROM t");
        db.commit(reader);
        db.restoreSnapshot("snap");

        // then
        assertEquals(SqlState.OBJECT_NOT_IN_PREREQUISITE_STATE, refused.getSqlState());
        assertEquals(String.valueOf(LIVE_ROWS), seen.getRows().getFirst()[0].asString());
        assertUsableSnapshot(db);
    }

    @Test
    @DisplayName("A snapshot deleted while its restore waits for a reader ends the restore before anything changes")
    void snapshotDeletedDuringLockWaitStopsRestore() throws Exception {
        // given
        SeonDatabase db = openWithSnapshot();
        LockHandle reader = db.getLockManager().acquireRead("t");
        FutureTask<SeonDatabase.SnapshotInfo> restore = startRestoreAndAwaitLockWait(db);

        // when
        boolean isDeleted = db.deleteSnapshot("snap");
        reader.release();
        ExecutionException failure = assertThrows(ExecutionException.class, () -> restore.get(20, TimeUnit.SECONDS));

        // then
        assertTrue(isDeleted);
        assertEquals(SqlState.INVALID_ARGUMENT, assertInstanceOf(SeonSqlException.class, failure.getCause()).getSqlState());
        assertFalse(db.isPoisoned());
        assertFalse(Files.exists(dir.resolve("db.restore")));
        db.close();
        assertEquals(List.of(String.valueOf(LIVE_ROWS)), rows(open(), "SELECT COUNT(*) FROM t"));
    }

    @Test
    @DisplayName("A restore gives up on a table that stays locked past the lock timeout and releases every lock it took")
    void restoreTimesOutOnLockedTable() {
        // given
        System.setProperty("seonsql.lockTimeoutMs", "200");
        SeonDatabase db = openWithSnapshot();
        LockHandle reader = db.getLockManager().acquireRead("t");

        // when
        SeonSqlException failure = assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));
        reader.release();

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, failure.getSqlState());
        assertFalse(db.isPoisoned());
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
        autocommit(db, "CREATE TABLE another (id INT PRIMARY KEY)");
        db.restoreSnapshot("snap");
        assertUsableSnapshot(db);
    }

    @Test
    @DisplayName("Closing the database or deleting the snapshot waits until a running restore has ended")
    void closeAndDeleteWaitForRestore() throws Exception {
        // given
        SeonDatabase db = openWithSnapshot();
        List<FutureTask<Boolean>> calls = new ArrayList<>();
        List<Boolean> endedEarly = new ArrayList<>();
        SeonDatabase.crashHookForTest(point -> {
            if ("snapshotRestore.afterDataFile".equals(point)) {
                calls.add(start(() -> db.deleteSnapshot("snap")));
                calls.add(start(() -> {
                    db.close();
                    return true;
                }));
                calls.forEach(call -> endedEarly.add(endsWithin(call, 200)));
            }
        });

        // when
        db.restoreSnapshot("snap");
        SeonDatabase.crashHookForTest(null);

        // then
        assertEquals(List.of(false, false), endedEarly);
        for (FutureTask<Boolean> call : calls) {
            assertTrue(call.get(10, TimeUnit.SECONDS));
        }
        assertUsableSnapshot(open());
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("restore", dir.resolve("db"), 8);
        opened.add(db);
        return db;
    }

    private SeonDatabase openWithSnapshot() {
        SeonDatabase db = open();
        fillAndSnapshot(db);
        return db;
    }

    /** Takes the snapshot "snap" and then changes rows, tables and a sequence. */
    private static void fillAndSnapshot(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        autocommit(db, "CREATE INDEX ix_v ON t (v)");
        autocommit(db, "CREATE TABLE dropped (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO dropped (id) VALUES (1)");
        autocommit(db, "CREATE SEQUENCE s");
        rows(db, "SELECT NEXT VALUE FOR s");
        insertCommitted(db, 1, SNAPSHOT_ROWS, "base");
        db.createSnapshot("snap");
        insertCommitted(db, SNAPSHOT_ROWS + 1, LIVE_ROWS, "later");
        autocommit(db, "UPDATE t SET v = 'changed' WHERE id <= 10");
        autocommit(db, "DROP TABLE dropped");
        autocommit(db, "CREATE TABLE extra (id INT PRIMARY KEY)");
        rows(db, "SELECT NEXT VALUE FOR s");
    }

    private static void insertCommitted(SeonDatabase db, int fromId, int toId, String tag) {
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", fromId, toId, tag);
        db.commit(tx);
    }

    private void crashRestore(String crashPoint) {
        SeonDatabase db = openWithSnapshot();
        SeonDatabase.crashHookForTest(point -> {
            if (crashPoint.equals(point)) {
                SeonDatabase.crashHookForTest(null);
                db.simulateCrashForTest();
                throw new IllegalStateException("simulated crash at " + point);
            }
        });
        assertThrows(RuntimeException.class, () -> db.restoreSnapshot("snap"));
    }

    /** Checks the restored content, then writes to it and checks again after a crash and after a clean close. */
    private void assertUsableSnapshot(SeonDatabase db) {
        List<String> expected = new ArrayList<>();
        for (int id = 1; id <= SNAPSHOT_ROWS; id++) {
            expected.add(id + ":" + payload("base", id));
        }
        assertEquals(expected, rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("7"), rows(db, "SELECT id FROM t WHERE v = '" + payload("base", 7) + "'"));
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE v = 'changed'"));
        assertEquals(List.of(), rows(db, "SELECT v FROM t WHERE id = 200"));
        assertEquals(List.of("1"), rows(db, "SELECT id FROM dropped"));
        assertFalse(db.getCatalog().hasTable("extra"));
        assertEquals(List.of("2"), rows(db, "SELECT NEXT VALUE FOR s"));
        assertFalse(Files.exists(dir.resolve("db.restore")));

        autocommit(db, "INSERT INTO t (id, v) VALUES (200, 'fresh')");
        autocommit(db, "DELETE FROM t WHERE id = 1");
        expected.removeFirst();
        expected.add("200:fresh");
        db.simulateCrashForTest();
        SeonDatabase recovered = open();
        assertEquals(expected, rows(recovered, "SELECT id, v FROM t ORDER BY id"));
        recovered.close();
        SeonDatabase reopened = open();
        assertEquals(expected, rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("200"), rows(reopened, "SELECT id FROM t WHERE v = 'fresh'"));
    }

    private Path snapshotFile(String fileName) {
        return dir.resolve("db.snapshots").resolve("snap").resolve(fileName);
    }

    private List<byte[]> fileContents() throws IOException {
        List<byte[]> contents = new ArrayList<>();
        for (String file : List.of("db.db", "db.cat", "db.wal", "db.restore")) {
            contents.add(Files.readAllBytes(dir.resolve(file)));
        }
        return contents;
    }

    /** @param content null to delete the file */
    private static void replace(Path file, byte[] content) throws IOException {
        if (content == null) {
            Files.delete(file);
        } else {
            Files.write(file, content);
        }
    }

    private static <T> FutureTask<T> start(Callable<T> call) {
        FutureTask<T> task = new FutureTask<>(call);
        Thread.ofPlatform().daemon().start(task);
        return task;
    }

    private static FutureTask<SeonDatabase.SnapshotInfo> startRestoreAndAwaitLockWait(SeonDatabase db) {
        FutureTask<SeonDatabase.SnapshotInfo> restore = new FutureTask<>(() -> db.restoreSnapshot("snap"));
        Thread restoring = Thread.ofPlatform().daemon().start(restore);
        while (!restore.isDone() && restoring.getState() != Thread.State.TIMED_WAITING) {
            Thread.onSpinWait();
        }
        return restore;
    }

    private static boolean endsWithin(FutureTask<?> task, long millis) {
        try {
            task.get(millis, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            return true;
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
