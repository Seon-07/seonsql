package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.support.SmallStack;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Queries that run where an endless recursion, such as a toString of entities that refer to each other, ends. */
@Timeout(120)
class OutOfStackTest {
    private static final int MILLIS = 2_500;
    private static final String QUERY = "SELECT v FROM t WHERE id = 1";

    private enum End {
        ROLLBACK, COMMIT
    }

    @TempDir
    Path dir;

    private final ExecutorService other = Executors.newSingleThreadExecutor();
    private SeonDatabase db;

    @BeforeEach
    void setUp() {
        db = new SeonDatabase("stack-" + UUID.randomUUID(), dir.resolve("db"), 64);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10), (2, 20)");
    }

    @AfterEach
    void tearDown() {
        other.shutdownNow();
        db.close();
    }

    @ParameterizedTest
    @CsvSource({"ROLLBACK, false", "ROLLBACK, true", "COMMIT, false"})
    @DisplayName("JDBC: a connection whose queries ran out of stack leaves no lock and no snapshot after the end of its transaction")
    void nothingIsLeftOfConnection(End end, boolean isEndedElsewhere) throws Exception {
        // given
        Connection conn = new SeonConnection(db, "jdbc:seonsql:stack", false);
        conn.setAutoCommit(false);
        Callable<Void> ending = () -> {
            if (end == End.ROLLBACK) {
                conn.rollback();
            } else {
                conn.commit();
            }
            return null;
        };

        // when
        int overflows = SmallStack.repeat(MILLIS, SmallStack.STATEMENT, round -> {
            try (Statement st = conn.createStatement()) {
                st.execute(QUERY);
            } catch (SQLException e) {
                throw new AssertionError(e);
            }
        }, () -> endTransaction(ending, isEndedElsewhere));
        conn.close();

        // then
        assertNothingIsLeft(overflows);
    }

    @Test
    @DisplayName("Engine: a transaction whose query ran out of stack leaves no lock and no snapshot after its rollback")
    void nothingIsLeftOfTransaction() throws Exception {
        // given
        QueryExecutor executor = new QueryExecutor(db);
        var parsed = SqlParser.parse(QUERY);
        AtomicReference<Transaction> tx = new AtomicReference<>(db.beginTransaction());

        // when
        int overflows = SmallStack.repeat(MILLIS, SmallStack.STATEMENT, round -> executor.execute(parsed, tx.get(), List.of()),
                () -> db.rollback(tx.getAndSet(db.beginTransaction())));
        db.rollback(tx.get());

        // then
        assertNothingIsLeft(overflows);
    }

    private void endTransaction(Callable<Void> ending, boolean isElsewhere) {
        try {
            if (isElsewhere) {
                other.submit(ending).get();
            } else {
                ending.call();
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void assertNothingIsLeft(int overflows) {
        assertTrue(overflows > 20, "precondition: the stack has to run out, but only " + overflows + " times");
        assertFalse(db.isPoisoned());
        assertEquals(List.of(), db.getLockManager().inspect().activeTableLocks());
        assertEquals(0, db.getTransactionManager().inspect().openSnapshotCount());
        assertEquals(List.of("1:10", "2:20"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        autocommit(db, "ALTER TABLE t ADD COLUMN w INT");
    }
}
