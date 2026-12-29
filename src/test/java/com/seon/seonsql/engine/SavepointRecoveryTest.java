package com.seon.seonsql.engine;

import com.seon.seonsql.engine.SqlSession.Expect;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ROLLBACK TO SAVEPOINT against the log: what a crash leaves, and random work compared with a model. */
@Timeout(60)
class SavepointRecoveryTest {
    private static final int POOL_SIZE = 8;
    private static final int IDS = 24;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private SeonDatabase db;

    /** A row of the random test. */
    private record Row(int code, String text) {
    }

    /** A savepoint of the random test with the rows its session had then. */
    private record Mark(String name, Map<Integer, Row> rows) {
    }

    /** One of the interleaved sessions of the random test; it only touches ids and codes that leave its own remainder. */
    private static final class Worker {
        private final EmbeddedSession session;
        private final int remainder;
        private final List<Mark> marks = new ArrayList<>();
        private Map<Integer, Row> rows = new TreeMap<>();

        private Worker(SeonDatabase db, int remainder) throws SQLException {
            this.session = new EmbeddedSession(db);
            this.remainder = remainder;
            session.setAutoCommit(false);
        }
    }

    @BeforeEach
    void setUp() {
        db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, code INT UNIQUE, v VARCHAR(9000))");
        autocommit(db, "CREATE INDEX ix_v ON t (v)");
    }

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase each : opened) {
            each.close();
        }
    }

    private SeonDatabase open() {
        SeonDatabase database = new SeonDatabase("savepoint", dir.resolve("db"), POOL_SIZE);
        opened.add(database);
        return database;
    }

    private static QueryResult run(EmbeddedSession session, String sql, Value... params) throws SQLException {
        return session.execute(sql, List.of(params), Expect.ANY, 0, StatementLimit.NONE);
    }

    private static EmbeddedSession begin(SeonDatabase db) throws SQLException {
        EmbeddedSession session = new EmbeddedSession(db);
        session.setAutoCommit(false);
        return session;
    }

    /** Every kind of change to rows from before the transaction, from before the savepoint and from after it. */
    private EmbeddedSession changeAndGoBack() throws SQLException {
        autocommit(db, "INSERT INTO t VALUES (1, 1, 'one'), (2, 2, 'two'), (3, 3, 'three'), (4, 4, 'four')");
        EmbeddedSession session = begin(db);
        run(session, "UPDATE t SET v = 'one-b' WHERE id = 1");
        run(session, "DELETE FROM t WHERE id = 2");
        run(session, "INSERT INTO t VALUES (5, 5, 'five')");
        run(session, "SAVEPOINT a");
        run(session, "UPDATE t SET v = 'one-c', code = 10 WHERE id = 1");
        run(session, "UPDATE t SET v = 'one-d' WHERE id = 1");
        run(session, "INSERT INTO t VALUES (2, 2, 'two-again')");
        run(session, "DELETE FROM t WHERE id = 3");
        run(session, "INSERT INTO t VALUES (30, 3, 'took the code of 3')");
        run(session, "DELETE FROM t WHERE id = 5");
        run(session, "INSERT INTO t VALUES (6, 6, 'six')");
        run(session, "DELETE FROM t WHERE id = 6");
        run(session, "UPDATE t SET v = '" + "x".repeat(8_500) + "' WHERE id = 4");
        run(session, "ROLLBACK TO SAVEPOINT a");
        return session;
    }

    private static void assertRows(SeonDatabase db, String... expected) {
        assertEquals(List.of(expected), rows(db, "SELECT id, code, v FROM t ORDER BY id"));
        for (String row : expected) {
            String[] parts = row.split(":");
            assertEquals(List.of(row), rows(db, "SELECT id, code, v FROM t WHERE id = " + parts[0]));
            assertEquals(List.of(row), rows(db, "SELECT id, code, v FROM t WHERE code = " + parts[1]));
            assertEquals(List.of(row), rows(db, "SELECT id, code, v FROM t WHERE v = '" + parts[2] + "'"));
        }
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE id IN (6, 30) OR code IN (6, 10)"));
    }

    @Test
    @DisplayName("Rows committed after ROLLBACK TO are the ones of the savepoint, before and after a crash")
    void partlyUndoneTransactionSurvivesCrash() throws SQLException {
        // given
        EmbeddedSession session = changeAndGoBack();
        run(session, "INSERT INTO t VALUES (7, 7, 'seven')");

        // when
        session.commit();

        // then
        String[] expected = {"1:1:one-b", "3:3:three", "4:4:four", "5:5:five", "7:7:seven"};
        assertRows(db, expected);
        db.simulateCrashForTest();
        SeonDatabase reopened = open();
        assertRows(reopened, expected);
        assertEquals(1, autocommit(reopened, "INSERT INTO t VALUES (2, 2, 'free')").getUpdateCount());
    }

    @Test
    @DisplayName("A crash after ROLLBACK TO and before the commit leaves nothing of the transaction, even when its pages were written")
    void crashBeforeCommitUndoesEverything() throws SQLException {
        // given
        EmbeddedSession session = changeAndGoBack();
        // reuses the slots that ROLLBACK TO has freed and forces the log, with the open transaction in it, to disk
        autocommit(db, "INSERT INTO t VALUES (8, 8, 'eight'), (9, 9, 'nine')");
        run(session, "INSERT INTO t VALUES (7, 7, 'seven')");
        db.getBufferPool().flushPage(pkRid(db, "t", 1).pageId());

        // when
        db.simulateCrashForTest();

        // then
        assertRows(open(), "1:1:one", "2:2:two", "3:3:three", "4:4:four", "8:8:eight", "9:9:nine");
    }

    @Test
    @DisplayName("A full rollback after ROLLBACK TO also undoes what the savepoint had kept")
    void rollbackAfterRollbackTo() throws SQLException {
        // given
        EmbeddedSession session = changeAndGoBack();

        // when
        session.rollback();

        // then
        assertRows(db, "1:1:one", "2:2:two", "3:3:three", "4:4:four");
        db.checkpoint();
        assertRows(db, "1:1:one", "2:2:two", "3:3:three", "4:4:four");
    }

    @Test
    @DisplayName("A ROLLBACK TO that fails half way poisons the database instead of letting the transaction commit")
    void failedRollbackToPoisons() throws SQLException {
        // given
        autocommit(db, "INSERT INTO t VALUES (1, 1, 'one')");
        EmbeddedSession session = begin(db);
        run(session, "SAVEPOINT a");
        run(session, "UPDATE t SET v = 'changed' WHERE id = 1");
        SeonDatabase.crashHookForTest(point -> {
            if (point.equals("restore.begin")) {
                throw new IllegalStateException("simulated");
            }
        });

        // when
        assertThrows(SQLException.class, () -> run(session, "ROLLBACK TO a"));
        SeonDatabase.crashHookForTest(null);

        // then
        assertTrue(db.isPoisoned());
        assertEquals("58030", assertThrows(SQLException.class, session::commit).getSQLState());
        db.simulateCrashForTest();
        assertRows(open(), "1:1:one");
    }

    @Test
    @DisplayName("An interrupted thread rolls back to a savepoint all the same and stays interrupted")
    void interruptedThread() throws SQLException {
        // given
        autocommit(db, "INSERT INTO t VALUES (1, 1, 'one')");
        EmbeddedSession session = begin(db);
        run(session, "SAVEPOINT a");
        run(session, "UPDATE t SET v = 'changed' WHERE id = 1");

        // when
        Thread.currentThread().interrupt();
        boolean wasKept;
        try {
            run(session, "ROLLBACK TO a");
        } finally {
            wasKept = Thread.interrupted();
        }

        // then
        assertTrue(wasKept);
        session.commit();
        assertRows(db, "1:1:one");
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 7, 42, 99, 2026})
    @DisplayName("Two interleaved sessions with random changes and savepoints leave exactly the rows of the model, also after a crash")
    void randomWorkMatchesModel(long seed) throws SQLException {
        // given
        Random random = new Random(seed);
        Worker[] workers = {new Worker(db, 0), new Worker(db, 1)};
        Map<Integer, Row> committed = new TreeMap<>();
        int undone = 0;

        // when
        for (int step = 0; step < 1_500; step++) {
            Worker worker = workers[random.nextInt(2)];
            int id = 2 * random.nextInt(IDS / 2) + worker.remainder;
            int code = 2 * random.nextInt(IDS / 2) + worker.remainder;
            int length = random.nextInt(40) == 0 ? 8_500 : random.nextInt(900);
            Row row = new Row(code, step + "x".repeat(length));
            boolean isIdFree = !worker.rows.containsKey(id);
            boolean isCodeFree = worker.rows.entrySet().stream().allMatch(e -> e.getKey() == id || e.getValue().code() != code);
            switch (random.nextInt(12)) {
                case 0, 1, 2 -> change(worker, isIdFree && isCodeFree, () -> worker.rows.put(id, row),
                        "INSERT INTO t VALUES (?, ?, ?)", Value.ofInt(id), Value.ofInt(code), Value.ofVarchar(row.text()));
                case 3, 4, 5 -> change(worker, isIdFree || isCodeFree, () -> worker.rows.replace(id, row),
                        "UPDATE t SET code = ?, v = ? WHERE id = ?", Value.ofInt(code), Value.ofVarchar(row.text()), Value.ofInt(id));
                case 6 -> change(worker, true, () -> worker.rows.remove(id), "DELETE FROM t WHERE id = ?", Value.ofInt(id));
                case 7, 8 -> {
                    String name = "s" + random.nextInt(3);
                    run(worker.session, "SAVEPOINT " + name);
                    worker.marks.add(new Mark(name, new TreeMap<>(worker.rows)));
                }
                case 9, 10 -> {
                    String name = "S" + random.nextInt(3);
                    int at = findMark(worker, name);
                    if (at < 0) {
                        assertEquals("3B001", assertThrows(SQLException.class,
                                () -> run(worker.session, "ROLLBACK TO " + name)).getSQLState());
                        break;
                    }
                    if (random.nextInt(4) == 0) {
                        run(worker.session, "RELEASE " + name);
                        worker.marks.subList(at, worker.marks.size()).clear();
                        break;
                    }
                    run(worker.session, "ROLLBACK TO " + name);
                    worker.rows = new TreeMap<>(worker.marks.get(at).rows());
                    worker.marks.subList(at + 1, worker.marks.size()).clear();
                    undone++;
                    assertView(worker, committed);
                }
                default -> {
                    if (random.nextInt(3) == 0) {
                        worker.session.rollback();
                        worker.rows = new TreeMap<>();
                        committed.forEach((key, value) -> {
                            if (key % 2 == worker.remainder) {
                                worker.rows.put(key, value);
                            }
                        });
                    } else {
                        worker.session.commit();
                        committed.keySet().removeIf(key -> key % 2 == worker.remainder);
                        committed.putAll(worker.rows);
                    }
                    worker.marks.clear();
                }
            }
        }

        // then
        assertTrue(undone > 50, "rolled back to a savepoint only " + undone + " times");
        EmbeddedSession reader = new EmbeddedSession(db);
        assertEquals(committed, readAll(reader));
        db.simulateCrashForTest();
        SeonDatabase reopened = open();
        EmbeddedSession afterCrash = new EmbeddedSession(reopened);
        assertEquals(committed, readAll(afterCrash));
        assertIndexes(afterCrash, committed);
    }

    private static int findMark(Worker worker, String name) {
        int at = worker.marks.size() - 1;
        while (at >= 0 && !worker.marks.get(at).name().equalsIgnoreCase(name)) {
            at--;
        }
        return at;
    }

    /** Runs a statement that has to fail as a duplicate key, without an effect, unless isAllowed. */
    private static void change(Worker worker, boolean isAllowed, Runnable onModel, String sql, Value... params)
            throws SQLException {
        if (isAllowed) {
            run(worker.session, sql, params);
            onModel.run();
        } else {
            assertEquals("23505", assertThrows(SQLException.class, () -> run(worker.session, sql, params)).getSQLState());
        }
    }

    /** A session sees its own rows and the committed ones of the other. */
    private static void assertView(Worker worker, Map<Integer, Row> committed) throws SQLException {
        Map<Integer, Row> expected = new TreeMap<>(committed);
        expected.keySet().removeIf(id -> id % 2 == worker.remainder);
        expected.putAll(worker.rows);
        assertEquals(expected, readAll(worker.session));
        assertIndexes(worker.session, expected);
    }

    private static Map<Integer, Row> readAll(EmbeddedSession session) throws SQLException {
        Map<Integer, Row> found = new TreeMap<>();
        for (Value[] row : run(session, "SELECT id, code, v FROM t").getRows()) {
            found.put(row[0].asInt(), new Row(row[1].asInt(), row[2].asString()));
        }
        return found;
    }

    private static void assertIndexes(EmbeddedSession session, Map<Integer, Row> expected) throws SQLException {
        Map<Integer, Integer> idByCode = new TreeMap<>();
        expected.forEach((id, row) -> idByCode.put(row.code(), id));
        for (int key = 0; key < IDS; key++) {
            Row row = expected.get(key);
            assertEquals(row == null ? List.of() : List.of(row.code()),
                    ints(run(session, "SELECT code FROM t WHERE id = ?", Value.ofInt(key))));
            Integer id = idByCode.get(key);
            assertEquals(id == null ? List.of() : List.of(id), ints(run(session, "SELECT id FROM t WHERE code = ?", Value.ofInt(key))));
            if (row != null) {
                assertEquals(List.of(key), ints(run(session, "SELECT id FROM t WHERE v = ?", Value.ofVarchar(row.text()))));
            }
        }
    }

    private static List<Integer> ints(QueryResult result) {
        return result.getRows().stream().map(row -> row[0].asInt()).toList();
    }
}
