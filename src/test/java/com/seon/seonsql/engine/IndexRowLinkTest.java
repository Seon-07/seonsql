package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.IndexDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Indexes read their keys from the rows, so an entry must never outlive its row, whatever undoes or moves the row. */
class IndexRowLinkTest {
    private static final Set<SqlState> EXPECTED = EnumSet.of(SqlState.UNIQUE_VIOLATION, SqlState.DEADLOCK_DETECTED,
            SqlState.LOCK_TIMEOUT, SqlState.SERIALIZATION_FAILURE);

    @TempDir
    Path dir;

    @Test
    @DisplayName("롤백, 문장 실패, GC, ALTER, 인덱스 DDL 과 그 롤백이 섞여도 인덱스로 읽은 결과가 전체 읽기와 같고 내부 오류가 없다")
    void lookupsWhileRowsComeAndGo() throws InterruptedException {
        SeonDatabase db = new SeonDatabase("links", dir.resolve("db"), 24);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicInteger compared = new AtomicInteger();
        AtomicInteger changedSchemas = new AtomicInteger();
        try {
            autocommit(db, "CREATE TABLE t (pad INT, id INT PRIMARY KEY, uid VARCHAR(40) UNIQUE, grp INT, note VARCHAR(300))");
            autocommit(db, "CREATE INDEX ix_grp ON t (grp)");
            autocommit(db, "CREATE INDEX ix_note ON t (grp, note)");
            for (int from = 0; from < 1000; from += 100) {
                StringJoiner values = new StringJoiner(", ");
                for (int id = from; id < from + 100; id++) {
                    values.add("(0, " + id + ", '" + uid(id) + "', " + id % 40 + ", '" + "n".repeat(id % 200) + "')");
                }
                autocommit(db, "INSERT INTO t (pad, id, uid, grp, note) VALUES " + values);
            }
            autocommit(db, "INSERT INTO t (id, grp) VALUES (2001, 1), (2002, 2), (2003, 3)");
            List<Thread> threads = new ArrayList<>();
            for (int w = 0; w < 3; w++) {
                Random random = new Random(w);
                threads.add(repeat(failures, isDone, i -> write(db, random)));
            }
            for (int r = 0; r < 2; r++) {
                Random random = new Random(100 + r);
                threads.add(repeat(failures, isDone, i -> compared.addAndGet(compare(db, random))));
            }
            threads.add(repeat(failures, isDone, i -> db.runMvccGc()));
            Random random = new Random(200);
            threads.add(repeat(failures, isDone, i -> changedSchemas.addAndGet(changeSchema(db, random))));
            for (int waited = 0; waited < 300 && failures.isEmpty() && (waited < 40 || changedSchemas.get() < 40 || compared.get() < 400); waited++) {
                Thread.sleep(100);
            }
            isDone.set(true);
            for (Thread thread : threads) {
                thread.join(60_000);
            }
            assertEquals(List.of(), failures);
            assertTrue(compared.get() >= 400 && changedSchemas.get() >= 40, compared + " lookups, " + changedSchemas + " schema changes");
            db.runMvccGc();
            int live = Integer.parseInt(rows(db, "SELECT COUNT(*) FROM t WHERE id + 0 >= 0").get(0));
            for (IndexDefinition def : db.collectEffectiveIndexes(db.getCatalog().getTable("t"))) {
                assertEquals(live, db.getIndexesForTable("t").get(def.getName().toLowerCase()).size(), def.getName());
            }
        } finally {
            isDone.set(true);
            db.close();
        }
    }

    private static Thread repeat(List<Throwable> failures, AtomicBoolean isDone, IntConsumer step) {
        Thread thread = new Thread(() -> {
            for (int i = 0; !isDone.get(); i++) {
                try {
                    step.accept(i);
                } catch (SeonSqlException e) {
                    if (!EXPECTED.contains(e.getSqlState())) {
                        failures.add(e);
                    }
                } catch (RuntimeException | Error e) {
                    failures.add(e);
                }
            }
        });
        thread.start();
        return thread;
    }

    private static String uid(int id) {
        return new UUID(id * 0x9E3779B97F4A7C15L, id).toString();
    }

