package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class RowLockAndDeadlockTest {
    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<String> openedUrls = new ArrayList<>();

    @AfterEach
    void tearDown() throws SQLException {
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        for (String url : openedUrls) {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("2-way deadlock is detected immediately with 40P01 instead of waiting for lockTimeoutMs")
    void twoWayDeadlockDetectedImmediately() throws Exception {
        System.setProperty("seonsql.lockTimeoutMs", "10000");
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url); Connection c2 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE acc (id INT PRIMARY KEY, bal INT)");
                st.executeUpdate("INSERT INTO acc VALUES (1, 100), (2, 100)");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);

            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                s1.executeUpdate("UPDATE acc SET bal = 110 WHERE id = 1");
                s2.executeUpdate("UPDATE acc SET bal = 220 WHERE id = 2");
            }

            long start = System.nanoTime();
            Future<SQLException> f1 = pool.submit(() -> {
                try (Statement s1 = c1.createStatement()) {
                    s1.executeUpdate("UPDATE acc SET bal = 111 WHERE id = 2");
                    c1.commit();
                    return null;
                } catch (SQLException e) {
                    try {
                        c1.rollback();
                    } catch (SQLException ignored) {
                    }
                    return e;
                }
            });
            // Give f1 a moment to enqueue its wait on row 2
            Thread.sleep(80);
            Future<SQLException> f2 = pool.submit(() -> {
                try (Statement s2 = c2.createStatement()) {
                    s2.executeUpdate("UPDATE acc SET bal = 222 WHERE id = 1");
                    c2.commit();
                    return null;
                } catch (SQLException e) {
                    try {
                        c2.rollback();
                    } catch (SQLException ignored) {
                    }
                    return e;
                }
            });

            SQLException e1 = f1.get(5, TimeUnit.SECONDS);
            SQLException e2 = f2.get(5, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(elapsedMs < 3000, "Deadlock should be detected immediately, took " + elapsedMs + " ms");
            SQLException victim = e1 != null ? e1 : e2;
            SQLException survivor = e1 != null ? e2 : e1;
            assertNull(survivor, "The surviving transaction must commit cleanly");
            assertInstanceOf(SQLTransactionRollbackException.class, victim);
            assertEquals("40P01", victim.getSQLState());
            assertEquals(0, c1.unwrap(SeonConnection.class).getDatabase().getLockManager().trackedRowLockCount());
        }
    }

    @Test
    @DisplayName("3-way deadlock cycle (T1 -> T2 -> T3 -> T1) is detected immediately with 40P01")
    void threeWayDeadlockDetectedImmediately() throws Exception {
        System.setProperty("seonsql.lockTimeoutMs", "10000");
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url);
             Connection c2 = TestDb.connect(url);
             Connection c3 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE r (id INT PRIMARY KEY, v INT)");
                st.executeUpdate("INSERT INTO r VALUES (1, 0), (2, 0), (3, 0)");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);
            c3.setAutoCommit(false);
            try (Statement s1 = c1.createStatement();
                 Statement s2 = c2.createStatement();
                 Statement s3 = c3.createStatement()) {
                s1.executeUpdate("UPDATE r SET v = 1 WHERE id = 1");
                s2.executeUpdate("UPDATE r SET v = 2 WHERE id = 2");
                s3.executeUpdate("UPDATE r SET v = 3 WHERE id = 3");
            }

            long start = System.nanoTime();
            Future<SQLException> f1 = pool.submit(() -> runUpdateAndCommit(c1, "UPDATE r SET v = 10 WHERE id = 2"));
            Thread.sleep(60);
            Future<SQLException> f2 = pool.submit(() -> runUpdateAndCommit(c2, "UPDATE r SET v = 20 WHERE id = 3"));
            Thread.sleep(60);
            Future<SQLException> f3 = pool.submit(() -> runUpdateAndCommit(c3, "UPDATE r SET v = 30 WHERE id = 1"));

            List<SQLException> errors = new ArrayList<>();
            for (Future<SQLException> f : List.of(f1, f2, f3)) {
                SQLException e = f.get(5, TimeUnit.SECONDS);
                if (e != null) {
                    errors.add(e);
                }
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 3000, "3-way deadlock should resolve immediately, took " + elapsedMs + " ms");
            assertEquals(1, errors.size(), "Exactly one victim should abort to break the 3-way cycle");
            assertEquals("40P01", errors.get(0).getSQLState());
            assertEquals(0, c1.unwrap(SeonConnection.class).getDatabase().getLockManager().trackedRowLockCount());
        }
    }

    @Test
    @DisplayName("Shared-to-exclusive row lock upgrade deadlock (both hold S, both request X) is detected with 40P01")
    void sharedToExclusiveUpgradeDeadlock() throws Exception {
        System.setProperty("seonsql.lockTimeoutMs", "10000");
        String url = uniqueMemUrl();
        try (Connection c1 = TestDb.connect(url); Connection c2 = TestDb.connect(url)) {
            try (Statement st = c1.createStatement()) {
                st.execute("CREATE TABLE p (id INT PRIMARY KEY, v INT)");
                st.execute("CREATE TABLE ch (id INT PRIMARY KEY, pid INT REFERENCES p(id))");
                st.executeUpdate("INSERT INTO p VALUES (1, 0)");
            }
            c1.setAutoCommit(false);
            c2.setAutoCommit(false);

            // Both transactions acquire SHARED row lock on parent id=1 via FK child inserts
            try (Statement s1 = c1.createStatement(); Statement s2 = c2.createStatement()) {
                s1.executeUpdate("INSERT INTO ch VALUES (1, 1)");
                s2.executeUpdate("INSERT INTO ch VALUES (2, 1)");
            }

            long start = System.nanoTime();
            Future<SQLException> f1 = pool.submit(() -> runUpdateAndCommit(c1, "UPDATE p SET v = 1 WHERE id = 1"));
            Thread.sleep(80);
            Future<SQLException> f2 = pool.submit(() -> runUpdateAndCommit(c2, "UPDATE p SET v = 2 WHERE id = 1"));

            SQLException e1 = f1.get(5, TimeUnit.SECONDS);
            SQLException e2 = f2.get(5, TimeUnit.SECONDS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(elapsedMs < 3000, "Upgrade deadlock should be detected immediately, took " + elapsedMs + " ms");
            SQLException victim = e1 != null ? e1 : e2;
            SQLException survivor = e1 != null ? e2 : e1;
            assertNull(survivor);
            assertEquals("40P01", victim.getSQLState());
            assertEquals(0, c1.unwrap(SeonConnection.class).getDatabase().getLockManager().trackedRowLockCount());
        }
    }

    @Test
    @DisplayName("8-thread stress test (4 concurrent readers + 4 concurrent writers) preserves invariant sum with zero leaked locks")
    void multiThreadedBankTransferStressTest() throws Exception {
        String url = uniqueMemUrl();
        int accountCount = 20;
        int initialBalance = 5_000;
        int expectedTotal = accountCount * initialBalance;
        int transfersPerWriter = 80;

        try (Connection setup = TestDb.connect(url); Statement st = setup.createStatement()) {
            st.execute("CREATE TABLE bank (id INT PRIMARY KEY, bal INT)");
            for (int i = 1; i <= accountCount; i++) {
                st.executeUpdate("INSERT INTO bank VALUES (" + i + ", " + initialBalance + ")");
            }
        }

        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicInteger completedTransfers = new AtomicInteger();
        AtomicInteger deadlockRetries = new AtomicInteger();
        AtomicInteger readerChecks = new AtomicInteger();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        CountDownLatch startGate = new CountDownLatch(1);

        List<Future<?>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            final int seed = 100 + w;
            writers.add(pool.submit(() -> {
                Random rng = new Random(seed);
                try (Connection conn = TestDb.connect(url)) {
                    conn.setAutoCommit(false);
                    startGate.await();
                    for (int t = 0; t < transfersPerWriter && firstError.get() == null; t++) {
                        int from = 1 + rng.nextInt(accountCount);
                        int to = 1 + rng.nextInt(accountCount);
                        if (from == to) {
                            to = (to % accountCount) + 1;
                        }
                        int amount = 1 + rng.nextInt(50);
                        boolean done = false;
                        while (!done && firstError.get() == null) {
                            try (Statement s = conn.createStatement()) {
                                s.executeUpdate("UPDATE bank SET bal = bal - " + amount + " WHERE id = " + from);
                                s.executeUpdate("UPDATE bank SET bal = bal + " + amount + " WHERE id = " + to);
                                conn.commit();
                                completedTransfers.incrementAndGet();
                                done = true;
                            } catch (SQLException e) {
                                conn.rollback();
                                if ("40P01".equals(e.getSQLState()) || "40001".equals(e.getSQLState())) {
                                    deadlockRetries.incrementAndGet();
                                } else {
                                    throw e;
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            }));
        }

        List<Future<?>> readers = new ArrayList<>();
        for (int r = 0; r < 4; r++) {
            readers.add(pool.submit(() -> {
                try (Connection conn = TestDb.connect(url); Statement s = conn.createStatement()) {
                    startGate.await();
                    while (!writersDone.get() && firstError.get() == null) {
                        try (ResultSet rs = s.executeQuery("SELECT SUM(bal), COUNT(*) FROM bank")) {
                            assertTrue(rs.next());
                            int sum = rs.getInt(1);
                            int cnt = rs.getInt(2);
                            if (cnt != accountCount || sum != expectedTotal) {
                                throw new AssertionError("Snapshot anomaly! count=" + cnt + ", sum=" + sum);
                            }
                            readerChecks.incrementAndGet();
                        }
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            }));
        }

        startGate.countDown();
        for (Future<?> w : writers) {
            w.get(45, TimeUnit.SECONDS);
        }
        writersDone.set(true);
        for (Future<?> r : readers) {
            r.get(15, TimeUnit.SECONDS);
        }

        if (firstError.get() != null) {
            throw new AssertionError("Stress test failed", firstError.get());
        }
        assertEquals(4 * transfersPerWriter, completedTransfers.get());
        assertTrue(readerChecks.get() > 0, "readers must complete snapshot scans concurrently with writers");

        try (Connection verify = TestDb.connect(url); Statement st = verify.createStatement();
             ResultSet rs = st.executeQuery("SELECT SUM(bal), COUNT(*) FROM bank")) {
            assertTrue(rs.next());
            assertEquals(expectedTotal, rs.getInt(1));
            assertEquals(accountCount, rs.getInt(2));
            assertEquals(0, verify.unwrap(SeonConnection.class).getDatabase().getLockManager().trackedRowLockCount());
        }
    }

    @Test
    @DisplayName("File-backed multi-threaded stress test with WAL group commit survives close and reopen intact")
    void fileBackedWalGroupCommitStressTest() throws Exception {
        String url = TestDb.fileUrl(dir, "wal_group_stress");
        openedUrls.add(url);
        int accountCount = 16;
        int initialBalance = 1_000;
        int expectedTotal = accountCount * initialBalance;
        int transfersPerWriter = 50;

        try (Connection setup = TestDb.connect(url); Statement st = setup.createStatement()) {
            st.execute("CREATE TABLE acc (id INT PRIMARY KEY, bal INT)");
            for (int i = 1; i <= accountCount; i++) {
                st.executeUpdate("INSERT INTO acc VALUES (" + i + ", " + initialBalance + ")");
            }
        }

        AtomicBoolean writersDone = new AtomicBoolean(false);
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        CountDownLatch startGate = new CountDownLatch(1);

        List<Future<?>> writers = new ArrayList<>();
        for (int w = 0; w < 4; w++) {
            final int seed = 700 + w;
            writers.add(pool.submit(() -> {
                Random rng = new Random(seed);
                try (Connection conn = TestDb.connect(url)) {
                    conn.setAutoCommit(false);
                    startGate.await();
                    for (int t = 0; t < transfersPerWriter && firstError.get() == null; t++) {
                        int from = 1 + rng.nextInt(accountCount);
                        int to = 1 + rng.nextInt(accountCount);
                        if (from == to) {
                            to = (to % accountCount) + 1;
                        }
                        int amount = 1 + rng.nextInt(25);
                        boolean done = false;
                        while (!done && firstError.get() == null) {
                            try (Statement s = conn.createStatement()) {
                                s.executeUpdate("UPDATE acc SET bal = bal - " + amount + " WHERE id = " + from);
                                s.executeUpdate("UPDATE acc SET bal = bal + " + amount + " WHERE id = " + to);
                                conn.commit();
                                done = true;
                            } catch (SQLException e) {
                                conn.rollback();
                                if (!"40P01".equals(e.getSQLState()) && !"40001".equals(e.getSQLState())) {
                                    throw e;
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            }));
        }

        List<Future<?>> readers = new ArrayList<>();
        for (int r = 0; r < 2; r++) {
            readers.add(pool.submit(() -> {
                try (Connection conn = TestDb.connect(url); Statement s = conn.createStatement()) {
                    startGate.await();
                    while (!writersDone.get() && firstError.get() == null) {
                        try (ResultSet rs = s.executeQuery("SELECT SUM(bal), COUNT(*) FROM acc")) {
                            assertTrue(rs.next());
                            if (rs.getInt(2) != accountCount || rs.getInt(1) != expectedTotal) {
                                throw new AssertionError("File DB snapshot anomaly! count=" + rs.getInt(2) + ", sum=" + rs.getInt(1));
                            }
                        }
                    }
                } catch (Throwable t) {
                    firstError.compareAndSet(null, t);
                }
            }));
        }

        startGate.countDown();
        for (Future<?> w : writers) {
            w.get(45, TimeUnit.SECONDS);
        }
        writersDone.set(true);
        for (Future<?> r : readers) {
            r.get(15, TimeUnit.SECONDS);
        }
        if (firstError.get() != null) {
            throw new AssertionError("File stress test failed", firstError.get());
        }

        // Close and reopen from disk to verify WAL + checkpoint durability
        TestDb.closeDatabase(url);
        try (Connection reopened = TestDb.connect(url); Statement st = reopened.createStatement();
             ResultSet rs = st.executeQuery("SELECT SUM(bal), COUNT(*) FROM acc")) {
            assertTrue(rs.next());
            assertEquals(expectedTotal, rs.getInt(1));
            assertEquals(accountCount, rs.getInt(2));
        }
    }

    private static SQLException runUpdateAndCommit(Connection conn, String sql) {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate(sql);
            conn.commit();
            return null;
        } catch (SQLException e) {
            try {
                conn.rollback();
            } catch (SQLException ignored) {
            }
            return e;
        }
    }

    private String uniqueMemUrl() {
        String url = TestDb.uniqueMemUrl();
        openedUrls.add(url);
        return url;
    }
}
