package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.LockManager.LockHandle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionCleanupTest {
    @TempDir
    Path dir;

    private String url;

    @AfterEach
    void tearDown() throws SQLException {
        SeonDatabase.crashHookForTest(null);
        System.clearProperty("seonsql.lockTimeoutMs");
        if (url != null) {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("A failing SQL COMMIT ends the explicit transaction, so the next autocommit INSERT is committed")
    void failedSqlCommitResetsExplicitTransaction() throws SQLException {
        // given
        url = TestDb.fileUrl(dir, "commit-failure");
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            st.execute("BEGIN");
            st.execute("INSERT INTO t (id) VALUES (1)");
            SeonDatabase.crashHookForTest(point -> {
                if ("commit.beforeCommitRecord".equals(point)) {
                    throw new IllegalStateException("injected commit failure");
                }
            });

            // when
            assertThrows(SQLException.class, () -> st.execute("COMMIT"));
            SeonDatabase.crashHookForTest(null);
            st.execute("INSERT INTO t (id) VALUES (2)");
        }

        // then
        assertEquals(List.of(2), ids());
    }

    @Test
    @DisplayName("An Error thrown while an autocommit statement commits still releases the writer permit")
    void errorDuringAutocommitReleasesWriterPermit() throws SQLException {
        // given
        System.setProperty("seonsql.lockTimeoutMs", "300");
        url = TestDb.fileUrl(dir, "error-in-commit");
        int secondInsert;
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            SeonDatabase.crashHookForTest(point -> {
                if ("commit.beforeCommitRecord".equals(point)) {
                    throw new StackOverflowError("injected");
                }
            });

            // when
            assertThrows(StackOverflowError.class, () -> st.executeUpdate("INSERT INTO t (id) VALUES (1)"));
            SeonDatabase.crashHookForTest(null);
            secondInsert = st.executeUpdate("INSERT INTO t (id) VALUES (2)");
        }

        // then
        assertEquals(1, secondInsert);
        assertEquals(List.of(2), ids());
    }

    @ParameterizedTest(name = "explicit transaction = {0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("An Error right after the COMMIT record poisons the database and frees the writer permit instead of undoing the commit in memory")
    void errorAfterCommitRecordPoisonsAndFreesPermit(boolean explicit) throws SQLException {
        // given
        System.setProperty("seonsql.lockTimeoutMs", "300");
        url = TestDb.fileUrl(dir, "error-after-commit-record");
        SeonDatabase db;
        SQLException next;
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            db = conn.unwrap(SeonConnection.class).getDatabase();
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            st.execute("INSERT INTO t (id) VALUES (1)");
            if (explicit) {
                st.execute("BEGIN");
                st.execute("INSERT INTO t (id) VALUES (2)");
            }
            SeonDatabase.crashHookForTest(point -> {
                if ("commit.afterCommitRecord".equals(point)) {
                    throw new StackOverflowError("injected");
                }
            });

            // when
            assertThrows(StackOverflowError.class, () -> st.execute(explicit ? "COMMIT" : "INSERT INTO t (id) VALUES (2)"));
            SeonDatabase.crashHookForTest(null);
            next = assertThrows(SQLException.class, () -> st.executeQuery("SELECT id FROM t"));
        }
        LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();
        if (permit != null) {
            permit.release();
        }
        TestDb.closeDatabase(url);

        // then
        assertNotNull(permit, "the writer permit must be released after an Error in the COMMIT step");
        assertEquals(SqlState.DATABASE_POISONED.getCode(), next.getSQLState());
        assertEquals(List.of(1, 2), ids());
    }

    @Test
    @DisplayName("An Error in the checkpoint that follows a durable commit keeps the commit in memory and frees the writer permit")
    void errorInCheckpointAfterCommitKeepsCommit() throws SQLException {
        // given
        System.setProperty("seonsql.lockTimeoutMs", "300");
        url = TestDb.fileUrl(dir, "error-in-checkpoint");
        int failedId = -1;
        List<Integer> visible = new ArrayList<>();
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            SeonDatabase.crashHookForTest(point -> {
                if ("checkpoint.afterFlush".equals(point)) {
                    SeonDatabase.crashHookForTest(null);
                    throw new StackOverflowError("injected");
                }
            });

            // when
            for (int id = 1; id <= 200 && failedId < 0; id++) {
                try {
                    st.executeUpdate("INSERT INTO t (id) VALUES (" + id + ")");
                } catch (StackOverflowError e) {
                    failedId = id;
                }
            }
            try (ResultSet rs = st.executeQuery("SELECT id FROM t ORDER BY id")) {
                while (rs.next()) {
                    visible.add(rs.getInt(1));
                }
            }
            st.executeUpdate("INSERT INTO t (id) VALUES (1000)");
        }
        TestDb.closeDatabase(url);

        // then
        assertTrue(failedId > 0, "the post-commit checkpoint never ran");
        List<Integer> committed = new ArrayList<>();
        for (int id = 1; id <= failedId; id++) {
            committed.add(id);
        }
        assertEquals(committed, visible);
        committed.add(1000);
        assertEquals(committed, ids());
    }

    @Test
    @DisplayName("M-1 poisoned DB 의 연결은 isValid false 이고, 닫은 뒤 새 연결은 재오픈된 DB 로 유효하다")
    void isValidFalseOnPoisonedDatabase() throws SQLException {
        url = TestDb.fileUrl(dir, "valid");
        Connection conn = TestDb.connect(url);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
            st.executeUpdate("INSERT INTO t VALUES (1, 'a')");
            assertTrue(conn.isValid(0));
            conn.setAutoCommit(false);
            SeonDatabase.crashHookForTest(point -> {
                if ("restore.begin".equals(point)) {
                    throw new IllegalStateException("injected restore failure");
                }
            });
            assertThrows(SQLException.class, () -> st.executeUpdate("INSERT INTO t VALUES (2, 'b'), (1, 'dup')"));
            SeonDatabase.crashHookForTest(null);
        }
        SeonDatabase poisoned = ((SeonConnection) conn).getDatabase();
        assertTrue(poisoned.isPoisoned());

        assertFalse(conn.isValid(0));

        try {
            conn.close();
        } catch (SQLException ignored) {
        }
        try (Connection fresh = TestDb.connect(url); Statement st = fresh.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            assertTrue(fresh.isValid(0));
            assertTrue(((SeonConnection) fresh).getDatabase() != poisoned);
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    @DisplayName("M-3 / CR6-4 a rollback failure in close is a SQLException, the connection closes and the database stays open")
    void releaseFailureBecomesSqlException() throws SQLException {
        url = TestDb.fileUrl(dir, "release");
        Connection conn = TestDb.connect(url);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY)");
        }
        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1)");
        }
        SeonDatabase.crashHookForTest(point -> {
            if ("restore.begin".equals(point)) {
                throw new IllegalStateException("injected close failure");
            }
        });

        SQLException ex = assertThrows(SQLException.class, conn::close);

        SeonDatabase.crashHookForTest(null);
        assertEquals("HY000", ex.getSQLState());
        assertTrue(conn.isClosed());
        assertFalse(((SeonConnection) conn).getDatabase().isClosed());
    }

    private List<Integer> ids() throws SQLException {
        List<Integer> ids = new ArrayList<>();
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id FROM t ORDER BY id")) {
            while (rs.next()) {
                ids.add(rs.getInt(1));
            }
        }
        return ids;
    }
}
