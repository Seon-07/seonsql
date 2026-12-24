package com.seon.seonsql.engine;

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
import static com.seon.seonsql.engine.EngineTestSupport.insertRange;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InterruptedIoTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        Thread.interrupted();
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("A writer whose interrupt flag is set keeps the WAL and the data file usable and still sees the flag afterwards")
    void interruptedWriterKeepsFilesUsable() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(200))");
        Transaction seed = db.beginTransaction();
        insertRange(db, seed, "t", 1, 300, "base");
        db.commit(seed);
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE t SET v = 'locked' WHERE id = 1");

        // when
        Thread.currentThread().interrupt();
        String countInTx;
        boolean flagKept;
        try {
            exec(db, tx, "UPDATE t SET v = 'changed' WHERE id <= 300");
            insertRange(db, tx, "t", 301, 400, "new");
            countInTx = exec(db, tx, "SELECT COUNT(*) FROM t").getRows().get(0)[0].asString();
            db.commit(tx);
            flagKept = Thread.currentThread().isInterrupted();
        } finally {
            Thread.interrupted();
        }
        boolean poisoned = db.isPoisoned();
        List<String> countAfterCommit = rows(db, "SELECT COUNT(*) FROM t");
        db.close();
        SeonDatabase reopened = open();

        // then
        assertTrue(flagKept);
        assertFalse(poisoned);
        assertEquals("400", countInTx);
        assertEquals(List.of("400"), countAfterCommit);
        assertEquals(List.of("400"), rows(reopened, "SELECT COUNT(*) FROM t"));
        assertEquals(List.of("changed"), rows(reopened, "SELECT v FROM t WHERE id = 7"));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("interrupt", dir.resolve("db"), 8);
        opened.add(db);
        return db;
    }
}