    private static void write(SeonDatabase db, Random random) {
        Transaction tx = db.beginTransaction();
        try {
            for (int i = 0; i < 4; i++) {
                int id = random.nextInt(1300);
                String sql = switch (random.nextInt(5)) {
                    case 0 -> "DELETE FROM t WHERE id = " + id;
                    case 1 -> "UPDATE t SET grp = " + random.nextInt(40) + " WHERE uid = '" + uid(id) + "'";
                    case 2 -> "UPDATE t SET note = '" + "m".repeat(random.nextInt(250)) + "' WHERE id BETWEEN " + id + " AND " + (id + 3);
                    // the second row often exists already, which undoes the first one
                    case 3 -> "INSERT INTO t (id, uid, grp) VALUES (" + (5000 + random.nextInt(100_000)) + ", NULL, 1), ("
                            + id + ", '" + uid(id) + "', 2)";
                    default -> "INSERT INTO t (id, uid, grp, note) VALUES (" + id + ", '" + uid(id) + "', " + id % 40 + ", 'new')";
                };
                try {
                    exec(db, tx, sql);
                } catch (SeonSqlException e) {
                    if (e.getSqlState() != SqlState.UNIQUE_VIOLATION) {
                        throw e;
                    }
                }
            }
            if (random.nextInt(3) != 0) {
                db.commit(tx);
            }
        } finally {
            db.rollback(tx);
        }
    }

    /** @return number of lookups whose result was the same as that of a full scan */
    private static int compare(SeonDatabase db, Random random) {
        Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        try {
            for (int i = 0; i < 4; i++) {
                int grp = random.nextInt(40);
                String uid = uid(random.nextInt(1300));
                assertEquals(read(db, tx, "SELECT id FROM t WHERE grp + 0 = " + grp + " ORDER BY id + 0"),
                        read(db, tx, "SELECT id FROM t WHERE grp = " + grp + " ORDER BY id + 0"));
                assertEquals(read(db, tx, "SELECT id, grp FROM t WHERE uid || '' = '" + uid + "'"),
                        read(db, tx, "SELECT id, grp FROM t WHERE uid = '" + uid + "'"));
            }
            return 8;
        } finally {
            db.rollback(tx);
        }
    }

    private static int changeSchema(SeonDatabase db, Random random) {
        Transaction tx = db.beginTransaction();
        try {
            // rows no writer touches: one waiting for them would hold up the DDL until its timeout
            exec(db, tx, "UPDATE t SET grp = grp + 1, note = 'changed' WHERE id BETWEEN 2001 AND 2003");
            switch (random.nextInt(4)) {
                case 0 -> exec(db, tx, "DROP INDEX ix_grp");
                case 1 -> exec(db, tx, "CREATE INDEX ix_more ON t (note, grp)");
                case 2 -> exec(db, tx, "ALTER TABLE t DROP COLUMN pad");
                default -> {
                    exec(db, tx, "ALTER TABLE t ADD COLUMN extra VARCHAR(100) DEFAULT '" + "e".repeat(80) + "'");
                    exec(db, tx, "DELETE FROM t WHERE id BETWEEN 30 AND 40");
                    if (random.nextBoolean()) {
                        exec(db, tx, "ALTER TABLE t DROP COLUMN extra");
                        db.commit(tx);
                    }
                }
            }
            return 1;
        } finally {
            db.rollback(tx);
        }
    }

    private static List<String> read(SeonDatabase db, Transaction tx, String sql) {
        return exec(db, tx, sql).getRows().stream().map((Value[] row) -> Arrays.toString(row)).toList();
    }

