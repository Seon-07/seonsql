package com.seon.seonsql.storage;

import com.seon.seonsql.engine.QueryExecutor;
import com.seon.seonsql.engine.QueryResult;
import com.seon.seonsql.engine.SeonDatabase;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DataFileSyncFailureTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        FileDiskManager.injectSyncFaultForTest(false);
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("CR4-3: a failed data file fsync in a checkpoint poisons the database, keeps the WAL and the dirty pages; reopen keeps the commits")
    void failedCheckpointSyncPoisonsDatabase() throws IOException {
        // given
        SeonDatabase db = open();
        run(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        run(db, "INSERT INTO t (id) VALUES (1), (2)");
        int pageId = db.getCatalog().getTable("t").pageIdAt(0);
        Path wal = dir.resolve("db.wal");
        long walBefore = Files.size(wal);
        FileDiskManager.injectSyncFaultForTest(true);

        // when
        SeonSqlException checkpoint = assertThrows(SeonSqlException.class, db::checkpoint);
        long walAfter = Files.size(wal);
        boolean poisoned = db.isPoisoned();
        BufferFrame frame = db.getBufferPool().fetchPage(pageId);
        boolean stillDirty = frame.isDirty();
        db.getBufferPool().unpinPage(pageId, false);
        SeonSqlException next = assertThrows(SeonSqlException.class, () -> run(db, "INSERT INTO t (id) VALUES (3)"));
        db.close();
        SeonDatabase reopened = open();

        // then
        assertEquals(SqlState.DATABASE_POISONED, checkpoint.getSqlState());
        assertTrue(poisoned);
        assertTrue(walBefore > 0);
        assertEquals(walBefore, walAfter);
        assertTrue(stillDirty);
        assertEquals(SqlState.DATABASE_POISONED, next.getSqlState());
        assertEquals(List.of("1", "2"), ids(reopened));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("data-sync-failure", dir.resolve("db"), 16);
        opened.add(db);
        return db;
    }

    private static QueryResult run(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        try {
            QueryResult result = new QueryExecutor(db).executeSql(sql, tx, List.of());
            db.commit(tx);
            return result;
        } catch (RuntimeException e) {
            db.rollback(tx);
            throw e;
        }
    }

    private static List<String> ids(SeonDatabase db) {
        List<String> ids = new ArrayList<>();
        for (Value[] row : run(db, "SELECT id FROM t ORDER BY id").getRows()) {
            ids.add(row[0].asString());
        }
        return ids;
    }
}
