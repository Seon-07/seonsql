package com.seon.seonsql.jdbc;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class StatementLimitTest {
    /** Pairs 100 million rows and keeps none, which takes far longer than the limits below. */
    private static final String LONG_JOIN = "SELECT COUNT(*) FROM big a JOIN big b ON a.v + b.v < 0";
    private static final String LONG_SCAN =
            "SELECT COUNT(*) FROM big a WHERE (SELECT COUNT(*) FROM big b WHERE a.v + b.v < 0) > 0";

    private final String url = TestDb.uniqueMemUrl();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private Connection connection;
    private Connection other;

    @BeforeEach
    void setUp() throws SQLException {
        connection = TestDb.connect(url);
        other = TestDb.connect(url);
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE t (id BIGINT PRIMARY KEY, v INT DEFAULT 0)");
            st.execute("CREATE TABLE big (v INT)");
            for (int from = 0; from < 10_000; from += 1_000) {
                st.execute("INSERT INTO big VALUES " + IntStream.range(from, from + 1_000)
                        .mapToObj(v -> "(" + v + ")").collect(Collectors.joining(", ")));
            }
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        pool.shutdownNow();
        other.close();
        connection.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("Past setQueryTimeout a join, a scan and a sorted query end with 57014 as SQLTimeoutException")
    void timeout() throws SQLException {
        try (Statement st = connection.createStatement()) {
            for (String sql : List.of(LONG_JOIN, LONG_SCAN, LONG_SCAN.replace("COUNT(*) FROM big a", "a.v FROM big a") + " ORDER BY a.v")) {
                // given
                st.setQueryTimeout(1);

                // when
                SQLException stopped = assertThrows(SQLException.class, () -> st.executeQuery(sql), sql);

                // then
                assertEquals("57014", stopped.getSQLState(), sql);
                assertInstanceOf(SQLTimeoutException.class, stopped);
                st.setQueryTimeout(0);
                assertEquals(List.of(1L), longs(st, "SELECT 1"));
            }
        }
    }

    @Test
    @DisplayName("The time limit ends a LEFT JOIN whose rows find no partner")
    void timeoutWithoutPairs() throws SQLException {
        try (Statement st = connection.createStatement()) {
            // given
            st.execute("CREATE TABLE none (v INT, s VARCHAR(10))");
            st.setQueryTimeout(1);
            // each row takes the LIKE about two million steps
            String where = " WHERE COALESCE(n.s, '" + "a".repeat(3_000) + "') LIKE '%" + "a".repeat(1_000) + "b%'";
            for (String on : List.of("n.v = a.v", "n.v < a.v")) {
                // when
                SQLException stopped = assertThrows(SQLException.class,
                        () -> st.executeQuery("SELECT a.v FROM big a LEFT JOIN none n ON " + on + where), on);

                // then
                assertEquals("57014", stopped.getSQLState(), on);
            }
        }
    }

    @Test
    @DisplayName("The time limit ends the search for duplicates of DISTINCT")
    void timeoutInDistinct() throws SQLException {
        try (Statement st = connection.createStatement()) {
            // given
            st.execute("CREATE TABLE same_hash (v BIGINT)");
            for (int from = 1; from <= 40_000; from += 1_000) {
                // both halves of the number are equal, which gives every value the same hash code
                st.execute("INSERT INTO same_hash VALUES " + LongStream.range(from, from + 1_000)
                        .mapToObj(v -> "(" + (v << 32 | v) + ")").collect(Collectors.joining(", ")));
            }
            st.setQueryTimeout(1);

            // when
            SQLException stopped = assertThrows(SQLException.class, () -> st.executeQuery("SELECT DISTINCT v FROM same_hash"));

            // then
            assertEquals("57014", stopped.getSQLState());
        }
    }

    @Test
    @DisplayName("A stopped statement is undone alone and its transaction goes on")
    void timeoutKeepsTransaction() throws SQLException {
        // given
        connection.setAutoCommit(false);
        try (Statement st = connection.createStatement(); Statement reader = other.createStatement()) {
            st.executeUpdate("INSERT INTO t (id) VALUES (1)");
            st.setQueryTimeout(1);

            // when
            SQLException stopped = assertThrows(SQLException.class,
                    () -> st.executeUpdate("INSERT INTO t (id) VALUES (2), ((" + LONG_JOIN + "))"));

            // then
            assertEquals("57014", stopped.getSQLState());
            assertEquals(List.of(1L), longs(st, "SELECT id FROM t ORDER BY id"));
            st.executeUpdate("INSERT INTO t (id) VALUES (2)");
            connection.commit();
            assertEquals(List.of(1L, 2L), longs(reader, "SELECT id FROM t ORDER BY id"));
        }
    }

    @Test
    @DisplayName("In autocommit a stopped statement rolls its transaction back and leaves no lock")
    void timeoutInAutoCommit() throws SQLException {
        try (Statement st = connection.createStatement(); Statement writer = other.createStatement()) {
            // given
            st.setQueryTimeout(1);

            // when
            SQLException stopped = assertThrows(SQLException.class,
                    () -> st.executeUpdate("INSERT INTO t (id) VALUES (2), ((" + LONG_JOIN + "))"));

            // then
            assertEquals("57014", stopped.getSQLState());
            assertEquals(0, connection.unwrap(SeonConnection.class).getDatabase().getLockManager().trackedRowLockCount());
            assertEquals(1, writer.executeUpdate("INSERT INTO t (id) VALUES (2)"));
        }
    }

    @Test
    @DisplayName("cancel() from another thread stops a running PreparedStatement with 57014")
    void cancel() throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(LONG_JOIN + " AND a.v >= ?")) {
            // given
            ps.setInt(1, 0);
            Future<SQLException> running = pool.submit(() -> assertThrows(SQLException.class, ps::executeQuery));

            // when
            cancelUntilDone(ps, running);

            // then
            assertEquals("57014", running.get().getSQLState());
        }
    }

    @Test
    @DisplayName("cancel() without a running statement does nothing to the next one")
    void cancelWhileIdle() throws SQLException {
        try (Statement st = connection.createStatement()) {
            // given
            st.cancel();

            // when
            List<Long> first = longs(st, "SELECT COUNT(*) FROM big");
            st.cancel();
            List<Long> second = longs(st, "SELECT COUNT(*) FROM big");

            // then
            assertEquals(List.of(10_000L), first);
            assertEquals(List.of(10_000L), second);
        }
    }

    @Test
    @DisplayName("The time limit of a batch covers all entries: the rest does not run once it has passed")
    void batchTimeout() throws SQLException {
        try (Statement st = connection.createStatement()) {
            // given
            st.addBatch("INSERT INTO t (id) VALUES (1)");
            st.addBatch("INSERT INTO t (id) VALUES ((" + LONG_JOIN + "))");
            st.addBatch("INSERT INTO t (id) VALUES (3)");
            st.setQueryTimeout(1);

            // when
            BatchUpdateException stopped = assertThrows(BatchUpdateException.class, st::executeBatch);

            // then
            assertEquals("57014", stopped.getSQLState());
            assertInstanceOf(SQLTimeoutException.class, stopped.getCause());
            assertArrayEquals(new int[] {1}, stopped.getUpdateCounts());
            st.setQueryTimeout(0);
            assertEquals(List.of(1L), longs(st, "SELECT id FROM t"));
        }
    }

    @Test
    @DisplayName("A wait for a row lock ends at the time limit or on cancel(), and the lock stays with its holder")
    void rowLockWait() throws Exception {
        // given
        connection.setAutoCommit(false);
        other.setAutoCommit(false);
        try (Statement st = connection.createStatement(); Statement holder = other.createStatement()) {
            st.executeUpdate("INSERT INTO t (id) VALUES (1), (2)");
            connection.commit();
            holder.executeUpdate("UPDATE t SET v = 7 WHERE id = 2");

            // when
            st.setQueryTimeout(1);
            SQLException timedOut = assertThrows(SQLException.class, () -> st.executeUpdate("UPDATE t SET v = 1"));
            st.setQueryTimeout(0);
            Future<SQLException> running = pool.submit(() ->
                    assertThrows(SQLException.class, () -> st.executeUpdate("UPDATE t SET v = 1")));
            cancelUntilDone(st, running);

            // then
            assertEquals("57014", timedOut.getSQLState());
            assertEquals("57014", running.get().getSQLState());
            assertEquals(List.of(0L, 0L), longs(st, "SELECT v FROM t ORDER BY id"));
            other.commit();
            assertEquals(2, st.executeUpdate("UPDATE t SET v = v + 1"));
            assertEquals(List.of(1L, 8L), longs(st, "SELECT v FROM t ORDER BY id"));
        }
    }

    @Test
    @DisplayName("A cascade that waits for a child row ends at the time limit and undoes the parent rows")
    void cascadeWait() throws SQLException {
        // given
        connection.setAutoCommit(false);
        other.setAutoCommit(false);
        try (Statement st = connection.createStatement(); Statement holder = other.createStatement()) {
            st.execute("CREATE TABLE c (id INT PRIMARY KEY, t_id BIGINT REFERENCES t (id) ON DELETE CASCADE, v INT)");
            st.executeUpdate("INSERT INTO t (id) VALUES (1), (2)");
            st.executeUpdate("INSERT INTO c VALUES (10, 1, 0), (20, 2, 0)");
            connection.commit();
            holder.executeUpdate("UPDATE c SET v = 1 WHERE id = 20");
            st.setQueryTimeout(1);

            // when
            SQLException stopped = assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM t"));

            // then
            assertEquals("57014", stopped.getSQLState());
            assertEquals(List.of(1L, 2L), longs(st, "SELECT id FROM t ORDER BY id"));
            assertEquals(List.of(10L, 20L), longs(st, "SELECT id FROM c ORDER BY id"));
        }
    }

    @Test
    @DisplayName("Waits for DDL, for running writers and for a table lock end at the time limit or on cancel()")
    void tableAndWriterWaits() throws Exception {
        // given
        other.setAutoCommit(false);
        try (Statement st = connection.createStatement(); Statement holder = other.createStatement()) {
            holder.executeUpdate("INSERT INTO t (id) VALUES (1)");
            st.setQueryTimeout(1);

            // when
            SQLException ddl = assertThrows(SQLException.class, () -> st.execute("CREATE TABLE later (id INT)"));
            st.setQueryTimeout(0);
            SQLException ddlCancelled = cancelled(st, "CREATE TABLE later (id INT)");
            other.commit();
            holder.execute("ALTER TABLE t ADD COLUMN extra INT");
            st.setQueryTimeout(1);
            SQLException dml = assertThrows(SQLException.class, () -> st.executeUpdate("DELETE FROM big"));
            SQLException read = assertThrows(SQLException.class, () -> st.executeQuery("SELECT * FROM t"));
            st.setQueryTimeout(0);
            SQLException dmlCancelled = cancelled(st, "DELETE FROM big");
            SQLException readCancelled = cancelled(st, "SELECT * FROM t");

            // then
            for (SQLException stopped : List.of(ddl, ddlCancelled, dml, dmlCancelled, read, readCancelled)) {
                assertEquals("57014", stopped.getSQLState());
            }
            other.commit();
            assertEquals(List.of(1L), longs(st, "SELECT id FROM t WHERE extra IS NULL"));
            assertEquals(10_000, st.executeUpdate("DELETE FROM big"));
            st.execute("CREATE TABLE later (id INT)");
        }
    }

    @Test
    @DisplayName("A negative time limit is refused with HY024")
    void negativeTimeout() throws SQLException {
        try (Statement st = connection.createStatement()) {
            // when
            SQLException refused = assertThrows(SQLException.class, () -> st.setQueryTimeout(-1));

            // then
            assertEquals("HY024", refused.getSQLState());
            assertEquals(0, st.getQueryTimeout());
        }
    }

    private SQLException cancelled(Statement statement, String sql) throws Exception {
        Future<SQLException> running = pool.submit(() -> assertThrows(SQLException.class, () -> statement.execute(sql)));
        cancelUntilDone(statement, running);
        return running.get();
    }

    /** Repeats cancel(), because one that comes before the statement started has no effect. */
    private static void cancelUntilDone(Statement statement, Future<?> running) throws Exception {
        // well before the lock timeout, which would end a wait as well
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!running.isDone()) {
            assertTrue(System.nanoTime() < deadline, "cancel() was not noticed");
            statement.cancel();
            Thread.sleep(5);
        }
    }

    private static List<Long> longs(Statement statement, String sql) throws SQLException {
        List<Long> values = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getLong(1));
            }
        }
        return values;
    }
}
