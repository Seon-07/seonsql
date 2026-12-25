package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.sql.ast.Statement.SelectStmt;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IndexPlanEquivalenceTest {
    private static final List<String> COLUMNS = List.of("id", "a", "b", "c", "n", "d", "s", "e", "k");
    private static final List<String> OPERATORS = List.of("=", "=", "=", "<", "<=", ">", ">=", "<>");
    private static final String[][] SORTS = {
            {"id"}, {"a", "b"}, {"a", "b", "id"}, {"b"}, {"b", "c"}, {"a"}, {"s"}, {"s", "id"}, {"n"}, {"d"}, {"b", "a"}, {"a", "id"}, {"e"}, {"e", "id"}, {"k"}, {"k", "e"}, {"k", "e", "id"}};

    private String url;
    private Connection conn;
    private SeonDatabase db;
    private Random random;
    private List<Object> params;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        db = conn.unwrap(SeonConnection.class).getDatabase();
        random = new Random(20261223);
        params = new ArrayList<>();
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("인덱스가 있는 테이블과 없는 테이블은 옛 스냅샷, 미커밋 변경, 되돌린 변경이 있어도 결과가 같다")
    void sameRowsWithAndWithoutIndexes() throws SQLException {
        createPair(400, 150);
        long hitsBefore = db.getIndexHitCount();
        try (Connection old = TestDb.connect(url); Connection writer = TestDb.connect(url)) {
            old.setAutoCommit(false);
            old.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            compareQueries(old, 40);
            compareQueries(conn, 200);
            for (int round = 0; round < 4; round++) {
                writer.setAutoCommit(true);
                changeBoth(writer, 25);
                writer.setAutoCommit(false);
                changeBoth(writer, 25);
                compareQueries(conn, 120);
                compareQueries(writer, 120);
                compareQueries(old, 120);
                if (round % 2 == 0) {
                    writer.rollback();
                } else {
                    writer.commit();
                }
                compareQueries(conn, 60);
            }
            old.commit();
        }
        assertTrue(db.getIndexHitCount() - hitsBefore > 800, "index hits " + (db.getIndexHitCount() - hitsBefore));
    }

    @Test
    @DisplayName("복합 인덱스, 정렬 LIMIT, LIMIT, 한 건 조인은 전체를 읽지 않는다")
    void fastPathsDoNotScan() throws SQLException {
        createPair(2000, 600);
        assertScans(0, 1, "SELECT id FROM it WHERE a = 3 AND b = 4");
        assertScans(0, 1, "SELECT id FROM it WHERE a = 3 AND b > 20");
        assertScans(0, 1, "SELECT id FROM it WHERE a = 3 AND b IN (1, 2)");
        assertScans(0, 1, "SELECT id FROM it ORDER BY id LIMIT 10");
        assertScans(0, 1, "SELECT id AS k FROM it ORDER BY k DESC LIMIT 10 OFFSET 5");
        assertScans(0, 1, "SELECT id, s FROM it ORDER BY 1 NULLS LAST LIMIT 10");
        assertScans(0, 1, "SELECT id FROM it WHERE a = 3 ORDER BY b DESC, id DESC LIMIT 5");
        assertScans(0, 1, "SELECT id FROM it WHERE a IN (5, 1, 3) ORDER BY id LIMIT 10");
        String inList = "SELECT a, b, id FROM @t WHERE a IN (5, 1, 3) ORDER BY a, b, id LIMIT 20";
        assertEquals(rows(conn, inList.replace("@", "p")), rows(conn, inList.replace("@", "i")));
        assertScans(0, 0, "SELECT id FROM it LIMIT 10");
        assertScans(0, 0, "SELECT 1 FROM it LIMIT 0");
        assertScans(1, 0, "SELECT COUNT(*) FROM io WHERE EXISTS (SELECT 1 FROM it)");
        assertScans(0, 2, "SELECT y.s FROM io x JOIN it y ON x.uid = y.id WHERE x.id = 5");
        assertScans(0, 2, "SELECT y.s FROM io x LEFT JOIN it y ON y.id = x.uid AND y.b >= 0 WHERE x.id = 5");
        assertScans(0, 2, "SELECT y.id FROM it x JOIN it y ON x.a = y.a AND x.b = y.b WHERE x.id = 5");
    }

    @Test
    @DisplayName("NULL 을 허용하는 컬럼도 정렬 LIMIT, 범위, 여러 컬럼 인덱스에서 전체를 읽지 않는다")
    void nullableColumnsUseTheIndex() throws SQLException {
        createPair(2000, 600);
        for (String sorted : List.of("n FROM it ORDER BY n LIMIT 700", "n FROM it ORDER BY n LIMIT 150", "n FROM it ORDER BY n DESC LIMIT 150",
                "n FROM it ORDER BY n NULLS FIRST LIMIT 30 OFFSET 10", "n FROM it ORDER BY n DESC NULLS LAST LIMIT 30",
                "b, c FROM it ORDER BY b, c LIMIT 60", "b, c FROM it ORDER BY b DESC, c DESC LIMIT 60",
                "c FROM it WHERE b = 5 ORDER BY c LIMIT 60", "e, id FROM it ORDER BY e, id LIMIT 60",
                "e, id FROM it ORDER BY e DESC, id DESC LIMIT 60", "k, e FROM it ORDER BY k DESC, e DESC LIMIT 60",
                "k FROM it ORDER BY k LIMIT 60", "e FROM it WHERE e < 4 ORDER BY e LIMIT 60", "n FROM it WHERE n <= 90 ORDER BY n DESC LIMIT 60")) {
            boolean isTooMany = sorted.endsWith("700");
            assertScans(isTooMany ? 1 : 0, isTooMany ? 0 : 1, "SELECT " + sorted);
            assertEquals(rows(conn, "SELECT " + sorted.replace(" it", " pt")), rows(conn, "SELECT " + sorted), sorted);
        }
        assertScans(0, 1, "SELECT id FROM it WHERE b = 5 AND c IS NULL");
        assertScans(0, 1, "SELECT id FROM it WHERE k = 1 AND e IS NOT NULL");
        assertScans(0, 1, "SELECT id FROM it WHERE e = NULL");
        execute(conn, "DELETE FROM it WHERE n IS NULL");
        execute(conn, "DELETE FROM pt WHERE n IS NULL");
        db.runMvccGc();
        assertScans(0, 1, "SELECT n FROM it ORDER BY n NULLS LAST LIMIT 10");
    }

    @Test
    @DisplayName("상한만 있는 범위는 NULL 행을 읽지 않는다")
    void upperBoundLeavesNullRowsOut() throws SQLException {
        createPair(600, 0);
        TableMetadata meta = db.getCatalog().getTable("it");
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("it", null, meta.getColumns());
        ExprEvaluator evaluator = new ExprEvaluator(null, null, List.of(), null, new ExprEvaluator.StatementCache());
        for (String where : List.of("e < 3", "e <= 2", "3 > e", "b = 5 AND c < 4", "n < 1000 AND n < 50")) {
            Expr condition = ((SelectStmt) SqlParser.parse("SELECT id FROM it WHERE " + where)).where();
            IndexPlanner.Conditions conditions = new IndexPlanner.Conditions(meta, layout, condition, evaluator);
            assertEquals(rows(conn, "SELECT id FROM pt WHERE " + where).size(), new IndexPlanner(db).plan(conditions, false).rids().size(), where);
        }
    }

    @Test
    @DisplayName("조건 없는 COUNT(*) 와 컬럼 하나의 MIN / MAX 는 전체를 읽지 않는다")
    void aggregatesComeFromTheIndex() throws SQLException {
        createPair(2000, 20);
        List<String> eligible = List.of("COUNT(*) FROM it", "MAX(id) FROM it", "MIN(id) FROM it", "COALESCE(MAX(id), 0) + 1 FROM it",
                "MIN(id), MAX(id), COUNT(*) FROM it", "MIN(n), MAX(n) FROM it", "MIN(x.e) AS lo, MAX(e), -MIN(x.a) FROM it x LIMIT 1",
                "MAX(s), CAST(MIN(s) AS VARCHAR), 7 FROM it", "COUNT(*) + COUNT(*) FROM it");
        for (String select : eligible) {
            assertScans(0, 1, "SELECT " + select);
            assertEquals(rows(conn, "SELECT " + select.replace(" it", " pt")), rows(conn, "SELECT " + select), select);
        }
        // c is not the first column of an index, equal decimals may look different, the last ones need every row
        for (String select : List.of("MAX(c) FROM it", "MIN(d) FROM it", "MAX(id + 1) FROM it", "MAX(DISTINCT id) FROM it", "COUNT(e) FROM it",
                "COUNT(DISTINCT id) FROM it", "MAX(id), SUM(k) FROM it", "COUNT(*), k FROM it", "MAX(id) FROM it HAVING COUNT(*) > 5",
                "DISTINCT COUNT(*) FROM it", "k, COUNT(*) FROM it GROUP BY k", "COUNT(*) FROM it x WHERE x.id + 0 < 50")) {
            assertScans(1, 0, "SELECT " + select);
            assertEquals(rows(conn, "SELECT " + select.replace(" it", " pt")), rows(conn, "SELECT " + select), select);
        }
        assertEquals(List.of("3:3"), rows(conn, "SELECT x.id, (SELECT MAX(x.id) FROM it) FROM io x WHERE x.id = 3"));

        execute(conn, "UPDATE it SET e = NULL, n = NULL");
        execute(conn, "UPDATE pt SET e = NULL, n = NULL");
        assertScans(0, 1, "SELECT COUNT(*), MIN(e), MAX(n) FROM it");
        assertEquals(List.of("2000:null:null"), rows(conn, "SELECT COUNT(*), MIN(e), MAX(n) FROM it"));
        execute(conn, "DELETE FROM it");
        execute(conn, "DELETE FROM pt");
        assertScans(0, 1, "SELECT COUNT(*), MAX(id) FROM it");
        assertEquals(List.of("0:null:1"), rows(conn, "SELECT COUNT(*), MAX(id), COALESCE(MAX(id), 0) + 1 FROM it"));
    }

    @Test
    @DisplayName("안 보이는 행이 끝에 많이 쌓이면 MIN / MAX 도 전체를 읽고, 미커밋 변경이 있으면 COUNT(*) 는 전체를 센다")
    void aggregatesFallBackToTheScan() throws SQLException {
        createPair(2000, 0);
        try (Connection old = TestDb.connect(url); Connection writer = TestDb.connect(url)) {
            old.setAutoCommit(false);
            old.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            assertEquals(List.of("2000:0:1999"), rows(old, "SELECT COUNT(*), MIN(id), MAX(id) FROM it"));
            writer.setAutoCommit(false);
            for (String table : List.of("it", "pt")) {
                execute(writer, "DELETE FROM " + table + " WHERE id < 900");
                execute(writer, "INSERT INTO " + table + " VALUES " + rowOf(5000));
            }
            assertScans(1, 0, "SELECT COUNT(*) FROM it");
            assertScans(0, 1, "SELECT MIN(id), MAX(id) FROM it");
            assertEquals(List.of("2000:0:1999"), rows(conn, "SELECT COUNT(*), MIN(id), MAX(id) FROM it"));
            assertEquals(List.of("1101:900:5000"), rows(writer, "SELECT COUNT(*), MIN(id), MAX(id) FROM it"));
            writer.commit();
            assertScans(1, 0, "SELECT MIN(id) FROM it");
            assertScans(0, 1, "SELECT MAX(id) FROM it");
            assertEquals(List.of("1101:900:5000"), rows(conn, "SELECT COUNT(*), MIN(id), MAX(id) FROM it"));
            assertEquals(List.of("2000:0:1999"), rows(old, "SELECT COUNT(*), MIN(id), MAX(id) FROM it"));
            old.commit();
        }
        db.runMvccGc();
        assertScans(0, 1, "SELECT COUNT(*), MIN(id), MAX(id) FROM it");
    }

    @Test
    @DisplayName("결과가 달라질 수 있는 조회는 지금까지의 방식으로 읽는다")
    void ineligibleQueriesScan() throws SQLException {
        createPair(2000, 600);
        assertScans(1, 0, "SELECT -id AS id FROM it ORDER BY id LIMIT 10");
        assertScans(1, 0, "SELECT n FROM it ORDER BY n NULLS LAST LIMIT 10");
        assertScans(1, 0, "SELECT n FROM it ORDER BY n DESC NULLS FIRST LIMIT 10");
        assertScans(1, 0, "SELECT b, c FROM it ORDER BY b, c NULLS LAST LIMIT 10");
        assertScans(1, 0, "SELECT id FROM it ORDER BY a, b DESC LIMIT 10");
        assertScans(1, 0, "SELECT DISTINCT a FROM it ORDER BY a LIMIT 3");
        assertScans(1, 0, "SELECT y.s FROM io x RIGHT JOIN it y ON x.uid = y.id WHERE x.id = 5");
        assertScans(1, 0, "SELECT id FROM it ORDER BY id LIMIT 10 FOR UPDATE");
        assertScans(1, 0, "SELECT id FROM it WHERE s = 'none' OR id = -5 ORDER BY id LIMIT 10");
        assertScans(1, 0, "SELECT y.id FROM io x JOIN it y ON x.uid = y.id");
        // one key matches more rows than an index join may read
        assertScans(0, 1, "SELECT y.id FROM io x JOIN it y ON x.g = y.a WHERE x.id = 5");
        execute(conn, "CREATE TABLE w (g INT NOT NULL, id INT NOT NULL)");
        execute(conn, "CREATE INDEX ix_w ON w (g, id)");
        for (int id = 0; id < 100; id++) {
            execute(conn, "INSERT INTO w VALUES (1, " + id + ")");
        }
        execute(conn, "CREATE TABLE one (g INT)");
        execute(conn, "INSERT INTO one VALUES (1)");
        assertEquals(100, rows(conn, "SELECT w.id FROM one JOIN w ON one.g = w.g").size());
    }

    @Test
    @DisplayName("LIMIT 이 있어도 시퀀스 호출 횟수, 뒤쪽 행의 계산 오류, LIMIT 값 오류는 그대로다")
    void sideEffectsAndErrorsStay() throws SQLException {
        createPair(300, 10);
        execute(conn, "CREATE SEQUENCE sq");
        assertEquals(2, rows(conn, "SELECT NEXT VALUE FOR sq, id FROM it ORDER BY id LIMIT 2").size());
        assertEquals(1, rows(conn, "SELECT id FROM it ORDER BY (SELECT NEXT VALUE FOR sq) LIMIT 1").size());
        long next = Long.parseLong(rows(conn, "SELECT NEXT VALUE FOR sq").get(0));
        assertTrue(next > 600, "sequence stopped early at " + next);

        execute(conn, "CREATE SEQUENCE js");
        int joinedRows = rows(conn, "SELECT x.id FROM io x JOIN it y ON x.uid = y.id").size();
        rows(conn, "SELECT x.id FROM io x JOIN it y ON x.uid = y.id WHERE NEXT VALUE FOR js > 0 AND x.id = 5");
        assertEquals(List.of(String.valueOf(joinedRows + 1)), rows(conn, "SELECT NEXT VALUE FOR js"));

        assertThrows(SQLException.class, () -> rows(conn, "SELECT 10 / (id - 299) FROM it LIMIT 1"));
        assertThrows(SQLException.class, () -> rows(conn, "SELECT id FROM it WHERE 10 / (id - 299) < 100 ORDER BY id LIMIT 1"));
        SQLException limitError = assertThrows(SQLException.class, () -> rows(conn, "SELECT id FROM it ORDER BY id LIMIT 'x'"));
        assertEquals(limitError.getSQLState(),
                assertThrows(SQLException.class, () -> rows(conn, "SELECT id FROM pt ORDER BY id LIMIT 'x'")).getSQLState());
        assertThrows(SQLException.class, () -> rows(conn, "SELECT id FROM it WHERE nope = 1 LIMIT 0"));
        assertEquals(300, rows(conn, "SELECT id FROM it ORDER BY id LIMIT NULL").size());

        // the failing expression only runs on joined rows, as before: x.id = 3 has no partner
        assertEquals(1, rows(conn, "SELECT x.id FROM io x JOIN it y ON x.id = y.id AND x.id <> 3 WHERE 1 / (x.id - 3) = 1").size());
    }

    @Test
    @DisplayName("여러 페이지를 읽어도 WHERE 는 행마다 한 번만, 한 행의 SET 은 다음 행의 WHERE 보다 먼저 평가된다")
    void whereRunsOncePerRow() throws SQLException {
        createPair(2400, 20);
        assertTrue(db.getCatalog().getTable("pt").pageCount() > 5);
        execute(conn, "CREATE SEQUENCE ws");
        String where = " WHERE NEXT VALUE FOR ws > 0 AND id IN (3, 1200, 2399)";
        assertEquals(List.of("3", "1200", "2399"), rows(conn, "SELECT id FROM pt" + where));
        assertEquals(List.of("2401"), rows(conn, "SELECT NEXT VALUE FOR ws"));
        assertEquals(List.of("3"), rows(conn, "SELECT COUNT(*) FROM pt" + where));
        assertEquals(List.of("4802"), rows(conn, "SELECT NEXT VALUE FOR ws"));
        assertEquals(List.of("3", "1200", "2399"), rows(conn, "SELECT id FROM pt" + where + " FOR UPDATE"));
        assertEquals(List.of("7203"), rows(conn, "SELECT NEXT VALUE FOR ws"));
        assertEquals(List.of("3", "1200", "2399"), rows(conn, "SELECT id FROM it" + where));
        assertEquals(List.of("7207"), rows(conn, "SELECT NEXT VALUE FOR ws"));
        execute(conn, "DELETE FROM pt" + where);
        assertEquals(List.of("9608"), rows(conn, "SELECT NEXT VALUE FOR ws"));
        assertEquals(List.of("2397"), rows(conn, "SELECT COUNT(*) FROM pt"));

        execute(conn, "CREATE SEQUENCE us");
        execute(conn, "UPDATE pt SET n = NEXT VALUE FOR us WHERE NEXT VALUE FOR us > 0");
        assertEquals(List.of("2397:2:4794"), rows(conn, "SELECT COUNT(DISTINCT n), MIN(n), MAX(n) FROM pt"));

        String update = "UPDATE pt SET a = CASE WHEN id = 5 THEN NULL ELSE 1 END WHERE 10 / (id - ?) < 100";
        params = List.of(700);
        assertEquals("23502", assertThrows(SQLException.class, () -> executeWithParams(update)).getSQLState());
        params = List.of(4);
        assertEquals("22012", assertThrows(SQLException.class, () -> executeWithParams(update)).getSQLState());
        params = new ArrayList<>();
        String locking = "(SELECT id FROM pt WHERE 10 / (id - 5) < 100 FOR UPDATE)";
        assertThrows(SQLException.class, () -> rows(conn, "SELECT 1 FROM po WHERE id = 0 AND id IN " + locking));
        assertEquals(1, rows(conn, "SELECT 1 FROM po WHERE id = 0 AND EXISTS " + locking).size());
    }

    @Test
    @DisplayName("자기 테이블을 읽는 서브쿼리가 든 UPDATE 와 DELETE 는 문장이 시작할 때의 행으로 판단한다")
    void selfReadingSubqueriesSeeTheOldRows() throws SQLException {
        execute(conn, "CREATE TABLE t (id INT NOT NULL, v INT NOT NULL, p VARCHAR(100) NOT NULL)");
        for (int id = 0; id < 300; id++) {
            execute(conn, "INSERT INTO t VALUES (" + id + ", " + id + ", '" + "x".repeat(100) + "')");
        }
        assertTrue(db.getCatalog().getTable("t").pageCount() > 5);
        assertUpdates(1, "UPDATE t SET v = v + 1000 WHERE v = (SELECT MAX(v) FROM t)");
        assertUpdates(150, "UPDATE t SET v = v + 1000 WHERE (SELECT COUNT(*) FROM t y WHERE y.v < t.v) < 150");
        assertEquals(List.of("151:149"), rows(conn, "SELECT SUM(CASE WHEN v >= 1000 THEN 1 ELSE 0 END), SUM(CASE WHEN v < 1000 THEN 1 ELSE 0 END) FROM t"));
        assertUpdates(299, "DELETE FROM t WHERE EXISTS (SELECT 1 FROM t y WHERE y.id = t.id + 1)");
        assertEquals(List.of("299:1299"), rows(conn, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("정렬 값이 겹쳐도 끝까지 페이지를 넘기면 모든 행이 한 번씩, 한 번에 읽은 것과 같은 순서로 나온다")
    void pagesHoldEveryRowOnce() throws SQLException {
        createPair(1000, 0);
        List<String> sorts = List.of("ORDER BY a", "ORDER BY a DESC", "ORDER BY n", "ORDER BY n DESC", "ORDER BY n NULLS LAST",
                "ORDER BY n DESC NULLS FIRST", "ORDER BY e", "ORDER BY e DESC", "ORDER BY k", "ORDER BY k DESC", "ORDER BY b, c",
                "ORDER BY b DESC, c DESC", "ORDER BY b, c DESC", "ORDER BY c", "ORDER BY s", "ORDER BY id DESC", "WHERE k = 1 ORDER BY e",
                "WHERE a = 3 ORDER BY b", "WHERE a = 3 ORDER BY b DESC", "WHERE a = 3 ORDER BY a", "WHERE s <> 's1' ORDER BY a",
                "WHERE id < 700 AND a > 2 ORDER BY a DESC", "WHERE a IN (1, 2, 3) AND b < 20 ORDER BY b", "WHERE c < 5 ORDER BY b",
                "WHERE e IS NULL AND id >= 0 ORDER BY k", "WHERE a > 1 AND b > 2 ORDER BY c");
        try (Connection old = TestDb.connect(url)) {
            for (int round = 0; round < 4; round++) {
                for (String sort : sorts) {
                    assertPagesComplete("it " + sort, round);
                }
                if (round == 1) {
                    // the versions deleted from now on stay in the indexes, more than may be read in vain
                    old.setAutoCommit(false);
                    old.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                    rows(old, "SELECT id FROM io");
                }
                // the heap is read in the order of this list, which need not be the order of the page ids
                TableMetadata meta = db.getCatalog().getTable("it");
                int firstPage = meta.getPageIds().get(0);
                meta.removePageId(firstPage);
                meta.addPageId(firstPage);
                assertNotEquals(meta.getPageIds().stream().sorted().toList(), meta.getPageIds());
                execute(conn, "UPDATE it SET a = a, n = n WHERE b < 12");
                execute(conn, "DELETE FROM it WHERE a = " + round);
                execute(conn, "UPDATE it SET e = 4 WHERE c = " + round);
                for (int id = 0; id < 60; id++) {
                    execute(conn, "INSERT INTO it VALUES " + rowOf(2000 + round * 100 + id));
                }
            }
            old.commit();
        }
    }

    @Test
    @DisplayName("NULL 이 많은 UNIQUE 컬럼으로 정렬해도 페이지마다 행이 겹치거나 빠지지 않는다")
    void pagesOfUniqueColumnWithNulls() throws SQLException {
        execute(conn, "CREATE TABLE un (id INT PRIMARY KEY, x INT, y INT)");
        execute(conn, "CREATE UNIQUE INDEX ux_x ON un (x)");
        execute(conn, "CREATE UNIQUE INDEX ux_yid ON un (y, id)");
        for (int id = 0; id < 1200; id++) {
            execute(conn, "INSERT INTO un VALUES (" + id + ", " + (id % 3 == 0 ? id * 7 % 1200 : "NULL") + ", " + id % 4 + ")");
        }
        assertTrue(db.getCatalog().getTable("un").pageCount() > 1);
        for (String sort : List.of("ORDER BY x", "ORDER BY x DESC", "ORDER BY x NULLS LAST", "ORDER BY y", "ORDER BY y DESC",
                "WHERE y = 1 ORDER BY id DESC", "WHERE x > 5 ORDER BY x", "WHERE id > 9 ORDER BY x")) {
            assertPagesComplete("un " + sort, 0);
        }
    }

    private void assertPagesComplete(String from, int round) throws SQLException {
        List<String> all = rows(conn, "SELECT id FROM " + from + " LIMIT 100000");
        List<String> paged = new ArrayList<>();
        for (int offset = 0; offset <= all.size(); offset += 20) {
            paged.addAll(rows(conn, "SELECT id FROM " + from + " LIMIT 20 OFFSET " + offset));
        }
        assertEquals(all, paged, round + " " + from);
        assertEquals(all.size(), new HashSet<>(all).size(), round + " " + from);
        assertEquals(new HashSet<>(rows(conn, "SELECT id FROM " + from)), new HashSet<>(all), round + " " + from);
    }

    @Test
    @DisplayName("쓸 수 있는 인덱스가 여럿이면 읽을 항목이 적은 것을 고르고, 고른 인덱스가 바뀌어도 행 순서는 그대로다")
    void indexWithFewestEntriesIsPicked() throws SQLException {
        execute(conn, "CREATE TABLE r (id INT PRIMARY KEY, status INT NOT NULL, grp INT NOT NULL, amt INT NOT NULL)");
        for (String index : List.of("ix_status ON r (status)", "ix_grp ON r (grp)", "ix_two ON r (status, amt)")) {
            execute(conn, "CREATE INDEX " + index);
        }
        for (int from = 0; from < 12_000; from += 1000) {
            StringJoiner values = new StringJoiner(", ");
            for (int id = from; id < from + 1000; id++) {
                values.add("(" + id + ", " + id % 2 + ", " + id % 500 + ", " + id % 10 + ")");
            }
            execute(conn, "INSERT INTO r VALUES " + values);
        }
        assertPicked("__pk", "id IN (2, 4, 6) AND status = 0", false);
        assertPicked("__pk", "id BETWEEN 100 AND 110 AND status = 0", false);
        assertPicked("__pk", "status = 0 AND id < 10", false);
        assertPicked("__pk", "id < 900 AND status = 0 AND amt = 2", false);
        assertPicked("ix_grp", "id < 1000 AND grp = 8 AND status = 0", false);
        assertPicked("ix_grp", "grp BETWEEN 8 AND 9 AND status = 0", false);
        assertPicked("ix_two", "status = 0 AND amt = 2 AND grp < 100", false);
        assertPicked("__pk", "id = 8 AND status = 0", false);
        assertPicked("ix_status", "status = 0 AND grp >= 0", false);
        assertPicked("ix_status", "grp = 8 AND status = 0", true);

        String where = "id BETWEEN 500 AND 1010 AND grp BETWEEN 0 AND 2";
        List<String> before = rows(conn, "SELECT id FROM r WHERE " + where);
        assertEquals(6, before.size());
        assertPicked("ix_grp", where, false);
        try (Connection other = TestDb.connect(url)) {
            other.setAutoCommit(false);
            for (int id = 1; id <= 500; id++) {
                execute(other, "INSERT INTO r VALUES (" + -id + ", 0, 1, 0)");
            }
            assertPicked("__pk", where, false);
            assertEquals(before, rows(conn, "SELECT id FROM r WHERE " + where));
            other.rollback();
        }
        assertPicked("ix_grp", where, false);
    }

    private void assertPicked(String index, String where, boolean isFirstUsable) {
        TableMetadata meta = db.getCatalog().getTable("r");
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("r", null, meta.getColumns());
        ExprEvaluator evaluator = new ExprEvaluator(null, null, List.of(), null, new ExprEvaluator.StatementCache());
        Expr condition = ((SelectStmt) SqlParser.parse("SELECT id FROM r WHERE " + where)).where();
        IndexPlanner.IndexScan scan = new IndexPlanner(db).plan(new IndexPlanner.Conditions(meta, layout, condition, evaluator), isFirstUsable);
        assertSame(db.getIndexesForTable("r").get(index), scan.tree(), where);
    }

    @Test
    @DisplayName("유일 키를 바꾸는 UPDATE 는 다른 인덱스가 더 좋아도 행을 고치는 순서가 그대로다")
    void updateOrderOfUniqueKeyStays() throws SQLException {
        execute(conn, "CREATE TABLE q (id INT PRIMARY KEY, a INT NOT NULL)");
        execute(conn, "CREATE INDEX ix_q ON q (a)");
        for (int id = 2; id <= 50; id++) {
            execute(conn, "INSERT INTO q VALUES (" + id * 2 + ", 1)");
        }
        try (Statement st = conn.createStatement()) {
            assertEquals(49, st.executeUpdate("UPDATE q SET id = id - 2 WHERE a = 1 AND id > 2"));
        }
    }

    @Test
    @DisplayName("NOT NULL 이 되기 전에 지운 NULL 행도 옛 스냅샷에서는 정렬 LIMIT 에 나온다")
    void rowsDeletedBeforeNotNullStayVisible() throws SQLException {
        execute(conn, "CREATE TABLE z (k INT, v INT)");
        execute(conn, "CREATE TABLE other (x INT)");
        execute(conn, "INSERT INTO z VALUES (NULL, 1), (2, 2), (1, 3)");
        try (Connection old = TestDb.connect(url)) {
            old.setAutoCommit(false);
            old.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            rows(old, "SELECT x FROM other");
            execute(conn, "DELETE FROM z");
            execute(conn, "ALTER TABLE z ADD PRIMARY KEY (k)");
            assertEquals(List.of("null", "1", "2"), rows(old, "SELECT k FROM z ORDER BY k LIMIT 10"));
            assertEquals(List.of("1", "2", "null"), rows(old, "SELECT k FROM z ORDER BY k NULLS LAST LIMIT 10"));
            assertEquals(List.of("null", "2", "1"), rows(old, "SELECT k FROM z ORDER BY k DESC NULLS FIRST LIMIT 10"));
            old.commit();
        }
        assertEquals(List.of(), rows(conn, "SELECT k FROM z ORDER BY k LIMIT 10"));
    }

    @Test
    @DisplayName("다른 연결이 넣고 고치고 지우는 동안에도 인덱스 순서 읽기와 인덱스 조인에 중복과 누락이 없다")
    void noDuplicateOrMissingRowUnderConcurrentWrites() throws Exception {
        execute(conn, "CREATE TABLE t (id INT PRIMARY KEY, k INT NOT NULL, v VARCHAR(40))");
        execute(conn, "CREATE INDEX ix_k ON t (k)");
        execute(conn, "CREATE TABLE f (id INT PRIMARY KEY, tid INT NOT NULL)");
        for (int id = 0; id < 1000; id++) {
            execute(conn, "INSERT INTO t VALUES (" + id + ", " + id % 50 + ", 'v')");
        }
        for (int id = 0; id < 20; id++) {
            execute(conn, "INSERT INTO f VALUES (" + id + ", " + id * 37 + ")");
        }
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            Random changes = new Random(5);
            try (Connection c = TestDb.connect(url)) {
                c.setAutoCommit(false);
                while (!isDone.get()) {
                    for (int i = 0; i < 20; i++) {
                        int extra = 1000 + changes.nextInt(600) - (changes.nextBoolean() ? 2000 : 0);
                        execute(c, "UPDATE t SET k = " + changes.nextInt(50) + " WHERE id = " + changes.nextInt(1000));
                        execute(c, "DELETE FROM t WHERE id = " + extra);
                        if (changes.nextBoolean()) {
                            execute(c, "INSERT INTO t VALUES (" + extra + ", " + changes.nextInt(50) + ", 'extra')");
                        }
                    }
                    if (changes.nextInt(3) == 0) {
                        c.rollback();
                    } else {
                        c.commit();
                    }
                }
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        writer.start();
        try (Connection reader = TestDb.connect(url)) {
            for (int i = 0; i < 300; i++) {
                List<String> up = rows(reader, "SELECT id FROM t WHERE id >= 0 AND v = 'v' ORDER BY id LIMIT 60");
                List<String> down = rows(reader, "SELECT id FROM t WHERE v = 'v' ORDER BY id DESC LIMIT 60");
                List<String> joined = rows(reader, "SELECT f.id, t.id FROM f JOIN t ON f.tid = t.id ORDER BY f.id");
                for (int j = 0; j < 60; j++) {
                    assertEquals(String.valueOf(j), up.get(j));
                    assertEquals(String.valueOf(999 - j), down.get(j));
                }
                assertEquals(20, joined.size(), joined::toString);
                reader.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                reader.setAutoCommit(false);
                List<String> byIndex = rows(reader, "SELECT k FROM t ORDER BY k LIMIT 80");
                List<String> byIndexIds = rows(reader, "SELECT id FROM t ORDER BY k DESC LIMIT 80");
                assertEquals(rows(reader, "SELECT k FROM t ORDER BY k + 0 LIMIT 80"), byIndex);
                assertEquals(80, new HashSet<>(byIndexIds).size());
                reader.commit();
                reader.setAutoCommit(true);
                reader.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }
        } finally {
            isDone.set(true);
            writer.join();
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
    }

    @Test
    @DisplayName("행 수와 양 끝 값이 그대로인 트랜잭션이 커밋되고 롤백되고 치워지는 동안 COUNT(*) 와 MIN / MAX 는 늘 같다")
    void aggregatesStayTheSameUnderConcurrentWrites() throws Exception {
        execute(conn, "CREATE TABLE t (id INT PRIMARY KEY, e INT)");
        execute(conn, "CREATE INDEX ix_e ON t (e)");
        for (int id = 0; id < 200; id++) {
            execute(conn, "INSERT INTO t VALUES (" + id + ", " + (id < 9 ? id : "NULL") + ")");
        }
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            Random changes = new Random(5);
            try (Connection c = TestDb.connect(url)) {
                c.setAutoCommit(false);
                while (!isDone.get()) {
                    int id = List.of(0, 8, 199, 50).get(changes.nextInt(4));
                    execute(c, "DELETE FROM t WHERE id = " + id);
                    execute(c, "INSERT INTO t VALUES (" + id + ", " + (id < 9 ? id : "NULL") + ")");
                    if (changes.nextInt(3) == 0) {
                        c.rollback();
                    } else {
                        c.commit();
                    }
                    Thread.sleep(0, changes.nextInt(400_000));
                }
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        Thread collector = new Thread(() -> {
            while (!isDone.get()) {
                db.runMvccGc();
            }
        });
        writer.start();
        collector.start();
        long scansBefore = db.getFullScanCount();
        int reads = 0;
        try {
            for (long end = System.nanoTime() + 2_000_000_000L; System.nanoTime() < end; reads++) {
                assertEquals(List.of("200"), rows(conn, "SELECT COUNT(*) FROM t"));
                assertEquals(List.of("0:199:0:8"), rows(conn, "SELECT MIN(id), MAX(id), MIN(e), MAX(e) FROM t"));
                Thread.sleep(0, random.nextInt(100_000));
            }
        } finally {
            isDone.set(true);
            writer.join();
            collector.join();
        }
        assertNull(failure.get(), () -> String.valueOf(failure.get()));
        long scans = db.getFullScanCount() - scansBefore;
        assertTrue(scans > 0 && scans < reads * 0.95, scans + " of " + reads + " counts read every row");
    }

    private void createPair(int rowCount, int otherCount) throws SQLException {
        for (String prefix : List.of("i", "p")) {
            String key = prefix.equals("i") ? " PRIMARY KEY" : " NOT NULL";
            execute(conn, "CREATE TABLE " + prefix + "t (id INT" + key
                    + ", a INT NOT NULL, b INT NOT NULL, c INT, n BIGINT, d DECIMAL(10,2) NOT NULL, s VARCHAR(10) NOT NULL,"
                    + " e INT, k INT NOT NULL)");
            execute(conn, "CREATE TABLE " + prefix + "o (id INT" + key + ", uid BIGINT, g INT NOT NULL, h INT NOT NULL)");
        }
        for (String index : List.of("INDEX ix_ab ON it (a, b)", "INDEX ix_abid ON it (a, b, id)", "INDEX ix_bc ON it (b, c)",
                "INDEX ix_n ON it (n)", "INDEX ix_d ON it (d)", "INDEX ix_sid ON it (s, id)", "INDEX ix_a ON it (a)",
                "INDEX ix_eid ON it (e, id)", "INDEX ix_ke ON it (k, e)", "INDEX ix_k ON it (k)",
                "INDEX ix_uid ON io (uid)", "INDEX ix_gh ON io (g, h)")) {
            execute(conn, "CREATE " + index);
        }
        for (int id = 0; id < rowCount; id++) {
            insertBoth(conn, "t", rowOf(id));
        }
        for (int id = 0; id < otherCount; id++) {
            insertBoth(conn, "o", "(" + id + ", " + (random.nextInt(8) == 0 ? "NULL" : random.nextInt(rowCount)) + ", "
                    + random.nextInt(8) + ", " + random.nextInt(30) + ")");
        }
    }

    private String rowOf(int id) {
        return "(" + id + ", " + random.nextInt(8) + ", " + random.nextInt(30) + ", " + (random.nextInt(4) == 0 ? "NULL" : random.nextInt(9))
                + ", " + (random.nextInt(4) == 0 ? "NULL" : random.nextInt(200)) + ", " + random.nextInt(60) + "." + random.nextInt(4) * 25
                + ", 's" + random.nextInt(15) + "', " + (random.nextInt(12) == 0 ? random.nextInt(6) : "NULL") + ", 1)";
    }

    private void insertBoth(Connection c, String table, String row) throws SQLException {
        execute(c, "INSERT INTO i" + table + " VALUES " + row);
        execute(c, "INSERT INTO p" + table + " VALUES " + row);
    }

    private void changeBoth(Connection c, int changes) throws SQLException {
        for (int i = 0; i < changes; i++) {
            params = new ArrayList<>();
            String sql = switch (random.nextInt(4)) {
                case 0 -> "DELETE FROM @t WHERE id = " + random.nextInt(400) + " AND " + term("", "b");
                case 1 -> "UPDATE @t SET b = b + 1, s = 's" + random.nextInt(15) + "' WHERE a = " + random.nextInt(8) + " AND " + term("", "b");
                case 2 -> "UPDATE @t SET a = " + random.nextInt(8) + ", c = NULL, e = " + (random.nextBoolean() ? "NULL" : "a") + " WHERE " + term("", "s") + " AND id < " + random.nextInt(400);
                default -> "UPDATE @o SET uid = " + random.nextInt(400) + " WHERE g = " + random.nextInt(8) + " AND h > " + random.nextInt(30);
            };
            int[] counts = new int[2];
            for (int side = 0; side < 2; side++) {
                try (PreparedStatement ps = prepare(c, sql.replace("@", side == 0 ? "i" : "p"))) {
                    counts[side] = ps.executeUpdate();
                }
            }
            assertEquals(counts[1], counts[0], sql + " " + params);
            if (random.nextInt(4) == 0) {
                params = new ArrayList<>();
                int id = 400 + random.nextInt(100_000);
                insertBoth(c, "t", rowOf(id));
            }
        }
        params = new ArrayList<>();
        assertEquals(rows(c, "SELECT * FROM pt ORDER BY id + 0"), rows(c, "SELECT * FROM it ORDER BY id + 0"));
        assertEquals(rows(c, "SELECT * FROM po ORDER BY id + 0"), rows(c, "SELECT * FROM io ORDER BY id + 0"));
    }

    private void compareQueries(Connection c, int count) throws SQLException {
        for (int i = 0; i < count; i++) {
            params = new ArrayList<>();
            String limit = random.nextInt(4) == 0 ? "" : " LIMIT " + value(random.nextInt(25)) + (random.nextInt(3) == 0 ? " OFFSET " + random.nextInt(20) : "");
            boolean isLimitOnly = random.nextInt(8) == 0;
            // bind parameters are collected in text order, so LIMIT is only bound when nothing follows it
            if (!params.isEmpty()) {
                params.clear();
                limit = " LIMIT " + random.nextInt(25);
            }
            if (isLimitOnly) {
                String all = "SELECT x.id FROM @t x" + where();
                List<String> expected = rows(c, all.replace("@", "p"));
                List<String> actual = rows(c, all.replace("@", "i") + " LIMIT 7 OFFSET 2");
                assertEquals(Math.max(0, Math.min(7, expected.size() - 2)), actual.size(), all + params);
                assertEquals(actual.size(), new HashSet<>(actual).size(), all + params);
                assertTrue(expected.containsAll(actual), all + params);
                continue;
            }
            String sql = query(limit);
            List<String> expected = rows(c, sql.replace("@", "p"));
            List<String> actual = rows(c, sql.replace("@", "i"));
            if (!sql.contains(" ORDER BY o")) {
                assertEquals(expected.size(), actual.size(), sql + params);
            }
            if (!sql.contains("/*ordered*/")) {
                Collections.sort(expected);
                Collections.sort(actual);
            }
            assertEquals(expected, actual, sql + params);
        }
    }

    private String query(String limit) {
        String join = List.of("JOIN", "LEFT JOIN", "JOIN", "RIGHT JOIN").get(random.nextInt(4));
        String direction = random.nextInt(3) == 0 ? " DESC" : "";
        return switch (random.nextInt(18)) {
            case 0, 1, 2, 3 -> sorted(limit);
            case 15 -> "SELECT COUNT(*) FROM @t x";
            case 16 -> "SELECT MIN(x.id), MAX(id), MIN(n), MAX(x.n), MIN(e), MAX(e), MIN(s), MAX(s), MAX(a) FROM @t x";
            case 4 -> "SELECT /*ordered*/ -x.id AS id FROM @t x" + where() + " ORDER BY id" + direction + limit;
            case 5 -> "SELECT /*ordered*/ x.b AS a FROM @t x" + where() + " ORDER BY a" + direction + limit;
            case 6 -> "SELECT x.id, y.id, y.s FROM @o x " + join + " @t y ON x.uid = y.id WHERE " + otherTerm() + " AND " + otherTerm();
            case 7 -> "SELECT x.id, y.id FROM @o x " + join + " @t y ON x.g = y.a AND y.b = x.h WHERE " + otherTerm();
            case 8 -> "SELECT x.id, y.id FROM @t x " + join + " @o y ON y.uid = x.id AND y.g < 5" + where();
            case 9 -> "SELECT x.id, y.id FROM @t x " + join + " @t y ON "
                    + List.of("x.n = y.id", "x.d = y.id", "y.d = x.n", "x.s = y.s AND x.id = y.id").get(random.nextInt(4)) + where();
            case 10 -> "SELECT x.id, y.id, z.id FROM @o x JOIN @t y ON x.uid = y.id " + join + " @o z ON z.uid = y.id WHERE " + otherTerm();
            case 11 -> "SELECT x.id FROM @o x WHERE EXISTS (SELECT 1 FROM @t y JOIN @o z ON z.uid = y.id WHERE y.id = x.uid AND z.g >= x.g)";
            case 12 -> "SELECT /*ordered*/ x.id, (SELECT y.id FROM @t y WHERE y.a = x.g ORDER BY y.b, y.id" + direction.replace(" DESC", "")
                    + " LIMIT 1) FROM @o x WHERE " + otherTerm() + " ORDER BY x.id";
            case 13 -> "SELECT x.a, COUNT(*), SUM(x.b), MIN(x.s) FROM @t x" + where() + " GROUP BY x.a";
            case 14 -> "SELECT /*ordered*/ DISTINCT x.a, x.b FROM @t x" + where() + " ORDER BY x.a" + direction + ", x.b" + direction + limit;
            default -> "SELECT x.id, x.s FROM @t x" + where();
        };
    }

    /** Selects exactly the sort keys, so rows that tie on all of them look the same. */
    private String sorted(String limit) {
        String[] keys = SORTS[random.nextInt(SORTS.length)];
        String direction = random.nextInt(3) == 0 ? " DESC" : "";
        StringJoiner select = new StringJoiner(", ");
        StringJoiner order = new StringJoiner(", ");
        for (int i = 0; i < keys.length; i++) {
            select.add("x." + keys[i]);
            order.add((random.nextInt(8) == 0 ? String.valueOf(i + 1) : random.nextBoolean() ? keys[i] : "x." + keys[i])
                    + (random.nextInt(10) == 0 ? " DESC" : direction)
                    + (random.nextInt(8) == 0 ? random.nextBoolean() ? " NULLS FIRST" : " NULLS LAST" : ""));
        }
        return "SELECT /*ordered*/ " + select + " FROM @t x" + where() + " ORDER BY " + order + limit;
    }

    private String where() {
        StringJoiner conditions = new StringJoiner(" AND ", " WHERE ", "").setEmptyValue("");
        if (random.nextInt(2) == 0) {
            conditions.add("x.a = " + value(random.nextInt(8)));
        }
        for (int i = random.nextInt(3); i > 0; i--) {
            conditions.add(term("x.", COLUMNS.get(random.nextInt(COLUMNS.size()))));
        }
        return conditions.toString();
    }

    private String term(String qualifier, String column) {
        String name = qualifier + column;
        if (column.equals("s")) {
            return random.nextInt(4) == 0 ? name + " LIKE 's1%'" : name + " " + operator() + " 's" + random.nextInt(15) + "'";
        }
        int bound = switch (column) {
            case "a" -> 8;
            case "c" -> 9;
            case "e", "k" -> 6;
            case "b" -> 30;
            case "d" -> 60;
            default -> 400;
        };
        return switch (random.nextInt(8)) {
            case 0 -> name + " BETWEEN " + value(random.nextInt(bound)) + " AND " + value(random.nextInt(bound));
            case 1 -> name + " IN (" + value(random.nextInt(bound)) + ", 3, 3, " + value(random.nextInt(bound)) + ")";
            case 2 -> name + " IS " + (random.nextBoolean() ? "NOT " : "") + "NULL";
            case 3 -> value(random.nextInt(bound)) + " " + operator() + " " + name;
            case 4 -> name + " " + operator() + " " + random.nextInt(bound) + ".5";
            case 5 -> "(" + name + " " + operator() + " " + value(random.nextInt(bound)) + " OR " + qualifier + "id < 9)";
            default -> name + " " + operator() + " " + value(random.nextInt(bound));
        };
    }

    private String otherTerm() {
        return switch (random.nextInt(4)) {
            case 0 -> "x.id " + operator() + " " + value(random.nextInt(150));
            case 1 -> "x.g = " + value(random.nextInt(8));
            case 2 -> "x.h " + operator() + " " + value(random.nextInt(30));
            default -> "x.uid IS " + (random.nextInt(3) == 0 ? "" : "NOT ") + "NULL";
        };
    }

    private String operator() {
        return OPERATORS.get(random.nextInt(OPERATORS.size()));
    }

    private String value(int v) {
        if (random.nextInt(3) == 0) {
            params.add(v);
            return "?";
        }
        return String.valueOf(v);
    }

    private void assertScans(int fullScans, int indexHits, String sql) throws SQLException {
        params = new ArrayList<>();
        long scansBefore = db.getFullScanCount();
        long hitsBefore = db.getIndexHitCount();
        List<String> actual = rows(conn, sql);
        assertEquals(fullScans + " scans, " + indexHits + " hits",
                db.getFullScanCount() - scansBefore + " scans, " + (db.getIndexHitCount() - hitsBefore) + " hits", sql);
        assertEquals(rows(conn, sql.replace(" it", " pt").replace(" io", " po")).size(), actual.size(), sql);
    }

    private PreparedStatement prepare(Connection c, String sql) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < params.size(); i++) {
            ps.setObject(i + 1, params.get(i));
        }
        return ps;
    }

    private List<String> rows(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (PreparedStatement ps = prepare(c, sql); ResultSet rs = ps.executeQuery()) {
            int width = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringJoiner row = new StringJoiner(":");
                for (int i = 1; i <= width; i++) {
                    row.add(String.valueOf(rs.getObject(i)));
                }
                out.add(row.toString());
            }
        }
        return out;
    }

    private void assertUpdates(int expected, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            assertEquals(expected, st.executeUpdate(sql), sql);
        }
    }

    private void executeWithParams(String sql) throws SQLException {
        try (PreparedStatement ps = prepare(conn, sql)) {
            ps.execute();
        }
    }

    private static void execute(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }
}
