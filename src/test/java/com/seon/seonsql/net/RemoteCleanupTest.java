package com.seon.seonsql.net;

import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.engine.SqlSession.Expect;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.StatementLimit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class RemoteCleanupTest {
    private static final String SERVER = ";server=true;serverPort=0;serverPassword=secret-for-tests;serverName=db";

    @TempDir
    private Path dir;
    private String url;

    @AfterEach
    void stop() throws SQLException {
        TestDb.closeDatabase(url);
    }

    private static String target() {
        return "localhost:" + SeonServer.port() + "/db";
    }

    private static Connection connectRemote() throws SQLException {
        return DriverManager.getConnection("jdbc:seonsql:tcp://" + target(), "anyone", "secret-for-tests");
    }

    private static String ids(Connection conn) throws SQLException {
        StringBuilder ids = new StringBuilder();
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT id FROM t ORDER BY id")) {
            while (rs.next()) {
                ids.append(rs.getInt(1)).append(' ');
            }
        }
        return ids.toString().trim();
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    @Test
    @DisplayName("A killed client gives the writer lock back at once and its changes are rolled back")
    void killedClient() throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection embedded = TestDb.connect(url + SERVER); Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            RemoteSession client = RemoteSession.connect(target(), "secret-for-tests", 0);
            client.setAutoCommit(false);
            client.execute("INSERT INTO t VALUES (1)", List.of(), Expect.ANY, 0, StatementLimit.NONE);

            // when
            client.abort();
            long start = System.nanoTime();
            st.executeUpdate("INSERT INTO t VALUES (2)");

            // then
            assertTrue(elapsedMs(start) < 3_000, "waited " + elapsedMs(start) + " ms");
            assertEquals("2", ids(embedded));
        }
    }

    @Test
    @DisplayName("A killed client that has only read so far soon no longer keeps a snapshot from being restored")
    void killedReader() throws Exception {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection embedded = TestDb.connect(url + SERVER); Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            SeonDatabase db = embedded.unwrap(SeonConnection.class).getDatabase();
            db.createSnapshot("snap");
            RemoteSession client = RemoteSession.connect(target(), "secret-for-tests", 0);
            client.setAutoCommit(false);
            client.execute("SELECT * FROM t", List.of(), Expect.ANY, 0, StatementLimit.NONE);
            assertThrows(SeonSqlException.class, () -> db.restoreSnapshot("snap"));

            // when
            client.abort();
            long start = System.nanoTime();
            while (db.getTransactionManager().openTransactionCount() > 0 && elapsedMs(start) < 3_000) {
                Thread.sleep(5);
            }

            // then
            db.restoreSnapshot("snap");
            assertEquals("", ids(embedded));
        }
    }

    @Test
    @DisplayName("close has rolled back on the server by the time it returns")
    void closeRollsBackFirst() throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection embedded = TestDb.connect(url + SERVER); Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            Connection remote = connectRemote();
            remote.setAutoCommit(false);
            remote.createStatement().execute("INSERT INTO t VALUES (1)");

            // when
            remote.close();

            // then
            assertEquals("", ids(embedded));
        }
    }

    @Test
    @DisplayName("An idle transaction that holds the writer lock is ended; other idle connections stay")
    void idleWriterIsReclaimed() throws Exception {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection embedded = TestDb.connect(url + SERVER + ";serverIdleTxTimeoutMs=500");
             Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            try (Connection idle = connectRemote(); Connection reader = connectRemote(); Connection writer = connectRemote()) {
                reader.setAutoCommit(false);
                ids(reader);
                writer.setAutoCommit(false);
                writer.createStatement().execute("INSERT INTO t VALUES (1)");

                // when
                long start = System.nanoTime();
                st.execute("CREATE TABLE t2 (id INT)");
                long waitedMs = elapsedMs(start);
                st.executeUpdate("INSERT INTO t VALUES (2)");

                // then
                assertTrue(waitedMs < 5_000, "waited " + waitedMs + " ms");
                assertEquals("08006", assertThrows(SQLException.class, writer::commit).getSQLState());
                assertEquals("2", ids(reader));
                assertEquals("2", ids(idle));
            }
        }
    }

    @Test
    @DisplayName("0 switches the idle limit off")
    void idleLimitOff() throws Exception {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection embedded = TestDb.connect(url + SERVER + ";serverIdleTxTimeoutMs=0");
             Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            try (Connection writer = connectRemote()) {
                writer.setAutoCommit(false);
                writer.createStatement().execute("INSERT INTO t VALUES (1)");

                // when
                Thread.sleep(2_500);
                writer.commit();

                // then
                assertEquals("1", ids(embedded));
            }
        }
    }

    @Test
    @DisplayName("Closing a file database rolls open transactions back, lets a waiting statement finish and checkpoints")
    void databaseCloseWaitsForSessions() throws Exception {
        // given
        url = TestDb.fileUrl(dir, "closing");
        try (Connection embedded = TestDb.connect(url + SERVER); Statement st = embedded.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            st.execute("INSERT INTO t VALUES (1)");
        }
        try (Connection holder = connectRemote(); Connection waiter = connectRemote()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("INSERT INTO t VALUES (2)");
            CompletableFuture<SQLException> waiting = CompletableFuture.supplyAsync(() -> assertThrows(SQLException.class,
                    () -> waiter.createStatement().execute("CREATE TABLE other (id INT)")));
            while (Thread.getAllStackTraces().values().stream().flatMap(Arrays::stream)
                    .noneMatch(frame -> "acquireWriterPermit".equals(frame.getMethodName()))) {
                Thread.sleep(10);
            }

            // when
            long start = System.nanoTime();
            TestDb.closeDatabase(url);
            long closedMs = elapsedMs(start);

            // then
            assertTrue(closedMs < 5_000, "closed after " + closedMs + " ms");
            assertEquals(-1, SeonServer.port());
            assertEquals("08006", waiting.get(5, TimeUnit.SECONDS).getSQLState());
            assertEquals("08006", assertThrows(SQLException.class, holder::commit).getSQLState());
        }
        assertEquals(0, Files.size(dir.resolve("closing.wal")));
        try (Connection again = TestDb.connect(url)) {
            // the waiting autocommit statement got the exclusive barrier once the holder was rolled back
            assertEquals("1", ids(again));
            try (Statement st = again.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM other")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1));
            }
        }
    }
}
