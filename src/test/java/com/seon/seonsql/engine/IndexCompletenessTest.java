package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.index.BPlusTree;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every index has exactly one entry for every live row, whatever is NULL in its key. */
class IndexCompletenessTest {
    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private final Random random = new Random(20261223);
    private SeonDatabase db;
    private int nextId;

    @AfterEach
    void tearDown() {
        for (SeonDatabase each : opened) {
            each.close();
        }
    }

    @Test
    @DisplayName("무작위 변경, 롤백, 문장 롤백, DDL 과 그 롤백, 닫았다 열기, 크래시 뒤에도 인덱스 항목 수는 살아 있는 행 수와 같다")
    void entriesMatchLiveRows() {
        open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, st INT NOT NULL, del INT, code INT UNIQUE, v VARCHAR(200))");
        for (String index : List.of("INDEX ix_st ON t (st)", "INDEX ix_del ON t (del)", "INDEX ix_std ON t (st, del)",
                "UNIQUE INDEX ux_dc ON t (del, code)", "INDEX ix_dvs ON t (del, v, st)")) {
            autocommit(db, "CREATE " + index);
        }
        int failedStatements = 0;
        int crashes = 0;
        for (int round = 0; round < 80; round++) {
            SeonDatabase before = db;
            Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
            List<String> seenByOld = contents(old);
            Transaction tx = db.beginTransaction();
            boolean isAltering = round % 5 == 4;
            for (int i = 0; i < 12; i++) {
                if (isAltering && i == 6) {
                    exec(db, tx, "ALTER TABLE t ADD COLUMN c" + round + " INT" + (random.nextBoolean() ? " DEFAULT 7" : ""));
                    exec(db, tx, "CREATE INDEX ix_c" + round + " ON t (c" + round + ", del)");
                }
                failedStatements += change(tx) ? 0 : 1;
                if (i % 4 == 0) {
                    contents(tx);
                }
            }
            if (!isAltering) {
                assertEquals(seenByOld, contents(old));
            }
            int end = random.nextInt(8);
            if (end < 3) {
                db.rollback(tx);
            } else if (end < 7) {
                db.commit(tx);
            }
            if (end > 5) {
                // 7: with the transaction still open
                crashes++;
                db.simulateCrashForTest();
                open();
            } else {
                assertEquals(seenByOld, contents(old));
                before.commit(old);
            }
            assertComplete("t");
            if (random.nextInt(6) == 0) {
                db.close();
                open();
                assertComplete("t");
            }
        }
        assertTrue(failedStatements > 20 && crashes > 5, failedStatements + " failed statements, " + crashes + " crashes");
        assertTrue(Integer.parseInt(rows(db, "SELECT COUNT(*) FROM t").get(0)) > 50);
    }

    @Test
    @DisplayName("NOT NULL 이 되고, 컬럼과 제약이 생기고 없어져도 모든 행이 모든 인덱스에 있다")
    void alterKeepsEntries() {
        open();
        autocommit(db, "CREATE TABLE z (k INT, v INT)");
        autocommit(db, "CREATE INDEX ix_vk ON z (v, k)");
        autocommit(db, "INSERT INTO z VALUES (NULL, 1), (NULL, NULL), (1, NULL), (2, 2), (3, 2)");
        assertComplete("z");
        Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        assertEquals(5, exec(db, old, "SELECT k FROM z").getRows().size());
        autocommit(db, "DELETE FROM z WHERE k IS NULL");
        autocommit(db, "ALTER TABLE z ADD PRIMARY KEY (k)");
        BPlusTree pk = db.getIndexesForTable("z").get("__pk");
        assertTrue(pk.size() == 5 && pk.hasNull(0), "the old snapshot still needs the deleted rows");
        db.commit(old);
        assertComplete("z");
        for (String alter : List.of("ALTER TABLE z ADD COLUMN w INT", "CREATE INDEX ix_wk ON z (w, k)",
                "ALTER TABLE z ADD CONSTRAINT uq_w UNIQUE (w)", "INSERT INTO z VALUES (4, 4, NULL), (5, NULL, 5), (6, NULL, NULL)",
                "ALTER TABLE z ADD COLUMN x INT DEFAULT 3", "UPDATE z SET w = NULL WHERE w = 5", "ALTER TABLE z DROP CONSTRAINT uq_w",
                "UPDATE z SET w = 1", "ALTER TABLE z DROP COLUMN x")) {
            autocommit(db, alter);
            assertComplete("z");
        }
        Transaction tx = db.beginTransaction();
        exec(db, tx, "UPDATE z SET w = NULL WHERE k > 2");
        exec(db, tx, "ALTER TABLE z ADD COLUMN y INT DEFAULT 1");
        exec(db, tx, "INSERT INTO z VALUES (7, NULL, NULL, NULL)");
        db.rollback(tx);
        assertComplete("z");
    }

    @Test
    @DisplayName("NULL 이 든 유일 키는 중복이 아니고 외래키 확인에도 걸리지 않는다")
    void nullKeysAreNeitherDuplicatesNorReferences() {
        open();
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, code INT UNIQUE)");
        autocommit(db, "CREATE TABLE c (id INT PRIMARY KEY, code INT, FOREIGN KEY (code) REFERENCES p (code))");
        autocommit(db, "CREATE INDEX ix_code ON c (code)");
        autocommit(db, "CREATE UNIQUE INDEX ux_code ON c (code, id)");
        autocommit(db, "INSERT INTO p VALUES (1, NULL), (2, NULL), (3, 30), (4, 40)");
        autocommit(db, "INSERT INTO c VALUES (1, NULL), (2, NULL), (3, 30)");
        autocommit(db, "DELETE FROM p WHERE id = 1");
        autocommit(db, "UPDATE p SET code = 20 WHERE id = 2");
        autocommit(db, "UPDATE p SET code = NULL WHERE id = 4");
        assertEquals(SqlState.FOREIGN_KEY_VIOLATION, failureOf("DELETE FROM p WHERE id = 3"));
        assertEquals(SqlState.FOREIGN_KEY_VIOLATION, failureOf("INSERT INTO c VALUES (4, 40)"));
        assertEquals(SqlState.UNIQUE_VIOLATION, failureOf("INSERT INTO p VALUES (5, NULL), (6, 30)"));
        assertComplete("p");
        assertComplete("c");

        // more deleted versions of one key than are read at once lie ahead of the row that still refers to it
        StringJoiner more = new StringJoiner(", ");
        for (int id = 100; id < 300; id++) {
            more.add("(" + id + ", 30)");
        }
        autocommit(db, "INSERT INTO c VALUES " + more);
        Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, old, "SELECT id FROM c");
        autocommit(db, "DELETE FROM c WHERE id >= 100");
        assertEquals(SqlState.FOREIGN_KEY_VIOLATION, failureOf("DELETE FROM p WHERE id = 3"));
        db.commit(old);
        assertComplete("c");
        assertEquals(List.of("2:20", "3:30", "4:null"), rows(db, "SELECT id, code FROM p ORDER BY id"));
    }

    @Test
    @DisplayName("시각이 섞인 java.sql.Date 가 들어와도 날짜만 남아 찾기, 중복 확인, 범위, 변경, 다시 열기가 맞는다")
    void dateDropsTimeOfDay() {
        open();
        autocommit(db, "CREATE TABLE e (d DATE PRIMARY KEY, n INT)");
        Value day = Value.ofDate(Date.valueOf("2026-03-05"));
        Value morning = Value.ofDate(new Date(Timestamp.valueOf("2026-03-05 09:30:00").getTime()));
        Value evening = Value.ofDate(new Date(Timestamp.valueOf("2026-03-05 21:15:00").getTime()));
        Value nextNoon = Value.ofDate(new Date(Timestamp.valueOf("2026-03-06 12:00:00").getTime()));

        run("INSERT INTO e VALUES (?, 1)", morning);
        assertEquals(1, run("SELECT n FROM e WHERE d = ?", day).getRows().size());
        SeonSqlException duplicate = assertThrows(SeonSqlException.class, () -> run("INSERT INTO e VALUES (?, 2)", evening));
        assertEquals(SqlState.UNIQUE_VIOLATION, duplicate.getSqlState());
        assertEquals(1, run("SELECT n FROM e WHERE d <= ?", day).getRows().size());
        assertEquals(0, run("SELECT n FROM e WHERE d < ?", evening).getRows().size());
        assertComplete("e");
        db.close();
        open();
        assertEquals(1, run("SELECT n FROM e WHERE d = ?", evening).getRows().size());

        run("UPDATE e SET d = ? WHERE d = ?", nextNoon, day);
        assertEquals(0, run("SELECT n FROM e WHERE d <= ?", evening).getRows().size());
        run("INSERT INTO e VALUES (?, 2)", evening);
        run("DELETE FROM e WHERE d = ?", morning);
        run("INSERT INTO e VALUES (?, 3)", morning);
        assertEquals(List.of("3", "1"), rows(db, "SELECT n FROM e ORDER BY d"));
        assertComplete("e");
        db.close();
        open();
        assertComplete("e");
    }

    private QueryResult run(String sql, Value... params) {
        Transaction tx = db.beginTransaction();
        try {
            QueryResult result = new QueryExecutor(db).executeSql(sql, tx, List.of(params));
            db.commit(tx);
            return result;
        } catch (SeonSqlException e) {
            db.rollback(tx);
            throw e;
        }
    }

    private void open() {
        db = new SeonDatabase("complete", dir.resolve("db"), 64);
        opened.add(db);
    }

    /** @return false when the statement failed on a duplicate key and was rolled back alone */
    private boolean change(Transaction tx) {
        int id = random.nextInt(nextId + 1);
        String del = random.nextInt(5) == 0 ? String.valueOf(random.nextInt(4)) : "NULL";
        String sql = switch (random.nextInt(8)) {
            case 0, 1, 2 -> {
                StringJoiner values = new StringJoiner(", ");
                for (int i = random.nextInt(4); i >= 0; i--) {
                    values.add("(" + nextId++ + ", 1, " + del + ", " + (random.nextInt(3) == 0 ? nextId : "NULL") + ", '"
                            + "v".repeat(random.nextInt(random.nextInt(20) == 0 ? 190 : 9)) + "')");
                }
                yield "INSERT INTO t (id, st, del, code, v) VALUES " + values + (random.nextInt(4) == 0 ? ", (" + id + ", 1, NULL, NULL, NULL)" : "");
            }
            case 3 -> "UPDATE t SET del = " + del + " WHERE id BETWEEN " + id + " AND " + (id + 8);
            case 4 -> "UPDATE t SET code = " + id + ", v = NULL WHERE id BETWEEN " + id + " AND " + (id + 3);
            case 5 -> "UPDATE t SET st = " + (1 + random.nextInt(2) * random.nextInt(2)) + ", code = NULL WHERE id > " + (nextId - 9);
            case 6 -> "DELETE FROM t WHERE id BETWEEN " + id + " AND " + (id + 3);
            default -> "UPDATE t SET v = 'w' WHERE id = " + id;
        };
        try {
            exec(db, tx, sql);
            return true;
        } catch (SeonSqlException e) {
            assertEquals(SqlState.UNIQUE_VIOLATION, e.getSqlState(), sql);
            return false;
        }
    }

    /** Reads what tx sees, and compares reads in index order with a sort of all rows. */
    private List<String> contents(Transaction tx) {
        for (String order : List.of("del", "del DESC", "st, del", "st DESC, del DESC", "del, code")) {
            String select = "SELECT " + order.replace(" DESC", "") + " FROM t ORDER BY ";
            assertEquals(read(tx, select + order.replace("del", "del + 0") + " LIMIT 40"), read(tx, select + order + " LIMIT 40"), order);
        }
        for (String column : List.of("id", "st", "del", "code")) {
            String ends = "SELECT MIN(#), MAX(#) FROM t";
            assertEquals(read(tx, ends.replace("#", column + " + 0")), read(tx, ends.replace("#", column)), column);
        }
        List<String> all = read(tx, "SELECT id, st, del, code, v FROM t ORDER BY id + 0");
        assertEquals(List.of("[" + all.size() + "]"), read(tx, "SELECT COUNT(*) FROM t"));
        return all;
    }

    private List<String> read(Transaction tx, String sql) {
        return exec(db, tx, sql).getRows().stream().map(Arrays::toString).toList();
    }

    private SqlState failureOf(String sql) {
        return assertThrows(SeonSqlException.class, () -> autocommit(db, sql)).getSqlState();
    }

    private void assertComplete(String table) {
        db.runMvccGc();
        TableMetadata meta = db.getCatalog().getTable(table);
        List<TableHeap.HeapRow> live = db.getTableHeap(table).scanAll();
        long hits = db.getIndexHitCount();
        assertEquals(rows(db, "SELECT COUNT(*) FROM " + table), List.of(String.valueOf(live.size())));
        assertEquals(1, db.getIndexHitCount() - hits, "COUNT(*) without a scan once nothing waits for GC");
        for (IndexDefinition def : db.collectEffectiveIndexes(meta)) {
            BPlusTree tree = db.getIndexesForTable(table).get(def.getName().toLowerCase());
            Set<RecordId> found = new HashSet<>(tree.scanAll());
            assertEquals(live.size(), tree.size(), def.getName());
            assertEquals(live.size(), found.size(), def.getName());
            boolean[] hasNull = new boolean[def.getColumns().size()];
            for (TableHeap.HeapRow row : live) {
                IndexKey key = db.extractIndexKey(meta, def, RowCodec.decode(row.data(), meta.getColumns()));
                assertTrue(tree.get(key).contains(row.rid()), () -> def.getName() + " " + key);
                for (int i = 0; i < hasNull.length; i++) {
                    hasNull[i] |= key.getValues()[i].isNull();
                }
            }
            for (int i = 0; i < hasNull.length; i++) {
                assertEquals(hasNull[i], tree.hasNull(i), def.getName());
            }
        }
    }
}