    @Test
    @DisplayName("키 앞의 컬럼을 지워도 예전 스냅숏은 그 전에 지워진 행을 인덱스로 찾는다")
    void deletedRowsKeepTheirKeysThroughAlter() {
        SeonDatabase db = new SeonDatabase("dead", dir.resolve("db"), 16);
        try {
            autocommit(db, "CREATE TABLE d (a VARCHAR(300), code INT, b VARCHAR(10), uid VARCHAR(40) UNIQUE)");
            autocommit(db, "CREATE INDEX ix_code ON d (code)");
            for (int i = 0; i < 300; i++) {
                autocommit(db, "INSERT INTO d VALUES ('" + "a".repeat(i) + "', " + i % 30 + ", 'b', '" + uid(i) + "')");
            }
            Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
            assertEquals(10, read(db, old, "SELECT uid FROM d WHERE code = 7").size());
            autocommit(db, "DELETE FROM d WHERE code < 15");
            for (String ddl : List.of("ALTER TABLE d DROP COLUMN a", "ALTER TABLE d ADD COLUMN c VARCHAR(400) DEFAULT '" + "c".repeat(300) + "'",
                    "ALTER TABLE d DROP COLUMN b")) {
                Transaction undone = db.beginTransaction();
                exec(db, undone, "DELETE FROM d WHERE code = 20");
                exec(db, undone, ddl);
                exec(db, undone, "INSERT INTO d (code, uid) VALUES (7, 'new')");
                db.rollback(undone);
                autocommit(db, ddl);
                for (int i = 0; i < 300; i += 7) {
                    assertEquals(List.of("[" + i % 30 + "]"), read(db, old, "SELECT code FROM d WHERE uid = '" + uid(i) + "'"), ddl);
                }
                assertEquals(10, read(db, old, "SELECT uid FROM d WHERE code = 7").size(), ddl);
                assertEquals(List.of(), rows(db, "SELECT uid FROM d WHERE code = 7"), ddl);
                assertEquals(10, rows(db, "SELECT uid FROM d WHERE code = 20").size(), ddl);
            }
            db.commit(old);
            db.runMvccGc();
            assertEquals(150, db.getIndexesForTable("d").get("ix_code").size());
        } finally {
            db.close();
        }
    }

    @Test
    @DisplayName("짝 없는 서로게이트는 어느 길로 들어와도 인덱스와 행에 같은 글자로 저장되어, 지우거나 되돌리면 항목도 사라진다")
    void loneSurrogateIsTheSameInIndexAndRow() {
        SeonDatabase db = new SeonDatabase("lone", dir.resolve("db"), 16);
        try {
            autocommit(db, "CREATE TABLE s (id INT PRIMARY KEY, v VARCHAR(10) DEFAULT '\uDC00d')");
            autocommit(db, "CREATE INDEX ix_v ON s (v)");
            autocommit(db, "INSERT INTO s VALUES (1, 'b'), (2, '\uD800'), (3, 'x\uD83Dy')");
            autocommit(db, "INSERT INTO s (id) VALUES (4)");
            autocommit(db, "INSERT INTO s VALUES (5, '\uD83D\uDE00')");
            autocommit(db, "UPDATE s SET v = '\uDE00\uD83D' WHERE id = 1");
            autocommit(db, "ALTER TABLE s ADD COLUMN w VARCHAR(10) DEFAULT '\uD800w'");
            autocommit(db, "CREATE INDEX ix_w ON s (w)");
            Transaction undone = db.beginTransaction();
            exec(db, undone, "INSERT INTO s VALUES (6, '\uD800\uD800', '\uD800')");
            db.rollback(undone);
            assertEquals(List.of("1:??:?w", "2:?:?w", "3:x?y:?w", "4:?d:?w", "5:\uD83D\uDE00:?w"), rows(db, "SELECT id, v, w FROM s ORDER BY id"));
            for (String stored : List.of("1:??", "2:?", "3:x?y", "4:?d", "5:\uD83D\uDE00")) {
                assertEquals(List.of(stored), rows(db, "SELECT id, v FROM s WHERE v = '" + stored.substring(2) + "'"));
            }

            autocommit(db, "DELETE FROM s WHERE id < 5");
            for (String gone : List.of("\uD800", "?", "\uDE00\uD83D", "??", "\uDC00d", "x\uD83Dy", "\uD800\uD800")) {
                assertEquals(List.of(), rows(db, "SELECT id FROM s WHERE v = '" + gone + "'"));
            }
            db.runMvccGc();
            for (IndexDefinition def : db.collectEffectiveIndexes(db.getCatalog().getTable("s"))) {
                assertEquals(1, db.getIndexesForTable("s").get(def.getName().toLowerCase()).size(), def.getName());
            }
        } finally {
            db.close();
        }
    }

