package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.tx.VersionStoreProbe;
import com.seon.seonsql.type.Value;
import com.seon.seonsql.wal.WalManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionCleanupTest {
    private static final List<String> TABLES = List.of("t0", "t1");
    private static final Set<SqlState> CONFLICTS = Set.of(SqlState.UNIQUE_VIOLATION, SqlState.LOCK_TIMEOUT,
            SqlState.DEADLOCK_DETECTED, SqlState.SERIALIZATION_FAILURE);

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    /** Shared by the running statements, exclusive while all versions are looked at. */
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();
    private final AtomicBoolean isDone = new AtomicBoolean();
    /** Set while DDL waits for the running writers, which would hardly ever all be gone otherwise. */
    private final AtomicBoolean isDdlDue = new AtomicBoolean();
    private final AtomicInteger commits = new AtomicInteger();
    private final AtomicInteger ddlCommits = new AtomicInteger();
    private final AtomicInteger repeatedReads = new AtomicInteger();

    @AfterEach
    void tearDown() {
        System.clearProperty("seonsql.lockTimeoutMs");
        isDone.set(true);
        pool.shutdownNow();
        opened.forEach(SeonDatabase::close);
    }

    @ParameterizedTest
    @ValueSource(ints = {26, 27, 28})
    @DisplayName("No version is forgotten while writers, rollbacks, old snapshots and DDL mix, and none is left in the end")
    void everyVersionGoes(int seed) throws Exception {
        // given
        SeonDatabase db = open(40);
        for (String table : TABLES) {
            autocommit(db, "CREATE TABLE " + table + " (id INT PRIMARY KEY, n INT, v VARCHAR(20000))");
            autocommit(db, "CREATE INDEX ix_" + table + " ON " + table + " (n)");
            for (int id = 0; id < 100; id++) {
                autocommit(db, "INSERT INTO " + table + " (id, n, v) VALUES (" + id + ", " + id % 10 + ", 'v')");
            }
        }

        // when
        List<Future<?>> users = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Random random = new Random(100L * seed + i);
            users.add(pool.submit(() -> write(db, random)));
        }
        for (int i = 4; i < 6; i++) {
            Random random = new Random(100L * seed + i);
            users.add(pool.submit(() -> readRepeatedly(db, random)));
        }
        users.add(pool.submit(() -> changeSchema(db, new Random(100L * seed + 6))));
        int checks = 0;
        int versions = 0;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < end && users.stream().noneMatch(Future::isDone)) {
            if (gate.writeLock().tryLock(10, TimeUnit.MILLISECONDS)) {
                try {
                    versions += VersionStoreProbe.assertNoneForgotten(db.getVersionStore(), db.getTransactionManager(), TABLES);
                    checks++;
                } finally {
                    gate.writeLock().unlock();
                }
            }
            Thread.sleep(5);
        }
        isDone.set(true);
        for (Future<?> user : users) {
            user.get(30, TimeUnit.SECONDS);
        }

        // then
        assertTrue(checks > 10 && versions > 100 && commits.get() > 100 && ddlCommits.get() > 2 && repeatedReads.get() > 10,
                "precondition: " + checks + " " + versions + " " + commits + " " + ddlCommits + " " + repeatedReads);
        db.runMvccGc();
        assertEquals(0, VersionStoreProbe.countPending(db.getVersionStore()));
        List<List<String>> expected = new ArrayList<>();
        for (String table : TABLES) {
            assertEquals(List.of(), db.getVersionStore().findVersionedRows(table));
            assertTrue(db.getVersionStore().hasNoVersions(table));
            List<String> rows = rows(db, "SELECT id, n, v FROM " + table + " ORDER BY id");
            // counted by the entries of an index, as no row has a version
            assertEquals(List.of(String.valueOf(rows.size())), rows(db, "SELECT COUNT(*) FROM " + table));
            expected.add(rows);
        }
        db.checkpoint();
        assertEquals(0, countWalRecords());
        db.simulateCrashForTest();
        SeonDatabase reopened = open(300);
        for (int i = 0; i < TABLES.size(); i++) {
            assertEquals(expected.get(i), rows(reopened, "SELECT id, n, v FROM " + TABLES.get(i) + " ORDER BY id"));
        }
    }

    @Test
    @DisplayName("What an old snapshot has kept goes with the next commit after it, the WAL too, and no deleted row comes back")
    void closedSnapshotLetsEverythingGo() throws Exception {
        // given
        SeonDatabase db = open(5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        for (int id = 0; id < 50; id++) {
            autocommit(db, "INSERT INTO t (id, v) VALUES (" + id + ", 0)");
        }
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        for (int i = 0; i < 3000; i++) {
            autocommit(db, "UPDATE t SET v = v + 1 WHERE id = " + i % 50);
        }
        autocommit(db, "DELETE FROM t WHERE id >= 10");
        assertTrue(VersionStoreProbe.countPending(db.getVersionStore()) > 6000);
        assertEquals("50:0", valuesOf(exec(db, reader, "SELECT COUNT(id), MAX(v) FROM t")).get(0));

        // when
        db.commit(reader);
        autocommit(db, "UPDATE t SET v = 7 WHERE id = 0");

        // then
        assertEquals(0, VersionStoreProbe.countPending(db.getVersionStore()));
        assertTrue(db.getVersionStore().hasNoVersions("t"));
        assertEquals(0, countWalRecords());
        db.simulateCrashForTest();
        assertEquals(List.of("10:60"), rows(open(5000), "SELECT COUNT(id), MAX(v) FROM t"));
    }

    @Test
    @DisplayName("A failed statement that deleted a new row and an older one of its transaction leaves only the older one")
    void failedStatementOnOwnRows() {
        // given
        SeonDatabase db = open(5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        TableMetadata meta = db.getCatalog().getTable("t");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (1, 10)");

        // when
        db.beginStatement(tx);
        RecordId added = db.insertRow(tx, meta, new Value[] {Value.ofInt(2), Value.ofInt(20)});
        db.deleteRow(tx, meta, added, db.getTableHeap("t").read(added));
        RecordId older = EngineTestSupport.pkRid(db, "t", 1);
        db.deleteRow(tx, meta, older, db.getTableHeap("t").read(older));
        db.endStatement(tx, false);

        // then
        assertEquals(List.of("1:10"), valuesOf(exec(db, tx, "SELECT id, v FROM t")));
        db.commit(tx);
        assertEquals(List.of("1:10"), rows(db, "SELECT id, v FROM t"));
        db.runMvccGc();
        assertEquals(0, VersionStoreProbe.countPending(db.getVersionStore()));
        assertTrue(db.getVersionStore().hasNoVersions("t"));
        db.simulateCrashForTest();
        assertEquals(List.of("1:10"), rows(open(5000), "SELECT id, v FROM t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALTER TABLE t ADD COLUMN w VARCHAR(3000) DEFAULT 'wwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwwww'", "ALTER TABLE t DROP COLUMN v",
            "ALTER TABLE t ADD COLUMN w INT", "CREATE UNIQUE INDEX ux ON t (n)"})
    @DisplayName("A deleted row that the transaction of a DDL has locked itself does not come back through it, committed or not")
    void deletedRowLockedByDdlStaysDeleted(String ddl) {
        for (boolean isCommitted : new boolean[] {false, true}) {
            // given
            SeonDatabase db = open(5000);
            autocommit(db, "DROP TABLE IF EXISTS t");
            autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, v VARCHAR(100))");
            for (int id = 0; id < 200; id++) {
                autocommit(db, "INSERT INTO t (id, n, v) VALUES (" + id + ", " + id + ", 'v" + id + "')");
            }
            RecordId deleted = EngineTestSupport.pkRid(db, "t", 7);
            Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
            exec(db, reader, "SELECT id FROM t");
            autocommit(db, "UPDATE t SET v = 'new' WHERE id = 7");
            Transaction tx = db.beginTransaction();
            db.acquireRowLock(tx, "t", deleted, RowLockMode.SHARED);
            db.commit(reader);

            // when
            exec(db, tx, ddl);
            assertEquals(List.of("200:19900"), valuesOf(exec(db, tx, "SELECT COUNT(id), SUM(id) FROM t")));
            if (isCommitted) {
                db.commit(tx);
            } else {
                db.rollback(tx);
            }

            // then
            assertEquals(List.of("200:19900"), rows(db, "SELECT COUNT(id), SUM(id) FROM t"));
            assertEquals(List.of("7:7"), rows(db, "SELECT id, n FROM t WHERE id = 7"));
            db.runMvccGc();
            assertTrue(db.getVersionStore().hasNoVersions("t"));
            assertEquals(200, db.getIndexesForTable("t").get("__pk").size());
            db.simulateCrashForTest();
            assertEquals(List.of("200:19900"), rows(open(5000), "SELECT COUNT(id), SUM(id) FROM t"));
            opened.forEach(SeonDatabase::close);
        }
    }

    private void write(SeonDatabase db, Random random) {
        while (!isDone.get()) {
            if (isDdlDue.get()) {
                sleep(1);
                continue;
            }
            Transaction tx = db.beginTransaction(random.nextInt(3) == 0
                    ? Connection.TRANSACTION_REPEATABLE_READ : Connection.TRANSACTION_READ_COMMITTED);
            boolean isKept = random.nextInt(3) > 0;
            for (int left = 1 + random.nextInt(6); left > 0; left--) {
                gate.readLock().lock();
                try {
                    exec(db, tx, randomChange(random));
                } catch (SeonSqlException e) {
                    assertTrue(CONFLICTS.contains(e.getSqlState()), e::toString);
                    if (e.getSqlState() != SqlState.UNIQUE_VIOLATION) {
                        isKept = false;
                        break;
                    }
                } finally {
                    gate.readLock().unlock();
                }
            }
            gate.readLock().lock();
            try {
                end(db, tx, isKept, commits);
            } finally {
                gate.readLock().unlock();
            }
        }
    }

    private static String randomChange(Random random) {
        String table = TABLES.get(random.nextInt(TABLES.size()));
        int id = random.nextInt(150);
        String value = "'" + "x".repeat(random.nextInt(20) == 0 ? 9000 : random.nextInt(300)) + "'";
        return switch (random.nextInt(8)) {
            case 0, 1 -> "INSERT INTO " + table + " (id, n, v) VALUES (" + id + ", " + id % 10 + ", " + value + ")";
            case 2 -> "INSERT INTO " + table + " (id, n, v) VALUES (" + (1000 + id) + ", 1, " + value + "), ("
                    + (2000 + id) + ", 2, " + value + "), (" + id + ", 3, 'w')";
            case 3, 4 -> "UPDATE " + table + " SET n = n + 1, v = " + value + " WHERE id = " + id;
            case 5 -> "UPDATE " + table + " SET v = " + value + " WHERE n = " + random.nextInt(12);
            case 6 -> "DELETE FROM " + table + " WHERE id = " + id;
            default -> "DELETE FROM " + table + " WHERE id >= " + (1000 + random.nextInt(1100));
        };
    }

    private void readRepeatedly(SeonDatabase db, Random random) {
        while (!isDone.get()) {
            String table = TABLES.get(random.nextInt(TABLES.size()));
            Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
            List<String> first = null;
            for (int left = 2 + random.nextInt(8); left > 0; left--) {
                gate.readLock().lock();
                try {
                    List<String> seen = valuesOf(exec(db, tx, "SELECT id, n, v FROM " + table + " ORDER BY id"));
                    if (first == null) {
                        first = seen;
                    }
                    assertEquals(first, seen);
                    if (!first.isEmpty()) {
                        String row = first.get(random.nextInt(first.size()));
                        assertEquals(List.of(row), valuesOf(exec(db, tx,
                                "SELECT id, n, v FROM " + table + " WHERE id = " + row.substring(0, row.indexOf(':')))));
                    }
                    repeatedReads.incrementAndGet();
                } catch (SeonSqlException e) {
                    assertEquals(SqlState.LOCK_TIMEOUT, e.getSqlState(), e::toString);
                } finally {
                    gate.readLock().unlock();
                }
                sleep(random.nextInt(30));
            }
            db.commit(tx);
        }
    }

    private void changeSchema(SeonDatabase db, Random random) {
        while (!isDone.get()) {
            isDdlDue.set(true);
            sleep(50);
            // the versions of a rewritten table are handed over when its transaction commits, not before
            gate.readLock().lock();
            try {
                Transaction tx = db.beginTransaction();
                boolean isKept = random.nextInt(3) > 0;
                try {
                    if (random.nextBoolean()) {
                        exec(db, tx, "DELETE FROM t1 WHERE id = " + random.nextInt(150));
                        exec(db, tx, "UPDATE t0 SET n = n + 1 WHERE id = " + random.nextInt(150));
                    }
                    if (random.nextInt(3) == 0) {
                        exec(db, tx, "CREATE TABLE x (id INT PRIMARY KEY)");
                        exec(db, tx, "INSERT INTO x (id) VALUES (1), (2)");
                        exec(db, tx, "DROP TABLE x");
                    } else if (db.getCatalog().getTable("t1").getColumns().size() == 3) {
                        exec(db, tx, "ALTER TABLE t1 ADD COLUMN c VARCHAR(200) DEFAULT '" + "c".repeat(random.nextInt(200)) + "'");
                    } else {
                        exec(db, tx, "ALTER TABLE t1 DROP COLUMN c");
                    }
                    exec(db, tx, "UPDATE t1 SET n = n + 1 WHERE id < " + random.nextInt(50));
                    exec(db, tx, "INSERT INTO t1 (id, n, v) VALUES (3000, 1, 'a'), (" + random.nextInt(150) + ", 1, 'b')");
                    exec(db, tx, "DELETE FROM t1 WHERE id = 3000");
                } catch (SeonSqlException e) {
                    assertTrue(CONFLICTS.contains(e.getSqlState()), e::toString);
                    isKept &= e.getSqlState() == SqlState.UNIQUE_VIOLATION;
                }
                end(db, tx, isKept, ddlCommits);
            } finally {
                isDdlDue.set(false);
                gate.readLock().unlock();
            }
            sleep(random.nextInt(150));
        }
    }

    private static void end(SeonDatabase db, Transaction tx, boolean isKept, AtomicInteger commits) {
        if (isKept) {
            db.commit(tx);
            commits.incrementAndGet();
        } else {
            db.rollback(tx);
        }
    }

    private static List<String> valuesOf(QueryResult result) {
        List<String> out = new ArrayList<>();
        for (Value[] row : result.getRows()) {
            List<String> values = new ArrayList<>();
            for (Value value : row) {
                values.add(value.asString());
            }
            out.add(String.join(":", values));
        }
        return out;
    }

    private static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private long countWalRecords() throws Exception {
        Path copy = dir.resolve("copy.wal");
        Files.copy(dir.resolve("db.wal"), copy);
        try (WalManager wal = new WalManager(copy)) {
            return wal.readRecordsSinceLastCheckpoint().size();
        }
    }

    private SeonDatabase open(long lockTimeoutMs) {
        System.setProperty("seonsql.lockTimeoutMs", Long.toString(lockTimeoutMs));
        SeonDatabase db = new SeonDatabase("cleanup-" + UUID.randomUUID(), dir.resolve("db"), 64);
        opened.add(db);
        return db;
    }
}
