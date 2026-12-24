package com.seon.seonsql.engine;

import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLTransactionRollbackException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class MvccConcurrencyTest {
    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<SeonDatabase> opened = new ArrayList<>();
    private final List<String> openedUrls = new ArrayList<>();

    @AfterEach
    void tearDown() throws SQLException {
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        for (String url : openedUrls) {
            TestDb.closeDatabase(url);
        }
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("MVCC readers see the committed pre-image without blocking while a writer inserts, updates, and deletes")
    void nonBlockingSnapshotReads() throws Exception {
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE items (id INT PRIMARY KEY, name VARCHAR(20))");
        autocommit(db, "INSERT INTO items VALUES (1, 'a'), (2, 'b')");

        Transaction writer = db.beginTransaction();
        exec(db, writer, "INSERT INTO items VALUES (3, 'c')");
        exec(db, writer, "UPDATE items SET name = 'a_new' WHERE id = 1");
        exec(db, writer, "DELETE FROM items WHERE id = 2");

        // Concurrent reader sees committed snapshot immediately without blocking
        List<String> readerView = pool.submit(() -> rows(db, "SELECT id, name FROM items ORDER BY id"))
                .get(1, TimeUnit.SECONDS);
        assertEquals(List.of("1:a", "2:b"), readerView);

        // Writer sees its own uncommitted changes
        assertEquals(List.of("1:a_new", "3:c"),
                toStrings(exec(db, writer, "SELECT id, name FROM items ORDER BY id")));

        // After commit, new readers see the committed changes
        db.commit(writer);
        assertEquals(List.of("1:a_new", "3:c"), rows(db, "SELECT id, name FROM items ORDER BY id"));
        assertEquals(0, db.getLockManager().trackedRowLockCount());
    }

    @Test
    @DisplayName("Two writers updating different rows on the same 4KB page run concurrently without blocking")
    void concurrentWritersDifferentRowsSamePage() throws Exception {
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t VALUES (1, 10), (2, 20)");
        RecordId rid1 = EngineTestSupport.pkRid(db, "t", 1);
        RecordId rid2 = EngineTestSupport.pkRid(db, "t", 2);
        assertEquals(rid1.pageId(), rid2.pageId(), "both rows live on the same data page");

        Transaction t1 = db.beginTransaction();
        Transaction t2 = db.beginTransaction();
        exec(db, t1, "UPDATE t SET v = 11 WHERE id = 1");
        // t2 updates a different row on the exact same page while t1 is still uncommitted
        pool.submit(() -> exec(db, t2, "UPDATE t SET v = 22 WHERE id = 2")).get(1, TimeUnit.SECONDS);

        // Neither sees the other's uncommitted change
        assertEquals(List.of("1:11", "2:20"), toStrings(exec(db, t1, "SELECT id, v FROM t ORDER BY id")));
        assertEquals(List.of("1:10", "2:22"), toStrings(exec(db, t2, "SELECT id, v FROM t ORDER BY id")));

        db.commit(t1);
        db.commit(t2);
        assertEquals(List.of("1:11", "2:22"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(0, db.getLockManager().trackedRowLockCount());
    }

    @Test
    @DisplayName("READ_COMMITTED EvalPlanQual re-evaluates WHERE on the newly committed version and avoids lost updates")
    void readCommittedEvalPlanQual() throws Exception {
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url); Connection c2 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE accounts (id INT PRIMARY KEY, bal INT, status VARCHAR(10))");
                st.executeUpdate("INSERT INTO accounts VALUES (1, 100, 'OPEN'), (2, 100, 'OPEN'), (3, 100, 'OPEN')");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);

            // Case A: concurrent UPDATE still matches WHERE -> applies on top of latest committed value (no lost update)
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("UPDATE accounts SET bal = bal - 10 WHERE id = 1");
            }
            Future<Integer> u2 = pool.submit(() -> {
                try (Statement s2 = c2.createStatement()) {
                    return s2.executeUpdate("UPDATE accounts SET bal = bal - 20 WHERE id = 1 AND bal >= 50");
                }
            });
            Thread.sleep(100);
            c1.commit();
            assertEquals(1, u2.get(5, TimeUnit.SECONDS));
            c2.commit();
            assertEquals(70, queryInt(c1, "SELECT bal FROM accounts WHERE id = 1"));

            // Case B: concurrent UPDATE changes predicate column so WHERE no longer matches -> skips row
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("UPDATE accounts SET status = 'CLOSED' WHERE id = 2");
            }
            Future<Integer> u2Skip = pool.submit(() -> {
                try (Statement s2 = c2.createStatement()) {
                    return s2.executeUpdate("UPDATE accounts SET bal = 999 WHERE id = 2 AND status = 'OPEN'");
                }
            });
            Thread.sleep(100);
            c1.commit();
            assertEquals(0, u2Skip.get(5, TimeUnit.SECONDS));
            c2.commit();
            assertEquals(100, queryInt(c1, "SELECT bal FROM accounts WHERE id = 2"));

            // Case C: concurrent DELETE removes the row -> waiting UPDATE skips it
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("DELETE FROM accounts WHERE id = 3");
            }
            Future<Integer> u2Del = pool.submit(() -> {
                try (Statement s2 = c2.createStatement()) {
                    return s2.executeUpdate("UPDATE accounts SET bal = 555 WHERE id = 3");
                }
            });
            Thread.sleep(100);
            c1.commit();
            assertEquals(0, u2Del.get(5, TimeUnit.SECONDS));
            c2.commit();
            assertEquals(0, queryInt(c1, "SELECT COUNT(*) FROM accounts WHERE id = 3"));
        }
    }

    @Test
    @DisplayName("REPEATABLE_READ freezes the transaction snapshot across commits and fails concurrent updates with 40001")
    void repeatableReadSnapshotAndSerializationFailure() throws Exception {
        String url = uniqueMemUrl();
        try (Connection rr = TestDb.connect(url); Connection writer = TestDb.connect(url)) {
            try (Statement st = writer.createStatement()) {
                st.execute("CREATE TABLE kv (id INT PRIMARY KEY, v INT)");
                st.executeUpdate("INSERT INTO kv VALUES (1, 100), (2, 200)");
            }

            rr.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            rr.setAutoCommit(false);
            assertEquals(100, queryInt(rr, "SELECT v FROM kv WHERE id = 1"));

            // Writer commits an update and an insert after rr took its snapshot
            try (Statement st = writer.createStatement()) {
                st.executeUpdate("UPDATE kv SET v = 150 WHERE id = 1");
                st.executeUpdate("INSERT INTO kv VALUES (3, 300)");
            }

            // rr still sees its frozen snapshot (no non-repeatable read, no phantom)
            assertEquals(100, queryInt(rr, "SELECT v FROM kv WHERE id = 1"));
            assertEquals(2, queryInt(rr, "SELECT COUNT(*) FROM kv"));

            // Updating a row that was NOT modified concurrently succeeds
            try (Statement st = rr.createStatement()) {
                assertEquals(1, st.executeUpdate("UPDATE kv SET v = 250 WHERE id = 2"));
            }

            // Updating the row that WAS concurrently committed throws 40001 SERIALIZATION_FAILURE
            SQLException ex = assertThrows(SQLException.class, () -> {
                try (Statement st = rr.createStatement()) {
                    st.executeUpdate("UPDATE kv SET v = 199 WHERE id = 1");
                }
            });
            assertInstanceOf(SQLTransactionRollbackException.class, ex);
            assertEquals("40001", ex.getSQLState());

            rr.rollback();
            assertEquals(150, queryInt(writer, "SELECT v FROM kv WHERE id = 1"));
            assertEquals(200, queryInt(writer, "SELECT v FROM kv WHERE id = 2"));
        }
    }

    @Test
    @DisplayName("REPEATABLE_READ works identically over TCP remote connections")
    void repeatableReadOverRemoteTcp() throws Exception {
        String base = uniqueMemUrl();
        try (Connection embedded = TestDb.connect(base + ";server=true;serverPort=0;serverPassword=secret-for-tests;serverName=rrdb")) {
            try (Statement st = embedded.createStatement()) {
                st.execute("CREATE TABLE t (id INT PRIMARY KEY, v INT)");
                st.executeUpdate("INSERT INTO t VALUES (1, 10)");
            }
            String tcpUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/rrdb";
            try (Connection remote = DriverManager.getConnection(tcpUrl, "u", "secret-for-tests")) {
                remote.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                assertEquals(Connection.TRANSACTION_REPEATABLE_READ, remote.getTransactionIsolation());
                remote.setAutoCommit(false);
                assertEquals(10, queryInt(remote, "SELECT v FROM t WHERE id = 1"));

                try (Statement st = embedded.createStatement()) {
                    st.executeUpdate("UPDATE t SET v = 20 WHERE id = 1");
                }
                // Remote RR still sees 10
                assertEquals(10, queryInt(remote, "SELECT v FROM t WHERE id = 1"));
                SQLException conflict = assertThrows(SQLException.class, () -> {
                    try (Statement st = remote.createStatement()) {
                        st.executeUpdate("UPDATE t SET v = 30 WHERE id = 1");
                    }
                });
                assertEquals("40001", conflict.getSQLState());
                remote.rollback();
            }
        }
    }

    @Test
    @DisplayName("Concurrent INSERT of the same unique key waits for the first transaction and respects commit vs rollback")
    void concurrentUniqueInsertSerialization() throws Exception {
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url); Connection c2 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE users (id INT PRIMARY KEY, email VARCHAR(50) UNIQUE)");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);

            // Part 1: T1 commits -> T2 fails with 23505
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("INSERT INTO users VALUES (1, 'a@test.com')");
            }
            Future<SQLException> dupFailure = pool.submit(() -> assertThrows(SQLException.class, () -> {
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("INSERT INTO users VALUES (2, 'a@test.com')");
                }
            }));
            Thread.sleep(100);
            c1.commit();
            SQLException dupEx = dupFailure.get(5, TimeUnit.SECONDS);
            assertInstanceOf(SQLIntegrityConstraintViolationException.class, dupEx);
            assertEquals("23505", dupEx.getSQLState());
            c2.rollback();

            // Part 2: T1 rolls back -> T2 succeeds cleanly
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("INSERT INTO users VALUES (3, 'b@test.com')");
            }
            Future<Integer> secondInsert = pool.submit(() -> {
                try (Statement s2 = c2.createStatement()) {
                    return s2.executeUpdate("INSERT INTO users VALUES (4, 'b@test.com')");
                }
            });
            Thread.sleep(100);
            c1.rollback();
            assertEquals(1, secondInsert.get(5, TimeUnit.SECONDS));
            c2.commit();
            assertEquals(4, queryInt(c1, "SELECT id FROM users WHERE email = 'b@test.com'"));
        }
    }

    @Test
    @DisplayName("Child INSERT acquires SHARED row lock on parent row so concurrent parent DELETE cannot leave orphans")
    void foreignKeySharedRowLockPreventsOrphan() throws Exception {
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url); Connection c2 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
                st.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT REFERENCES parent(id))");
                st.executeUpdate("INSERT INTO parent VALUES (1)");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);

            // T1 inserts child referencing parent 1 (takes SHARED row lock on parent 1)
            try (Statement s1 = c1.createStatement()) {
                s1.executeUpdate("INSERT INTO child VALUES (10, 1)");
            }
            CountDownLatch deleteStarted = new CountDownLatch(1);
            Future<SQLException> parentDelete = pool.submit(() -> {
                deleteStarted.countDown();
                return assertThrows(SQLException.class, () -> {
                    try (Statement s2 = c2.createStatement()) {
                        s2.executeUpdate("DELETE FROM parent WHERE id = 1");
                    }
                });
            });
            deleteStarted.await(5, TimeUnit.SECONDS);
            Thread.sleep(120);
            // T2 must still be waiting while T1 holds the shared lock on parent 1
            assertEquals(false, parentDelete.isDone());
            c1.commit();

            SQLException fkError = parentDelete.get(5, TimeUnit.SECONDS);
            assertEquals("23503", fkError.getSQLState());
            c2.rollback();
            assertEquals(1, queryInt(c1, "SELECT COUNT(*) FROM parent WHERE id = 1"));
            assertEquals(1, queryInt(c1, "SELECT COUNT(*) FROM child WHERE pid = 1"));
        }
    }

    @Test
    @DisplayName("MVCC GC reclaims dead slots once no older snapshot is active, keeping page count bounded")
    void mvccGarbageCollectionReclaimsDeadSlots() {
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE gc_test (id INT PRIMARY KEY, payload VARCHAR(200))");
        autocommit(db, "INSERT INTO gc_test VALUES (1, 'v0')");

        // Hold an old RR snapshot: versions created after it cannot be GC'd yet
        Transaction rrReader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        assertEquals(List.of("v0"), toStrings(exec(db, rrReader, "SELECT payload FROM gc_test WHERE id = 1")));

        String pad = "x".repeat(120);
        for (int i = 1; i <= 40; i++) {
            autocommit(db, "UPDATE gc_test SET payload = 'v" + i + "_" + pad + "' WHERE id = 1");
        }
        // Snapshot still sees v0
        assertEquals(List.of("v0"), toStrings(exec(db, rrReader, "SELECT payload FROM gc_test WHERE id = 1")));
        db.commit(rrReader);

        // Now trigger GC and do 200 more updates; slots are reclaimed so page count stays tiny
        db.runMvccGc();
        int pagesAfterFirstGc = db.getCatalog().getTable("gc_test").getPageIds().size();
        for (int i = 41; i <= 240; i++) {
            autocommit(db, "UPDATE gc_test SET payload = 'v" + i + "_" + pad + "' WHERE id = 1");
        }
        db.runMvccGc();
        int pagesAfterMoreUpdates = db.getCatalog().getTable("gc_test").getPageIds().size();

        assertEquals(List.of("v240_" + pad), rows(db, "SELECT payload FROM gc_test WHERE id = 1"));
        assertTrue(pagesAfterMoreUpdates <= pagesAfterFirstGc + 1,
                "Expected GC to reuse slots; pages grew from " + pagesAfterFirstGc + " to " + pagesAfterMoreUpdates);
        assertEquals(0, db.getLockManager().trackedRowLockCount());
    }

    @Test
    @DisplayName("Concurrent writers on the same page recover cleanly after crash: committed rows stay, uncommitted rows vanish")
    void concurrentSamePageCrashRecovery() {
        SeonDatabase db = open(dir.resolve("crash_same_page"), 5000, 8);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(150))");
        autocommit(db, "INSERT INTO t VALUES (1, 'init1'), (2, 'init2'), (3, 'init3')");
        RecordId r1 = EngineTestSupport.pkRid(db, "t", 1);
        RecordId r2 = EngineTestSupport.pkRid(db, "t", 2);
        assertEquals(r1.pageId(), r2.pageId());

        Transaction t1 = db.beginTransaction();
        Transaction t2 = db.beginTransaction();
        exec(db, t1, "UPDATE t SET v = 'committed1' WHERE id = 1");
        exec(db, t1, "INSERT INTO t VALUES (4, 'committed4')");
        exec(db, t2, "UPDATE t SET v = 'uncommitted2' WHERE id = 2");
        exec(db, t2, "DELETE FROM t WHERE id = 3");
        exec(db, t2, "INSERT INTO t VALUES (5, 'uncommitted5')");

        // Commit t1 while t2 remains uncommitted; push extra rows in t2 to force dirty page evictions in the 8-frame pool
        db.commit(t1);
        String wide = "w".repeat(120);
        for (int i = 100; i < 250; i++) {
            exec(db, t2, "INSERT INTO t VALUES (" + i + ", '" + wide + "')");
        }

        // Crash before t2 commits or rolls back
        db.simulateCrashForTest();
        SeonDatabase reopened = open(dir.resolve("crash_same_page"), 5000, 8);

        assertEquals(
                List.of("1:committed1", "2:init2", "3:init3", "4:committed4"),
                rows(reopened, "SELECT id, v FROM t ORDER BY id")
        );
        // Verify PK index lookups agree with the heap
        assertEquals(List.of("committed1"), rows(reopened, "SELECT v FROM t WHERE id = 1"));
        assertEquals(List.of("init2"), rows(reopened, "SELECT v FROM t WHERE id = 2"));
        assertEquals(List.of("init3"), rows(reopened, "SELECT v FROM t WHERE id = 3"));
        assertEquals(List.of("committed4"), rows(reopened, "SELECT v FROM t WHERE id = 4"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id = 5"));
    }

    @Test
    @DisplayName("Statement rollback logs compensating WAL records so rolled-back rows never reappear after commit + crash")
    void statementRollbackWithCompensatingWalSurvivesCrash() {
        SeonDatabase db = open(dir.resolve("stmt_comp_wal"), 5000, 16);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(20))");
        autocommit(db, "INSERT INTO t VALUES (1, 'base')");

        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t VALUES (2, 'kept')");
        // Multi-row statement fails on duplicate id=1 after inserting id=99; id=99 must be rolled back + compensated in WAL
        assertThrows(RuntimeException.class, () -> exec(db, tx, "INSERT INTO t VALUES (99, 'ghost'), (1, 'dup')"));
        exec(db, tx, "INSERT INTO t VALUES (3, 'also_kept')");
        db.commit(tx);

        db.simulateCrashForTest();
        SeonDatabase reopened = open(dir.resolve("stmt_comp_wal"), 5000, 16);
        assertEquals(List.of("1:base", "2:kept", "3:also_kept"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("Transactions that only read are not kept as committed, and a commit drops those that every snapshot sees")
    void readersAreNotKeptAsCommitted() {
        // given
        SeonDatabase db = open(null, 5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        Transaction oldReader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, oldReader, "SELECT v FROM t");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        int beforeReads = db.getTransactionManager().trackedCommitCount();

        // when
        for (int i = 0; i < 50; i++) {
            assertEquals(List.of("10"), rows(db, "SELECT v FROM t WHERE id = 1"));
        }
        int afterReads = db.getTransactionManager().trackedCommitCount();
        autocommit(db, "UPDATE t SET v = 11 WHERE id = 1");
        int afterWrite = db.getTransactionManager().trackedCommitCount();
        List<String> seenByOldReader = toStrings(exec(db, oldReader, "SELECT v FROM t"));
        db.commit(oldReader);
        autocommit(db, "UPDATE t SET v = 12 WHERE id = 1");

        // then
        assertEquals(beforeReads, afterReads);
        assertEquals(beforeReads + 1, afterWrite);
        assertEquals(List.of(), seenByOldReader);
        assertEquals(0, db.getTransactionManager().trackedCommitCount());
        assertEquals(List.of("12"), rows(db, "SELECT v FROM t"));
    }

    private SeonDatabase open(Path basePath, long lockTimeoutMs) {
        return open(basePath, lockTimeoutMs, 64);
    }

    private SeonDatabase open(Path basePath, long lockTimeoutMs, int poolSize) {
        System.setProperty("seonsql.lockTimeoutMs", Long.toString(lockTimeoutMs));
        SeonDatabase db = new SeonDatabase("mvcc-" + UUID.randomUUID(), basePath, poolSize);
        opened.add(db);
        return db;
    }

    private String uniqueMemUrl() {
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);
        return url;
    }

    private static int queryInt(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getInt(1);
        }
    }

    private static List<String> toStrings(QueryResult result) {
        List<String> out = new ArrayList<>();
        for (var row : result.getRows()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < row.length; i++) {
                if (i > 0) {
                    sb.append(':');
                }
                sb.append(row[i].isNull() ? "NULL" : row[i].asString());
            }
            out.add(sb.toString());
        }
        return out;
    }
}
