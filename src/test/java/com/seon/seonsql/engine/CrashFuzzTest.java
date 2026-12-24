package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import java.util.TreeMap;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Fixed-seed random DML, then a crash; the reopened database must equal the committed model. */
class CrashFuzzTest {
    private static final int POOL_SIZE = 8;
    private static final int TRANSACTIONS = 40;
    private static final int IDS = 12;
    private static final int MAX_INLINE_VALUE = 1800;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 24, 64, 125, 176, 187})
    @DisplayName("Random committed, rolled back and failed statements leave exactly the committed rows after a crash")
    void committedRowsSurviveCrash(long seed) {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(9000))");
        autocommit(db, "CREATE TABLE filler (id INT PRIMARY KEY, v VARCHAR(4000))");
        StringJoiner filler = new StringJoiner(", ");
        for (int i = 0; i < POOL_SIZE + 8; i++) {
            filler.add("(" + i + ", '" + "f".repeat(3500) + "')");
        }
        autocommit(db, "INSERT INTO filler (id, v) VALUES " + filler);
        db.checkpoint();
        Map<Integer, String> committed = runRandomTransactions(db, new Random(seed));
        assertEquals(summary(committed), summary(scan(db)), "precondition: the running database matches the model");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(summary(committed), summary(scan(reopened)));
        long indexHitsBefore = reopened.getIndexHitCount();
        assertEquals(summary(committed), summary(lookUpEachId(reopened)));
        assertEquals(IDS, reopened.getIndexHitCount() - indexHitsBefore);
    }

    private static Map<Integer, String> runRandomTransactions(SeonDatabase db, Random random) {
        Map<Integer, String> committed = new TreeMap<>();
        for (int t = 0; t < TRANSACTIONS; t++) {
            Map<Integer, String> work = new TreeMap<>(committed);
            Transaction tx = db.beginTransaction();
            int statements = 1 + random.nextInt(4);
            for (int s = 0; s < statements; s++) {
                int id = random.nextInt(IDS);
                boolean isOverflow = random.nextInt(12) == 0;
                int length = isOverflow ? 3900 + random.nextInt(4600) : random.nextInt(MAX_INLINE_VALUE);
                String value = id + "_" + t + "_" + s + "_" + "x".repeat(length);
                if (!work.containsKey(id)) {
                    exec(db, tx, "INSERT INTO t (id, v) VALUES (" + id + ", '" + value + "')");
                    work.put(id, value);
                    continue;
                }
                switch (random.nextInt(5)) {
                    case 0, 1 -> {
                        exec(db, tx, "UPDATE t SET v = '" + value + "' WHERE id = " + id);
                        work.put(id, value);
                    }
                    case 2, 3 -> {
                        exec(db, tx, "DELETE FROM t WHERE id = " + id);
                        work.remove(id);
                    }
                    default -> assertThrows(SeonSqlException.class, () -> exec(db, tx,
                            "INSERT INTO t (id, v) VALUES (" + (IDS + id) + ", '" + value + "'), (" + id + ", 'dup')"));
                }
            }
            if (random.nextInt(4) == 0) {
                db.rollback(tx);
            } else {
                db.commit(tx);
                committed = work;
            }
            if (random.nextInt(5) == 0) {
                // pushes the pages of t out of the pool, so the disk holds a later state than the start of the log
                autocommit(db, "SELECT COUNT(*) FROM filler");
            }
        }
        return committed;
    }

    private static Map<Integer, String> scan(SeonDatabase db) {
        Map<Integer, String> found = new TreeMap<>();
        for (Value[] row : autocommit(db, "SELECT id, v FROM t").getRows()) {
            found.put(row[0].asInt(), row[1].asString());
        }
        return found;
    }

    private static Map<Integer, String> lookUpEachId(SeonDatabase db) {
        Map<Integer, String> found = new TreeMap<>();
        for (int id = 0; id < IDS; id++) {
            for (Value[] row : autocommit(db, "SELECT v FROM t WHERE id = " + id).getRows()) {
                found.put(id, row[0].asString());
            }
        }
        return found;
    }

    /** Keeps failure output readable: values are thousands of characters long. */
    private static Map<Integer, String> summary(Map<Integer, String> rows) {
        Map<Integer, String> out = new TreeMap<>();
        rows.forEach((id, v) -> out.put(id, v.substring(0, Math.min(12, v.length())) + "/" + v.length() + "/" + v.hashCode()));
        return out;
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("fuzz", dir.resolve("db"), POOL_SIZE);
        opened.add(db);
        return db;
    }
}
