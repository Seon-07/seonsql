package com.seonsql.engine;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.storage.RecordId;
import com.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.seonsql.engine.EngineTestSupport.autocommit;
import static com.seonsql.engine.EngineTestSupport.exec;
import static com.seonsql.engine.EngineTestSupport.insertRange;
import static com.seonsql.engine.EngineTestSupport.payload;
import static com.seonsql.engine.EngineTestSupport.pkRid;
import static com.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrashRecoveryTest {
    private static final int SEED_ROWS = 50;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("Uncommitted pages evicted from an 8-frame pool are undone after a crash; indexes stay consistent")
    void uncommittedEvictedPagesAreUndoneAfterCrash() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, SEED_ROWS + 1000, "ghost");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= " + SEED_ROWS);

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(seedRows(), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(payload("base", 7)), rows(reopened, "SELECT v FROM t WHERE id = 7"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id = 500"));
        assertEquals(1, autocommit(reopened, "INSERT INTO t (id, v) VALUES (500, 'fresh')").getUpdateCount());
        assertThrows(SeonSqlException.class, () -> autocommit(reopened, "INSERT INTO t (id, v) VALUES (7, 'dup')"));
    }

    @Test
    @DisplayName("A crash right before the COMMIT record leaves only the previously committed state")
    void crashBeforeCommitRecord() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, SEED_ROWS + 1000, "ghost");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= " + SEED_ROWS);
        armCrash(db, "commit.beforeCommitRecord");

        // when
        assertThrows(IllegalStateException.class, () -> db.commit(tx));
        SeonDatabase reopened = open();

        // then
        assertEquals(seedRows(), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(), rows(reopened, "SELECT v FROM t WHERE id = 60"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"checkpoint.afterFlush", "checkpoint.afterCatalogSave"})
    @DisplayName("A crash inside a checkpoint keeps exactly the committed rows, index and statement rollbacks")
    void crashInsideCheckpoint(String crashPoint) {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (51, 'kept-51'), (52, 'kept-52')");
        assertThrows(SeonSqlException.class,
                () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (53, 'gone-53'), (54, 'gone-54'), (1, 'dup')"));
        exec(db, tx, "CREATE INDEX ix_v ON t (v)");
        db.commit(tx);
        armCrash(db, crashPoint);

        // when
        assertThrows(IllegalStateException.class, db::checkpoint);
        SeonDatabase reopened = open();

        // then
        List<String> expected = seedRows();
        expected.add("51:kept-51");
        expected.add("52:kept-52");
        assertEquals(expected, rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertTrue(reopened.getCatalog().getTable("t").getIndexes().stream().anyMatch(i -> i.getName().equalsIgnoreCase("ix_v")));
        assertEquals(List.of("52"), rows(reopened, "SELECT id FROM t WHERE v = 'kept-52'"));
        assertThrows(SeonSqlException.class, () -> autocommit(reopened, "INSERT INTO t (id, v) VALUES (51, 'dup')"));
    }

    @Test
    @DisplayName("A rolled back row-moving UPDATE does not resurface after a crash that follows a later commit")
    void rolledBackRowMoveDoesNotResurfaceAfterCrash() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE m (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, "INSERT INTO m (id, v) VALUES (1, '" + "a".repeat(300) + "'), (2, '" + "b".repeat(3000) + "')");
        RecordId original = pkRid(db, "m", 1);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE m SET v = '" + "c".repeat(1500) + "' WHERE id = 1");
        assertNotEquals(original.pageId(), pkRid(db, "m", 1).pageId(), "precondition: UPDATE moves the row");
        db.rollback(tx);
        autocommit(db, "INSERT INTO m (id, v) VALUES (3, 'tail')");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1:300", "2:3000", "3:4"), rows(reopened, "SELECT id, LENGTH(v) FROM m ORDER BY id"));
    }

    @Test
    @DisplayName("A crash during recovery is repaired by the next open, and a third open sees the same data")
    void crashDuringRecoveryThenReopenTwice() {
        // given
        SeonDatabase db = open();
        seed(db);
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", SEED_ROWS + 1, 300, "kept");
        exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= 10");
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (301, 'gone'), (5, 'dup')"));
        db.commit(tx);
        db.simulateCrashForTest();
        SeonDatabase.crashHookForTest(point -> {
            if ("recovery.afterPages".equals(point)) {
                throw new IllegalStateException("simulated crash at " + point);
            }
        });

        // when
        assertThrows(IllegalStateException.class, this::open);
        SeonDatabase.crashHookForTest(null);
        SeonDatabase second = open();
        List<String> afterSecondOpen = rows(second, "SELECT id, v FROM t ORDER BY id");
        second.close();
        SeonDatabase third = open();

        // then
        List<String> expected = new ArrayList<>();
        for (int id = 1; id <= 300; id++) {
            expected.add(id + ":" + (id <= 10 ? "changed" : payload(id <= SEED_ROWS ? "base" : "kept", id)));
        }
        assertEquals(expected, afterSecondOpen);
        assertEquals(expected, rows(third, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of(payload("kept", 200)), rows(third, "SELECT v FROM t WHERE id = 200"));
    }

    @Test
    @DisplayName("A sequence value stored by a committed row is not issued again after a crash, though NEXT VALUE FOR is not transactional")
    void sequenceValueOfCommittedRowSurvivesCrash() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id BIGINT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "CREATE SEQUENCE s");
        autocommit(db, "INSERT INTO t (id, v) VALUES (0, 'seed')");
        List<String> handedOut = rows(db, "SELECT NEXT VALUE FOR s");
        autocommit(db, "INSERT INTO t (id, v) VALUES (NEXT VALUE FOR s, 'row')");

        // when
        db.simulateCrashForTest();
        SeonDatabase reopened = open();

        // then
        assertEquals(List.of("1"), handedOut);
        assertEquals(List.of("0:seed", "2:row"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(List.of("3"), rows(reopened, "SELECT NEXT VALUE FOR s"));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("crash", dir.resolve("db"), 8);
        opened.add(db);
        return db;
    }

    private static void seed(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        Transaction tx = db.beginTransaction();
        insertRange(db, tx, "t", 1, SEED_ROWS, "base");
        db.commit(tx);
    }

    private static List<String> seedRows() {
        List<String> expected = new ArrayList<>();
        for (int id = 1; id <= SEED_ROWS; id++) {
            expected.add(id + ":" + payload("base", id));
        }
        return expected;
    }

    private static void armCrash(SeonDatabase db, String crashPoint) {
        SeonDatabase.crashHookForTest(point -> {
            if (crashPoint.equals(point)) {
                SeonDatabase.crashHookForTest(null);
                db.simulateCrashForTest();
                throw new IllegalStateException("simulated crash at " + point);
            }
        });
    }
}
