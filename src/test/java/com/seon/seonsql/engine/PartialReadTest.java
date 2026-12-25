package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A statement that reads some columns of a row gives what it gives when it reads all of them. */
class PartialReadTest {
    /** Reads every column, for it has a subquery, and is always true. */
    private static final String ALL_COLUMNS = "EXISTS (SELECT 1 FROM one)";
    private static final String[] CONDITIONS = {
            "a > 50", "a = 7", "NOT a = 7", "a BETWEEN 10 AND 60", "a IS NULL", "s = 'PAID'", "s <> 'PAID'", "s LIKE '%1%'", "m >= 12.345",
            "m = 5", "m < 30.5", "ts >= '2026-01-05'", "ts < '2026-01-09 10:00:00'", "d = '2026-01-03'", "p = TRUE", "late > 3",
            "late IS NULL", "late IS NOT NULL", "extra = 'none'", "a + late > 20", "long IS NOT NULL", "id < 150", "id >= 40", "f > 1.5"
    };

    private final SeonDatabase db = new SeonDatabase("partial-read", null, 2000);

    @BeforeEach
    void setUp() {
        autocommit(db, "CREATE TABLE one (x INT)");
        autocommit(db, "INSERT INTO one VALUES (1)");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, a INT, s VARCHAR(20), m DECIMAL(10, 2), ts TIMESTAMP, d DATE, p BOOLEAN,"
                + " f DOUBLE, long VARCHAR(9000))");
        autocommit(db, "CREATE INDEX t_a ON t (a)");
        insert(0, 120, "");
        autocommit(db, "ALTER TABLE t ADD COLUMN late INT");
        autocommit(db, "ALTER TABLE t ADD COLUMN extra VARCHAR(10) DEFAULT 'none'");
        insert(120, 240, ", late, extra");
    }

    @AfterEach
    void tearDown() {
        db.close();
    }

    private void insert(int from, int to, String addedColumns) {
        Random random = new Random(from);
        for (int id = from; id < to; id++) {
            String added = addedColumns.isEmpty() ? "" : ", " + (id % 5 == 0 ? "NULL" : id % 9) + ", '" + (id % 3 == 0 ? "none" : "x") + "'";
            autocommit(db, "INSERT INTO t (id, a, s, m, ts, d, p, f, long" + addedColumns + ") VALUES (" + id + ", "
                    + (id % 7 == 0 ? "NULL" : random.nextInt(100)) + ", '" + (id % 4 == 0 ? "PAID" : "S-" + id) + "', "
                    + (id % 11 == 0 ? "NULL" : random.nextInt(6000) + ".5 / 100") + ", '2026-01-0" + (1 + id % 9) + " 10:00:00', '2026-01-0"
                    + (1 + id % 9) + "', " + (id % 2 == 0) + ", " + id + " / 50.0, "
                    + (id % 40 == 0 ? "'" + "long".repeat(1200) + "'" : id % 3 == 0 ? "NULL" : "'short'") + added + ")");
        }
    }

    private String run(Transaction tx, String sql) {
        try {
            return exec(db, tx, sql).getRows().stream()
                    .map(row -> List.of(row).stream().map(v -> v.isNull() ? "null" : v.asString()).collect(Collectors.joining(":")))
                    .collect(Collectors.joining("\n"));
        } catch (SeonSqlException e) {
            return e.toString();
        }
    }

    @Test
    @DisplayName("Rows from before ADD COLUMN, long rows, versions of an older snapshot and own changes")
    void sameRowsAsReadingAllColumns() {
        // given
        Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        run(old, "SELECT id FROM t");
        autocommit(db, "UPDATE t SET a = 7, long = 'changed' WHERE id >= 100 AND id < 130");
        autocommit(db, "DELETE FROM t WHERE id >= 30 AND id < 60");
        Transaction own = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        run(own, "UPDATE t SET s = 'PAID', late = 5 WHERE id < 20");
        run(own, "DELETE FROM t WHERE id > 230");
        Random random = new Random(4);
        String[] selects = {
                "SELECT s FROM t x WHERE %s", "SELECT a, UPPER(s), long FROM t x WHERE %s ORDER BY m, id", "SELECT COUNT(*) FROM t x WHERE %s",
                "SELECT SUM(a), MAX(m), MIN(late) FROM t x WHERE %s", "SELECT * FROM t x WHERE %s",
                "SELECT p, COUNT(*), SUM(late) FROM t x WHERE %s GROUP BY p HAVING COUNT(id) > 2 ORDER BY p",
                "SELECT s FROM t x WHERE %s ORDER BY id LIMIT 9", "SELECT extra FROM t x WHERE %s ORDER BY id DESC",
                "SELECT a FROM t x WHERE %s ORDER BY a LIMIT 9",
                "SELECT x.s, y.m FROM t x JOIN t y ON x.a = y.a WHERE %s", "SELECT y.late FROM t x LEFT JOIN t y ON y.id = x.late WHERE %s",
                "SELECT x.d, y.extra FROM t y RIGHT JOIN t x ON x.id = y.late WHERE %s", "SELECT DISTINCT late FROM t x WHERE %s"
        };

        for (int i = 0; i < 1500; i++) {
            StringBuilder where = new StringBuilder();
            for (int k = random.nextInt(3); k >= 0; k--) {
                String condition = CONDITIONS[random.nextInt(CONDITIONS.length)];
                where.append(where.isEmpty() ? "" : random.nextInt(5) == 0 ? " OR " : " AND ")
                        .append(condition.startsWith("NOT ") ? "NOT x." + condition.substring(4) : "x." + condition);
            }
            String select = selects[random.nextInt(selects.length)];
            Transaction tx = random.nextBoolean() ? old : own;

            // when
            String expected = run(tx, String.format(select, "(" + where + ") AND " + ALL_COLUMNS));
            String actual = run(tx, String.format(select, where));

            // then
            assertEquals(expected, actual, String.format(select, where));
        }
        db.rollback(own);
        db.commit(old);
    }

    @ParameterizedTest
    @DisplayName("NULL on the left of AND still reaches a condition that fails, FALSE does not")
    @CsvSource(delimiter = ';', value = {
            "a = 1 AND 1 / 0 = 1; error", "1 / 0 = 1 AND a = 1; error", "1 / 0 = 1 AND id = 2; error", "id = 2 AND 1 / 0 = 1; 0",
            "a = 1 AND id = 2 AND 1 / 0 = 1; 0", "a = 1 AND id = 1 AND 1 / 0 = 1; error", "id = 1 AND 1 / 0 = 1 AND id = 2; error",
            "id = 1 OR 1 / 0 = 1; 1", "1 / 0 = 1 OR id = 1; error", "a = 1 OR 1 / 0 = 1; error", "s LIKE 'y%' AND 1 / 0 = 1; 0",
            "a = 1 AND CAST(s AS INT) = 1; error", "id = 2 AND CAST(s AS INT) = 1; 0", "a = 1 AND s LIKE 'x%'; 0", "a = 'x' AND id = 2; 0",
            "id = 'x' AND id = 2; error", "id = 2 AND id = 'x'; 0"
    })
    void errorsOfConditions(String where, String expected) {
        autocommit(db, "CREATE TABLE e (id INT, a INT, s VARCHAR(5))");
        autocommit(db, "SELECT COUNT(*) FROM e WHERE 1 / 0 = 1");
        autocommit(db, "INSERT INTO e VALUES (1, NULL, 'x')");
        String sql = "SELECT COUNT(*) FROM e WHERE " + where;

        if (expected.equals("error")) {
            assertThrows(SeonSqlException.class, () -> autocommit(db, sql));
        } else {
            assertEquals(List.of(expected), EngineTestSupport.rows(db, sql));
        }
    }

    @ParameterizedTest
    @DisplayName("UPDATE, DELETE and FOR UPDATE keep the columns they do not name")
    @ValueSource(strings = {"id = 160", "a > 90", "s = 'PAID' AND late > 1", "s LIKE 'S-2%' AND 1 = 1"})
    void changesNeedWholeRows(String where) {
        String others = "SELECT id, a, s, m, ts, d, p, long, late, extra FROM t WHERE " + where + " ORDER BY id";
        List<String> before = EngineTestSupport.rows(db, others);
        assertTrue(before.size() > 0, "precondition: some rows match");

        List<String> locked = EngineTestSupport.rows(db, others + " FOR UPDATE");
        autocommit(db, "UPDATE t SET f = 99 WHERE " + where);
        List<String> after = EngineTestSupport.rows(db, others);
        autocommit(db, "DELETE FROM t WHERE " + where);

        assertEquals(before, locked);
        assertEquals(before, after);
        assertEquals(List.of(), EngineTestSupport.rows(db, others));
        Value[] left = autocommit(db, "SELECT COUNT(*) FROM t WHERE f = 99").getRows().get(0);
        assertEquals(0, left[0].asInt());
    }
}
