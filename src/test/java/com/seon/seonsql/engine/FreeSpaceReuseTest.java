package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FreeSpaceReuseTest {
    private static final int ROWS = 1000;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("Deleting rows and inserting as many again does not make the table grow, not even across a reopen")
    void tableDoesNotGrow() {
        // given
        SeonDatabase db = open();
        createFilledTable(db);
        int pages = pageCount(db);

        // when
        for (int round = 0; round < 10; round++) {
            autocommit(db, "DELETE FROM t WHERE id % 3 = " + round % 3);
            if (round % 2 == 1) {
                db.close();
                db = open();
            }
            for (int id = 0; id < ROWS; id++) {
                if (id % 3 == round % 3) {
                    autocommit(db, insert(id));
                }
            }
        }

        // then
        assertEquals(pages, pageCount(db));
        assertEquals(List.of(ROWS + ":" + (ROWS - 1)), rows(db, "SELECT COUNT(*), MAX(id) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DML", "DDL", "DDL on another table", "DDL on another table only"})
    @DisplayName("After a rolled back transaction the room it found and the room it left are both used")
    void roomIsKnownAfterRollback(String kind) {
        // given
        SeonDatabase db = open();
        createFilledTable(db);
        autocommit(db, "CREATE TABLE other (id INT PRIMARY KEY)");
        int pages = pageCount(db);
        autocommit(db, "DELETE FROM t WHERE id % 2 = 0");
        List<String> expected = rows(db, "SELECT id, v FROM t ORDER BY id");
        Transaction tx = db.beginTransaction();
        if (!"DML".equals(kind)) {
            exec(db, tx, "ALTER TABLE " + ("DDL".equals(kind) ? "t" : "other") + " ADD COLUMN c VARCHAR(400) DEFAULT '"
                    + "c".repeat(300) + "'");
        }
        if (!"DDL on another table only".equals(kind)) {
            for (int id = 0; id < ROWS; id += 2) {
                exec(db, tx, "INSERT INTO t (id, v) VALUES (" + id + ", 'gone')");
            }
            insertRange(db, tx, "t", 2 * ROWS, 3 * ROWS, "gone");
        }

        // when
        db.rollback(tx);
        List<String> afterRollback = rows(db, "SELECT id, v FROM t ORDER BY id");
        for (int id = 0; id < ROWS; id += 2) {
            autocommit(db, insert(id));
        }

        // then
        assertEquals(expected, afterRollback);
        assertEquals(pages, pageCount(db));
        assertEquals(List.of(ROWS + ":" + (ROWS - 1)), rows(db, "SELECT COUNT(*), MAX(id) FROM t"));
        db.simulateCrashForTest();
        assertEquals(List.of(ROWS + ":" + (ROWS - 1)), rows(open(), "SELECT COUNT(*), MAX(id) FROM t"));
    }

    @Test
    @DisplayName("Concurrent inserts, deletes and rollbacks leave every committed row, before and after a crash")
    void concurrentWritersLoseNothing() throws Exception {
        // given
        int threads = 6;
        int transactions = 60;
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(2000))");
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Map<Integer, String> committed = new TreeMap<>();

        // when
        try {
            List<Callable<Map<Integer, String>>> work = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int thread = t;
                work.add(() -> runRandomTransactions(db, thread, threads, transactions));
            }
            for (Future<Map<Integer, String>> own : pool.invokeAll(work, 60, TimeUnit.SECONDS)) {
                committed.putAll(own.get());
            }
        } finally {
            pool.shutdownNow();
        }

        // then
        assertTrue(committed.size() > threads, "precondition: rows are left");
        assertEquals(committed, scan(db));
        db.simulateCrashForTest();
        SeonDatabase reopened = open();
        assertEquals(committed, scan(reopened));
        for (int id : committed.keySet()) {
            assertEquals(List.of(String.valueOf(id)), rows(reopened, "SELECT id FROM t WHERE id = " + id));
        }
    }

    /** Works on ids of its own thread only. @return its committed rows */
    private static Map<Integer, String> runRandomTransactions(SeonDatabase db, int thread, int threads, int transactions) {
        Random random = new Random(thread);
        Map<Integer, String> committed = new HashMap<>();
        for (int n = 0; n < transactions; n++) {
            Map<Integer, String> work = new HashMap<>(committed);
            Transaction tx = db.beginTransaction();
            for (int s = 0; s < 6; s++) {
                int id = random.nextInt(40) * threads + thread;
                String value = n + "_" + s + "_" + "x".repeat(random.nextInt(4) == 0 ? 1500 : random.nextInt(200));
                if (work.remove(id) != null) {
                    exec(db, tx, "DELETE FROM t WHERE id = " + id);
                } else {
                    exec(db, tx, "INSERT INTO t (id, v) VALUES (" + id + ", '" + value + "')");
                    work.put(id, value);
                }
            }
            if (random.nextInt(3) == 0) {
                db.rollback(tx);
            } else {
                db.commit(tx);
                committed = work;
            }
        }
        return committed;
    }

    private static Map<Integer, String> scan(SeonDatabase db) {
        Map<Integer, String> found = new TreeMap<>();
        for (Value[] row : autocommit(db, "SELECT id, v FROM t").getRows()) {
            if (found.put(row[0].asInt(), row[1].asString()) != null) {
                throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "id " + row[0].asInt() + " is there twice");
            }
        }
        return found;
    }

    private static void createFilledTable(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(400))");
        for (int id = 0; id < ROWS; id++) {
            autocommit(db, insert(id));
        }
    }

    /** Every row has the same stored length, so it fits exactly where another one was. */
    private static String insert(int id) {
        return "INSERT INTO t (id, v) VALUES (" + id + ", '" + String.format("%04d", id).repeat(50) + "')";
    }

    private static int pageCount(SeonDatabase db) {
        return db.getCatalog().getTable("t").pageCount();
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("reuse", dir.resolve("db"), 32);
        opened.add(db);
        return db;
    }
}
