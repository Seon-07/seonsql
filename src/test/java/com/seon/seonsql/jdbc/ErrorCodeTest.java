package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The error numbers by which Hibernate and Spring tell failures apart when they take the database for H2. */
@Timeout(60)
class ErrorCodeTest {
    @ParameterizedTest
    @CsvSource({"23502,23502", "23503,23503", "23505,23505", "23514,23513", "40001,40001", "40P01,40001", "55P03,50200",
            "57014,57014", "42000,0", "22001,0", "08006,0", "0A000,0", "58030,0", "3B001,0"})
    @DisplayName("Each SQLState has the error number of H2, or 0")
    void numbers(String state, int expected) {
        SQLException failure = SeonSqlException.toSQLException("x", state, null);
        assertEquals(state, failure.getSQLState());
        assertEquals(expected, failure.getErrorCode());
    }

    @Test
    @DisplayName("Failures of statements and batches carry the same number on the embedded and on a tcp:// connection")
    void embeddedAndRemote() throws SQLException {
        // given
        String url = TestDb.uniqueMemUrl();
        Connection holder = TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests");
        String remoteUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + url.substring(url.lastIndexOf(':') + 1);
        Map<String, Integer> failing = Map.of("INSERT INTO p VALUES (1, 'b')", 23505, "INSERT INTO p VALUES (2, NULL)", 23502,
                "INSERT INTO p VALUES (100, 'b')", 23513, "INSERT INTO c VALUES (9)", 23503,
                "SELECT * FROM p WHERE id = 1 FOR UPDATE NOWAIT", 50200, "SELECT * FROM missing", 0);
        try (holder; Statement holding = holder.createStatement(); Connection embedded = TestDb.connect(url);
             Connection remote = DriverManager.getConnection(remoteUrl, "anyone", "secret-for-tests")) {
            holding.execute("CREATE TABLE p (id INT PRIMARY KEY, s VARCHAR(3) NOT NULL, CHECK (id < 100))");
            holding.execute("CREATE TABLE c (pid INT REFERENCES p(id))");
            holding.execute("INSERT INTO p VALUES (1, 'a')");
            holder.setAutoCommit(false);
            holding.execute("UPDATE p SET s = 'z' WHERE id = 1");
            holder.commit();
            holding.execute("SELECT * FROM p WHERE id = 1 FOR UPDATE");

            for (Connection conn : List.of(embedded, remote)) {
                try (Statement st = conn.createStatement()) {
                    // when, then
                    failing.forEach((sql, number) ->
                            assertEquals(number, assertThrows(SQLException.class, () -> st.execute(sql), sql).getErrorCode(), sql));
                    st.addBatch("INSERT INTO p VALUES (1, 'b')");
                    assertEquals(23505, assertThrows(BatchUpdateException.class, st::executeBatch).getErrorCode());
                }
            }
            holder.rollback();
        } finally {
            TestDb.closeDatabase(url);
        }
    }
}