    @Test
    @DisplayName("외래 키는 저장될 글자로 부모를 찾고, 짝 없는 서로게이트가 든 새 키도 자식에게 저장된 글자로 전해진다")
    void loneSurrogateInForeignKey() {
        SeonDatabase db = new SeonDatabase("lone", dir.resolve("db"), 16);
        try {
            autocommit(db, "CREATE TABLE p (k VARCHAR(10) PRIMARY KEY)");
            autocommit(db, "CREATE TABLE c (id INT PRIMARY KEY, k VARCHAR(10) REFERENCES p (k) ON UPDATE CASCADE ON DELETE CASCADE)");
            autocommit(db, "CREATE INDEX ix_k ON c (k)");
            autocommit(db, "INSERT INTO p VALUES ('b'), ('a\uD800')");
            autocommit(db, "INSERT INTO c VALUES (1, 'b'), (2, 'a\uD800'), (3, 'a?')");
            autocommit(db, "UPDATE p SET k = 'c\uD800' WHERE k = 'b'");
            assertEquals(List.of("1:c?", "2:a?", "3:a?"), rows(db, "SELECT id, k FROM c ORDER BY id"));
            assertEquals(List.of("1"), rows(db, "SELECT id FROM c WHERE k = 'c?'"));
            autocommit(db, "DELETE FROM p WHERE k = 'a?'");
            assertEquals(List.of("1:c?"), rows(db, "SELECT id, k FROM c ORDER BY k"));
        } finally {
            db.close();
        }
    }

    @Test
    @DisplayName("유일 인덱스에서 저장하면 같아지는 두 글자는 넣을 때 23505 이고, 그 뒤 다시 열린다")
    void loneSurrogateIsADuplicateOfItsReplacement() {
        SeonDatabase db = new SeonDatabase("lone", dir.resolve("db"), 16);
        try {
            autocommit(db, "CREATE TABLE u (id INT PRIMARY KEY, v VARCHAR(10) UNIQUE)");
            autocommit(db, "INSERT INTO u VALUES (1, '?')");
            for (String same : List.of("INSERT INTO u VALUES (2, '\uD800')", "INSERT INTO u VALUES (2, 'a\uD800'), (3, 'a\uDC00')")) {
                SeonSqlException e = assertThrows(SeonSqlException.class, () -> autocommit(db, same));
                assertEquals(SqlState.UNIQUE_VIOLATION, e.getSqlState());
            }
        } finally {
            db.close();
        }
        try (SeonDatabase reopened = new SeonDatabase("lone", dir.resolve("db"), 16)) {
            assertEquals(List.of("1:?"), rows(reopened, "SELECT id, v FROM u"));
        }
    }

    @Test
    @DisplayName("버퍼 풀이 8쪽뿐이어도 넣고, 다시 열고, 찾는 결과가 맞다")
    void tinyBufferPool() {
        for (int opening = 0; opening < 3; opening++) {
            SeonDatabase db = new SeonDatabase("tiny", dir.resolve("db"), 8);
            try {
                if (opening == 0) {
                    autocommit(db, "CREATE TABLE s (id INT PRIMARY KEY, uid VARCHAR(40) UNIQUE, st VARCHAR(10), body VARCHAR(5000))");
                    autocommit(db, "CREATE INDEX ix_st ON s (st)");
                }
                Transaction tx = db.beginTransaction();
                for (int i = opening * 700; i < opening * 700 + 700; i++) {
                    int id = i * 7919 % 2100;
                    exec(db, tx, "INSERT INTO s VALUES (" + id + ", '" + uid(id) + "', '" + (id % 3 == 0 ? "PAID" : "READY") + "', '"
                            + "b".repeat(id % 50 == 0 ? 4500 : id % 300) + "')");
                }
                db.commit(tx);
                int count = 0;
                for (int id = 0; id < 2100; id++) {
                    List<String> byId = rows(db, "SELECT uid FROM s WHERE id = " + id);
                    assertEquals(byId.isEmpty() ? List.of() : List.of(String.valueOf(id)), rows(db, "SELECT id FROM s WHERE uid = '" + uid(id) + "'"));
                    count += byId.size();
                }
                assertEquals(700 * (opening + 1), count);
                assertEquals(rows(db, "SELECT COUNT(*) FROM s WHERE st || '' = 'PAID'"), rows(db, "SELECT COUNT(*) FROM s WHERE st = 'PAID'"));
            } finally {
                db.close();
            }
        }
    }
}
