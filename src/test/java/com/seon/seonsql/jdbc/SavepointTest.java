package com.seon.seonsql.jdbc;

import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class SavepointTest {
    private String url;
    private Connection conn;
    private Connection other;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests");
        other = TestDb.connect(url);
        run(conn, "CREATE TABLE p (id INT PRIMARY KEY)", "INSERT INTO p VALUES (1), (2)",
                "CREATE TABLE t (id INT PRIMARY KEY, code VARCHAR(20) UNIQUE, pid INT REFERENCES p(id))",
                "INSERT INTO t VALUES (1, 'a', 1), (2, 'b', NULL)");
        conn.setAutoCommit(false);
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        other.close();
        TestDb.closeDatabase(url);
    }

    private static void run(Connection target, String... statements) throws SQLException {
        try (Statement st = target.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    private static List<String> rows(Connection target, String sql) throws SQLException {
        List<String> found = new ArrayList<>();
        try (Statement st = target.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                found.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return found;
    }

    private static List<String> rows(Connection target) throws SQLException {
        return rows(target, "SELECT id, code FROM t ORDER BY id");
    }

    private static void assertState(String expected, Executable call) {
        SQLException failure = assertThrows(SQLException.class, call);
        assertEquals(expected, failure.getSQLState(), failure.getMessage());
    }

    @Test
    @DisplayName("Rolling back to a savepoint keeps the work before it, and the transaction goes on and commits")
    void partialRollback() throws SQLException {
        // given
        run(conn, "UPDATE t SET code = 'before' WHERE id = 1", "INSERT INTO t VALUES (3, 'c', 2)");
        Savepoint savepoint = conn.setSavepoint();

        // when
        run(conn, "UPDATE t SET code = 'after' WHERE id = 1", "DELETE FROM t WHERE id IN (2, 3)",
                "INSERT INTO t VALUES (2, 'b', 1), (4, 'c', 1)");
        conn.rollback(savepoint);
        run(conn, "INSERT INTO t VALUES (5, 'after', 2)");
        conn.commit();

        // then
        List<String> expected = List.of("1:before", "2:b", "3:c", "5:after");
        assertEquals(expected, rows(conn));
        assertEquals(expected, rows(other));
        assertEquals(List.of("3:c"), rows(other, "SELECT id, code FROM t WHERE code = 'c'"));
        assertEquals(List.of("5:after"), rows(other, "SELECT id, code FROM t WHERE code = 'after'"));
        assertEquals(List.of(), rows(other, "SELECT id, code FROM t WHERE id = 4"));
        assertState("23505", () -> run(other, "INSERT INTO t VALUES (6, 'b', NULL)"));
    }

    @Test
    @DisplayName("Foreign keys see the rows as of the savepoint after a rollback to it")
    void foreignKeys() throws SQLException {
        // given
        run(conn, "SAVEPOINT a", "INSERT INTO p VALUES (3)", "INSERT INTO t VALUES (3, 'c', 3)",
                "DELETE FROM t WHERE id = 1", "DELETE FROM p WHERE id = 1");

        // when
        run(conn, "ROLLBACK TO a");

        // then
        assertState("23503", () -> run(conn, "INSERT INTO t VALUES (3, 'c', 3)"));
        assertState("23503", () -> run(conn, "DELETE FROM p WHERE id = 1"));
        run(conn, "INSERT INTO t VALUES (3, 'c', 1)", "DELETE FROM p WHERE id = 2");
        conn.commit();
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(other));
    }

    @Test
    @DisplayName("Nested savepoints: a rollback forgets the later ones, keeps its own, and a release keeps the work")
    void nested() throws SQLException {
        // given
        Savepoint outer = conn.setSavepoint("outer");
        run(conn, "INSERT INTO t VALUES (3, 'c', NULL)");
        Savepoint middle = conn.setSavepoint("middle");
        run(conn, "INSERT INTO t VALUES (4, 'd', NULL)");
        Savepoint inner = conn.setSavepoint();
        run(conn, "INSERT INTO t VALUES (5, 'e', NULL)");

        // when, then
        conn.rollback(middle);
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(conn));
        assertState("3B001", () -> conn.rollback(inner));
        run(conn, "INSERT INTO t VALUES (6, 'f', NULL)");
        conn.rollback(middle);
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(conn));
        run(conn, "INSERT INTO t VALUES (7, 'g', NULL)");
        conn.releaseSavepoint(middle);
        assertState("3B001", () -> conn.rollback(middle));
        assertState("3B001", () -> conn.releaseSavepoint(middle));
        assertEquals(List.of("1:a", "2:b", "3:c", "7:g"), rows(conn));
        conn.rollback(outer);
        conn.commit();
        assertEquals(List.of("1:a", "2:b"), rows(other));
    }

    @Test
    @DisplayName("In SQL a name means its latest savepoint, while a JDBC savepoint stays the one it was made for")
    void sameNames() throws SQLException {
        // given
        Savepoint first = conn.setSavepoint("s \"1\"");
        run(conn, "INSERT INTO t VALUES (3, 'c', NULL)");
        Savepoint second = conn.setSavepoint("s \"1\"");
        run(conn, "INSERT INTO t VALUES (4, 'd', NULL)");

        // when, then
        run(conn, "ROLLBACK WORK TO SAVEPOINT \"S \"\"1\"\"\"");
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(conn));
        run(conn, "RELEASE \"s \"\"1\"\"\"");
        assertState("3B001", () -> conn.rollback(second));
        conn.rollback(first);
        assertEquals(List.of("1:a", "2:b"), rows(conn));
        conn.commit();
        conn.setSavepoint("s \"1\"");
        assertState("3B001", () -> conn.rollback(first));
        assertEquals("s \"1\"", first.getSavepointName());
        assertThrows(SQLException.class, first::getSavepointId);
        Savepoint unnamed = conn.setSavepoint();
        assertTrue(unnamed.getSavepointId() != conn.setSavepoint().getSavepointId());
        assertThrows(SQLException.class, unnamed::getSavepointName);
    }

    @Test
    @DisplayName("A savepoint needs a transaction and ends with it; one of another connection is refused")
    void invalidSavepoints() throws SQLException {
        // given
        Savepoint committed = conn.setSavepoint("a");
        conn.commit();
        Savepoint rolledBack = conn.setSavepoint("a");
        conn.rollback();
        other.setAutoCommit(false);
        Savepoint foreign = other.setSavepoint("a");
        conn.setSavepoint("a");

        // when, then
        for (Savepoint gone : List.of(committed, rolledBack, foreign)) {
            assertState("3B001", () -> conn.rollback(gone));
            assertState("3B001", () -> conn.releaseSavepoint(gone));
        }
        assertState("3B001", () -> conn.rollback(null));
        assertState("3B001", () -> run(conn, "ROLLBACK TO missing"));
        assertThrows(SQLException.class, () -> conn.setSavepoint(null));
        conn.rollback();
        assertState("3B001", () -> run(conn, "ROLLBACK TO a"));
        conn.setAutoCommit(true);
        assertState("25000", conn::setSavepoint);
        assertState("25000", () -> run(conn, "SAVEPOINT a"));
        run(conn, "BEGIN", "SAVEPOINT a", "INSERT INTO t VALUES (3, 'c', NULL)", "ROLLBACK TO a", "COMMIT");
        assertEquals(List.of("1:a", "2:b"), rows(conn));
        assertTrue(conn.getMetaData().supportsSavepoints());
    }

    @Test
    @DisplayName("A failed statement after a savepoint undoes only itself, and the savepoint still works")
    void failedStatement() throws SQLException {
        // given
        Savepoint savepoint = conn.setSavepoint();
        run(conn, "INSERT INTO t VALUES (3, 'c', NULL)");
        assertState("23505", () -> run(conn, "INSERT INTO t VALUES (4, 'd', NULL), (5, 'a', NULL)"));
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(conn));

        // when
        conn.rollback(savepoint);

        // then
        run(conn, "INSERT INTO t VALUES (4, 'd', NULL)");
        conn.commit();
        assertEquals(List.of("1:a", "2:b", "4:d"), rows(other));
    }

    @Test
    @DisplayName("Another transaction never sees undone rows, and may lock and use what the rollback gave back")
    void otherTransactions() throws SQLException {
        // given
        run(conn, "UPDATE t SET code = 'mine' WHERE id = 1");
        Savepoint savepoint = conn.setSavepoint();
        run(conn, "INSERT INTO t VALUES (3, 'c', NULL)", "UPDATE t SET code = 'x' WHERE id = 2");
        assertEquals(List.of("1:a", "2:b"), rows(other));

        // when
        conn.rollback(savepoint);

        // then
        assertEquals(List.of("1:a", "2:b"), rows(other));
        run(other, "INSERT INTO t VALUES (3, 'x', NULL)", "UPDATE t SET code = 'theirs' WHERE id = 2");
        assertState("55P03", () -> rows(other, "SELECT id, code FROM t WHERE id = 1 FOR UPDATE NOWAIT"));
        conn.commit();
        assertEquals(List.of("1:mine", "2:theirs", "3:x"), rows(other));
    }

    @Test
    @DisplayName("A transaction that only read or locked rolls back to a savepoint too, which frees the later locks")
    void withoutChanges() throws SQLException {
        // given
        assertEquals(List.of("1:a"), rows(conn, "SELECT id, code FROM t WHERE id = 1 FOR UPDATE"));
        Savepoint savepoint = conn.setSavepoint();
        conn.rollback(savepoint);
        assertEquals(List.of("2:b"), rows(conn, "SELECT id, code FROM t WHERE id = 2 FOR UPDATE"));
        assertState("55P03", () -> rows(other, "SELECT id, code FROM t WHERE id = 2 FOR UPDATE NOWAIT"));

        // when
        conn.rollback(savepoint);

        // then
        assertEquals(List.of("2:b"), rows(other, "SELECT id, code FROM t WHERE id = 2 FOR UPDATE NOWAIT"));
        assertState("55P03", () -> rows(other, "SELECT id, code FROM t WHERE id = 1 FOR UPDATE NOWAIT"));
        run(conn, "UPDATE t SET code = 'mine' WHERE id = 1");
        conn.commit();
        assertEquals(List.of("1:mine", "2:b"), rows(other));
    }

    @Test
    @DisplayName("Under REPEATABLE_READ the snapshot stays, before and after a rollback to a savepoint")
    void repeatableRead() throws SQLException {
        // given
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        assertEquals(List.of("1:a", "2:b"), rows(conn));
        Savepoint savepoint = conn.setSavepoint();
        run(conn, "UPDATE t SET code = 'mine' WHERE id = 1", "INSERT INTO t VALUES (3, 'c', NULL)");
        run(other, "UPDATE t SET code = 'theirs' WHERE id = 2");

        // when
        conn.rollback(savepoint);

        // then
        assertEquals(List.of("1:a", "2:b"), rows(conn));
        assertState("40001", () -> run(conn, "UPDATE t SET code = 'lost' WHERE id = 2"));
        run(conn, "UPDATE t SET code = 'again' WHERE id = 1");
        conn.commit();
        assertEquals(List.of("1:again", "2:theirs"), rows(conn));
    }

    @Test
    @DisplayName("After a DDL the rollback to a savepoint is 0A000 without an effect; commit and full rollback still work")
    void afterDdl() throws SQLException {
        // given
        Savepoint savepoint = conn.setSavepoint();
        run(conn, "INSERT INTO t VALUES (3, 'c', NULL)", "CREATE TABLE made (id INT)");

        // when
        assertThrows(SQLFeatureNotSupportedException.class, () -> conn.rollback(savepoint));

        // then
        assertEquals(List.of("1:a", "2:b", "3:c"), rows(conn));
        conn.rollback();
        assertEquals(List.of("1:a", "2:b"), rows(conn));
        assertState("42P01", () -> run(conn, "INSERT INTO made VALUES (1)"));
    }

    @Test
    @DisplayName("Over tcp:// savepoints act on the server transaction, with the same errors")
    void remote() throws SQLException {
        String name = url.substring(url.lastIndexOf(':') + 1);
        try (Connection remote = DriverManager.getConnection("jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + name,
                "anyone", "secret-for-tests")) {
            // given
            assertState("25000", remote::setSavepoint);
            remote.setAutoCommit(false);
            run(remote, "INSERT INTO t VALUES (3, 'c', NULL)");
            Savepoint named = remote.setSavepoint("a");
            run(remote, "DELETE FROM t WHERE id = 1");
            Savepoint unnamed = remote.setSavepoint();
            run(remote, "DELETE FROM t WHERE id = 2");

            // when
            remote.rollback(unnamed);
            assertEquals(List.of("2:b", "3:c"), rows(remote));
            remote.rollback(named);

            // then
            assertState("3B001", () -> remote.rollback(unnamed));
            assertState("3B001", () -> conn.rollback(named));
            remote.releaseSavepoint(named);
            remote.commit();
            assertEquals(List.of("1:a", "2:b", "3:c"), rows(other));
        }
    }
}
