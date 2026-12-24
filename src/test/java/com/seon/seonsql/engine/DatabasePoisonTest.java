package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatabasePoisonTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private final List<String> registryKeys = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase db : opened) {
            db.close();
        }
        for (String key : registryKeys) {
            DatabaseRegistry.closeAndRemove(key);
        }
    }

    @Test
    @DisplayName("A failed statement rollback poisons the database: later statements and commits are refused, reopen recovers")
    void failedStatementRestorePoisonsDatabase() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (2, 'b')");
        failNextRestore();

        // when
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 'c'), (1, 'dup')"));
        SeonDatabase.crashHookForTest(null);
        SeonSqlException nextStatement = assertThrows(SeonSqlException.class, () -> exec(db, tx, "SELECT id FROM t"));
        SeonSqlException commit = assertThrows(SeonSqlException.class, () -> db.commit(tx));
        SeonSqlException otherTx = assertThrows(SeonSqlException.class, () -> autocommit(db, "SELECT id FROM t"));
        boolean poisoned = db.isPoisoned();
        db.close();
        SeonDatabase reopened = open();

        // then
        assertTrue(poisoned);
        assertEquals(SqlState.DATABASE_POISONED, nextStatement.getSqlState());
        assertEquals(SqlState.DATABASE_POISONED, commit.getSqlState());
        assertEquals(SqlState.DATABASE_POISONED, otherTx.getSqlState());
        assertEquals(List.of("1:a"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A failed transaction rollback poisons the database and still hands back the writer permit")
    void failedRollbackPoisonsDatabase() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (2, 'b')");
        failNextRestore();

        // when
        assertThrows(IllegalStateException.class, () -> db.rollback(tx));
        SeonDatabase.crashHookForTest(null);
        LockHandle permit = db.getLockManager().tryAcquireWriterPermitNow();
        if (permit != null) {
            permit.release();
        }
        SeonSqlException next = assertThrows(SeonSqlException.class, () -> autocommit(db, "INSERT INTO t (id, v) VALUES (3, 'c')"));
        db.close();
        SeonDatabase reopened = open();

        // then
        assertNotNull(permit, "the writer permit must be released after a failed rollback");
        assertEquals(SqlState.DATABASE_POISONED, next.getSqlState());
        assertEquals(List.of("1:a"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("The registry replaces a poisoned file database with a reopened instance that replays the WAL")
    void registryReopensPoisonedFileDatabase() {
        // given
        String key = "poison-registry-file-" + dir.getFileName();
        Path basePath = dir.resolve("registry");
        SeonDatabase db = registryOpen(key, basePath);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        poisonByFailedStatementRollback(db);

        // when
        SeonDatabase reopened = registryOpen(key, basePath);

        // then
        assertTrue(db.isClosed());
        assertNotSame(db, reopened);
        assertFalse(reopened.isPoisoned());
        assertEquals(List.of("1:a"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("A poisoned in-memory database stays registered and keeps refusing work with the reason, since a reopen would drop its data")
    void registryKeepsPoisonedInMemoryDatabase() {
        // given
        String key = "poison-registry-mem-" + dir.getFileName();
        SeonDatabase db = registryOpen(key, null);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");
        poisonByFailedStatementRollback(db);

        // when
        SeonDatabase again = registryOpen(key, null);
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> autocommit(again, "SELECT id FROM t"));

        // then
        assertSame(db, again);
        assertEquals(SqlState.DATABASE_POISONED, refused.getSqlState());
        assertTrue(refused.getMessage().contains("In-memory database"), refused.getMessage());
        assertTrue(refused.getMessage().contains("statement rollback of transaction"), refused.getMessage());
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("poison", dir.resolve("db"), 16);
        opened.add(db);
        return db;
    }

    private SeonDatabase registryOpen(String key, Path basePath) {
        registryKeys.add(key);
        return DatabaseRegistry.getOrOpen(key, basePath);
    }

    private static void poisonByFailedStatementRollback(SeonDatabase db) {
        Transaction tx = db.beginTransaction();
        exec(db, tx, "INSERT INTO t (id, v) VALUES (2, 'b')");
        failNextRestore();
        assertThrows(SeonSqlException.class, () -> exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 'c'), (1, 'dup')"));
        SeonDatabase.crashHookForTest(null);
        assertTrue(db.isPoisoned());
    }

    private static void failNextRestore() {
        SeonDatabase.crashHookForTest(point -> {
            if ("restore.begin".equals(point)) {
                throw new IllegalStateException("injected restore failure");
            }
        });
    }
}
