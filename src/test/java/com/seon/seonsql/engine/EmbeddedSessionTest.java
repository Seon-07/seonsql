package com.seon.seonsql.engine;

import com.seon.seonsql.engine.SqlSession.Expect;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.StatementLimit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmbeddedSessionTest {
    private SeonDatabase db;
    private EmbeddedSession session;

    @BeforeEach
    void setUp() {
        db = new SeonDatabase("session-" + UUID.randomUUID(), null, 16);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        session = new EmbeddedSession(db);
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    @Test
    @DisplayName("holdsWriter is true only between the first write of an open transaction and its end")
    void holdsWriterFollowsOpenTransaction() throws SQLException {
        // given
        execute("INSERT INTO t (id) VALUES (1)");
        boolean afterAutocommit = session.holdsWriter();

        // when
        execute("BEGIN");
        execute("SELECT id FROM t");
        boolean afterRead = session.holdsWriter();
        execute("INSERT INTO t (id) VALUES (2)");
        boolean afterWrite = session.holdsWriter();
        session.commit();
        boolean afterCommit = session.holdsWriter();

        // then
        assertFalse(afterAutocommit);
        assertFalse(afterRead);
        assertTrue(afterWrite);
        assertFalse(afterCommit);
    }

    @Test
    @DisplayName("COMMIT, ROLLBACK and BEGIN do not start on a stopped statement; the transaction stays open for commit()")
    void stoppedTransactionStatement() throws SQLException {
        // given
        StatementLimit limit = new StatementLimit(0);
        session.setAutoCommit(false);
        session.execute("INSERT INTO t (id) VALUES (1)", List.of(), Expect.UPDATE, 0, limit);

        // when
        limit.cancel();

        // then
        for (String sql : List.of("COMMIT", "ROLLBACK", "BEGIN")) {
            SQLException stopped = assertThrows(SQLException.class, () -> session.execute(sql, List.of(), Expect.UPDATE, 0, limit), sql);
            assertEquals("57014", stopped.getSQLState(), sql);
            assertTrue(session.holdsWriter(), sql);
        }
        assertEquals(List.of(), rows(db, "SELECT id FROM t"));
        session.commit();
        assertEquals(1, rows(db, "SELECT id FROM t").size());
    }

    @Test
    @DisplayName("close rolls the open transaction back, frees the writer permit and leaves the database open")
    void closeRollsBack() throws SQLException {
        // given
        session.setAutoCommit(false);
        execute("INSERT INTO t (id) VALUES (1)");

        // when
        session.close();
        LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();

        // then
        assertNotNull(permit);
        permit.release();
        assertFalse(session.holdsWriter());
        assertFalse(db.isClosed());
        assertEquals(List.of(), rows(db, "SELECT id FROM t"));
    }

    @Test
    @DisplayName("A closed database refuses reads and metadata as well as writes, even with every page still cached")
    void closedDatabaseRefusesReads() throws SQLException {
        // given
        execute("INSERT INTO t (id) VALUES (1)");
        execute("SELECT id FROM t");
        db.close();

        // when
        List<SQLException> refusals = List.of(
                assertThrows(SQLException.class, () -> execute("SELECT id FROM t")),
                assertThrows(SQLException.class, () -> execute("INSERT INTO t (id) VALUES (2)")),
                assertThrows(SQLException.class, () -> session.metadata(CatalogQueries.Kind.TABLES, List.of("%"))));

        // then
        assertEquals(List.of("08003", "08003", "08003"), refusals.stream().map(SQLException::getSQLState).toList());
    }

    @Test
    @DisplayName("An Error while a transaction becomes the writer gives the writer permit back")
    void errorWhileBecomingWriter() throws SQLException {
        for (Error injected : List.of(new StackOverflowError("injected"), new OutOfMemoryError("injected"))) {
            // given
            SeonDatabase.crashHookForTest(point -> {
                if ("writer.begin".equals(point)) {
                    throw injected;
                }
            });

            // when
            try {
                assertThrows(Throwable.class, () -> execute("INSERT INTO t (id) VALUES (1)"));
            } finally {
                SeonDatabase.crashHookForTest(null);
            }

            // then
            LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();
            assertNotNull(permit, injected.toString());
            permit.release();
            execute("INSERT INTO t (id) VALUES (1)");
            execute("DELETE FROM t");
        }
    }

    private void execute(String sql) throws SQLException {
        session.execute(sql, List.of(), Expect.ANY, 0, StatementLimit.NONE);
    }
}
