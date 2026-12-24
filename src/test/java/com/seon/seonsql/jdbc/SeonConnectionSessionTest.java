package com.seon.seonsql.jdbc;

import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SqlSession;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SeonConnectionSessionTest {
    private final List<String> calls = new ArrayList<>();
    private SQLException closeFailure;
    private final SeonConnection connection = new SeonConnection(recordingSession(), "jdbc:seonsql:test", false);

    @Test
    @DisplayName("abort breaks off the session before the cleanup is handed to the executor")
    void abortReachesSessionBeforeExecutor() throws SQLException {
        // when
        connection.abort(task -> {
            calls.add("executor");
            task.run();
        });

        // then
        assertEquals(List.of("abort", "executor", "close"), calls);
        assertTrue(connection.isClosed());
    }

    @Test
    @DisplayName("close closes the session once and reports its failure")
    void closeReportsSessionFailureOnce() throws SQLException {
        // given
        closeFailure = SeonSqlException.toSQLException("lost", SqlState.CONNECTION_FAILURE);

        // when
        SQLException failure = assertThrows(SQLNonTransientConnectionException.class, connection::close);
        connection.close();

        // then
        assertEquals("08006", failure.getSQLState());
        assertEquals(List.of("beginClose", "close"), calls);
    }

    @Test
    @DisplayName("The row limit of the statement reaches the session")
    void maxRowsReachesSession() throws SQLException {
        // given
        Statement st = connection.createStatement();
        st.setMaxRows(5);

        // when
        st.executeQuery("SELECT 1");
        st.execute("SELECT 2");

        // then
        assertEquals(List.of("execute SELECT 1 QUERY 5", "execute SELECT 2 ANY 5"), calls);
    }

    @Test
    @DisplayName("A connection without a local database refuses getDatabase with 0A000")
    void getDatabaseNeedsEmbeddedSession() {
        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class, connection::getDatabase);

        // then
        assertEquals(SqlState.UNSUPPORTED_FEATURE, refused.getSqlState());
    }

    private SqlSession recordingSession() {
        return (SqlSession) Proxy.newProxyInstance(SqlSession.class.getClassLoader(), new Class<?>[] {SqlSession.class},
                (proxy, method, args) -> {
                    if ("execute".equals(method.getName())) {
                        calls.add("execute " + args[0] + " " + args[2] + " " + args[3]);
                        return QueryResult.ofResultSet(List.of(), List.of());
                    }
                    calls.add(method.getName());
                    if ("close".equals(method.getName()) && closeFailure != null) {
                        throw closeFailure;
                    }
                    return null;
                });
    }
}
