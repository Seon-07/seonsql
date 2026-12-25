package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DefectReviewFixTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        System.clearProperty("seonsql.walCheckpointBytes");
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("CR6-1 DROP CONSTRAINT with the internal __pk or column UNIQUE name leaves the key trees in place")
    void dropConstraintKeepsInternalKeyTrees() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, code INT UNIQUE)");
        autocommit(db, "INSERT INTO t (id, code) VALUES (5, 50)");

        // when
        autocommit(db, "ALTER TABLE t DROP CONSTRAINT IF EXISTS __pk");
        autocommit(db, "ALTER TABLE t DROP CONSTRAINT IF EXISTS __uq_code");
        long scansBefore = db.getFullScanCount();
        List<String> byId = rows(db, "SELECT id, code FROM t WHERE id = 5");
        List<String> byCode = rows(db, "SELECT id, code FROM t WHERE code = 50");
        long scans = db.getFullScanCount() - scansBefore;
        SeonSqlException duplicateId = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "INSERT INTO t (id, code) VALUES (5, 51)"));
        SeonSqlException duplicateCode = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "INSERT INTO t (id, code) VALUES (6, 50)"));
        SeonSqlException dropPk = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "ALTER TABLE t DROP CONSTRAINT __pk"));
        SeonSqlException dropUnique = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "ALTER TABLE t DROP CONSTRAINT __uq_code"));

        // then
        assertEquals(SqlState.UNDEFINED_OBJECT, dropPk.getSqlState());
        assertEquals(SqlState.UNDEFINED_OBJECT, dropUnique.getSqlState());
        assertEquals(SqlState.UNIQUE_VIOLATION, duplicateId.getSqlState());
        assertEquals(SqlState.UNIQUE_VIOLATION, duplicateCode.getSqlState());
        assertEquals(List.of("5:50"), byId);
        assertEquals(List.of("5:50"), byCode);
        assertEquals(0, scans, "a key lookup fell back to a full scan, so a key tree is gone");
    }

    @Test
    @DisplayName("CR6-2 UPDATE checks a self reference at statement end, whatever the physical row order")
    void updateChecksSelfReferenceAtStatementEnd() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE fwd (id INT PRIMARY KEY, parent_id INT, FOREIGN KEY (parent_id) REFERENCES fwd(id))");
        autocommit(db, "CREATE TABLE rev (id INT PRIMARY KEY, parent_id INT, FOREIGN KEY (parent_id) REFERENCES rev(id))");
        autocommit(db, "INSERT INTO fwd (id, parent_id) VALUES (1, NULL), (2, 1)");
        autocommit(db, "INSERT INTO rev (id, parent_id) VALUES (2, 1), (1, NULL)");

        // when
        autocommit(db, "UPDATE fwd SET id = id + 100, parent_id = parent_id + 100");
        autocommit(db, "UPDATE rev SET id = id + 100, parent_id = parent_id + 100");
        SeonSqlException dangling = assertThrows(SeonSqlException.class,
                () -> autocommit(db, "UPDATE rev SET parent_id = 999 WHERE id = 102"));

        // then
        assertEquals(List.of("102:101"), rows(db, "SELECT id, parent_id FROM fwd WHERE parent_id IS NOT NULL"));
        assertEquals(List.of("102:101"), rows(db, "SELECT id, parent_id FROM rev WHERE parent_id IS NOT NULL"));
        assertEquals(List.of("101", "102"), rows(db, "SELECT id FROM rev ORDER BY id"));
        assertEquals(SqlState.FOREIGN_KEY_VIOLATION, dangling.getSqlState());
    }

    @Test
    @DisplayName("CR6-3 a WAL over seonsql.walCheckpointBytes is checkpointed at rollback too, so rollbacks alone do not grow it")
    void rollbacksCheckpointLargeWal() throws IOException {
        // given
        System.setProperty("seonsql.walCheckpointBytes", "4096");
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(10))");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 'a')");

        // when
        for (int i = 0; i < 40; i++) {
            Transaction tx = db.beginTransaction();
            exec(db, tx, "INSERT INTO t (id, v) VALUES (" + (i + 10) + ", 'x')");
            db.rollback(tx);
        }
        long walSize = Files.size(dir.resolve("db.wal"));
        db.close();
        SeonDatabase reopened = open();

        // then
        assertTrue(walSize < 4 * 4096, "WAL kept " + walSize + " bytes after 40 rollbacks");
        assertEquals(List.of("1:a"), rows(reopened, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("CR6-6 a stored DECIMAL beyond the entry range does not stop the database from opening or reading it")
    void storedDecimalBeyondRangeStaysReadable() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, d DECIMAL)");
        autocommit(db, "INSERT INTO t (id, d) VALUES (1, 1.5)");
        TableMetadata meta = db.getCatalog().getTable("t");
        byte[] whole = RowCodec.encode(new Value[]{Value.ofInt(2), Value.ofDecimal(new BigDecimal("0.1"))}, meta.getColumns());
        // the DECIMAL is the last field: length, scale, one unscaled byte
        byte[] row = Arrays.copyOf(whole, whole.length + 1);
        int at = RowCodec.putVarint(row, whole.length - 2, 2 * (Value.MAX_DECIMAL_EXPONENT + 5) - 1);
        row[at] = 1;
        db.getTableHeap("t").insert(row);
        db.close();

        // when
        SeonDatabase reopened = open();
        List<String> ids = rows(reopened, "SELECT id FROM t ORDER BY id");
        List<String> stored = rows(reopened, "SELECT d FROM t WHERE id = 2");

        // then
        assertEquals(List.of("1", "2"), ids);
        assertEquals(1, stored.size());
        assertEquals(0, new BigDecimal(stored.get(0)).compareTo(BigDecimal.ONE.scaleByPowerOfTen(Value.MAX_DECIMAL_EXPONENT + 5)));
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("cr6", dir.resolve("db"), 16);
        opened.add(db);
        return db;
    }
}
