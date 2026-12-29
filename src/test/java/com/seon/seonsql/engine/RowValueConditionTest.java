package com.seon.seonsql.engine;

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
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Row values, ANY, ALL, IS DISTINCT FROM and refused joins; the expected rows are the answers of H2 2.3.232. */
class RowValueConditionTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, s VARCHAR(20), i INT, b BIGINT)");
        st.executeUpdate("INSERT INTO t VALUES (1, 'kim', 10, 100), (2, '', -7, -100), (3, 'lee', 0, 0), (4, NULL, NULL, NULL), (5, 'pad', 3, 9), (6, 'kim', 10, 7)");
        st.execute("CREATE TABLE p (no INT, shop INT, name VARCHAR(20), PRIMARY KEY (no, shop))");
        st.executeUpdate("INSERT INTO p VALUES (1, 1, 'a'), (1, 2, 'b'), (2, 1, 'c'), (2, 2, 'd'), (3, 1, NULL)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("IS DISTINCT FROM treats NULL as a value and never gives NULL")
    void isDistinctFrom() throws SQLException {
        assertRows("SELECT id, i IS DISTINCT FROM b, i IS NOT DISTINCT FROM b, NOT (i IS DISTINCT FROM 10) FROM t ORDER BY id",
                "1|true|false|true", "2|true|false|false", "3|false|true|false", "4|false|true|false", "5|true|false|false", "6|true|false|true");
        assertRows("SELECT id FROM t WHERE s IS DISTINCT FROM 'kim' ORDER BY id", "2", "3", "4", "5");
        assertRows("SELECT id FROM t WHERE id IS NOT DISTINCT FROM 3 OR s IS NOT DISTINCT FROM NULL ORDER BY id", "3", "4");
        assertRows("SELECT a.id, b.id FROM t a JOIN t b ON a.i IS NOT DISTINCT FROM b.i AND a.id < b.id ORDER BY a.id", "1|6");
    }

    @Test
    @DisplayName("ANY and ALL over a subquery follow three-valued logic, also for no rows and for NULL among them")
    void quantified() throws SQLException {
        assertRows("SELECT id FROM t WHERE i > ALL (SELECT x.i FROM t x WHERE x.i < 5) ORDER BY id", "1", "6");
        assertRows("SELECT id FROM t WHERE i <= ANY (SELECT x.i FROM t x WHERE x.id IN (3, 4)) ORDER BY id", "2", "3");
        assertRows("SELECT id FROM t WHERE i = ANY (SELECT x.i FROM t x WHERE x.id < 3) ORDER BY id", "1", "2", "6");
        assertRows("SELECT id FROM t WHERE i <> ALL (SELECT x.i FROM t x WHERE x.id < 3) ORDER BY id", "3", "5");
        assertRows("SELECT id FROM t WHERE i <> SOME (SELECT x.i FROM t x WHERE x.id < 3) ORDER BY id", "1", "2", "3", "5", "6");
        assertRows("SELECT id FROM t WHERE i = ALL (SELECT x.i FROM t x WHERE x.id IN (1, 6)) ORDER BY id", "1", "6");
        assertRows("SELECT id, i > ALL (SELECT x.i FROM t x WHERE x.id > 9), i > ANY (SELECT x.i FROM t x WHERE x.id > 9) FROM t WHERE id IN (1, 4) ORDER BY id",
                "1|true|false", "4|true|false");
        assertRows("SELECT id, i > ALL (SELECT x.i FROM t x WHERE x.id > 3), i > ANY (SELECT x.i FROM t x WHERE x.id > 3) FROM t ORDER BY id",
                "1|false|true", "2|false|null", "3|false|null", "4|null|null", "5|false|null", "6|false|true");
        assertRows("SELECT a.id FROM t a WHERE a.b >= ALL (SELECT x.b FROM t x WHERE x.s = a.s) AND a.s IS NOT NULL ORDER BY a.id", "1", "2", "3", "5");
        assertRows("SELECT s, count(*) FROM t GROUP BY s HAVING count(*) > ALL (SELECT 1) ORDER BY s", "kim|2");
    }

    @Test
    @DisplayName("Row values compare from the first column on")
    void rowComparison() throws SQLException {
        assertRows("SELECT no, shop FROM p WHERE (no, shop) = (1, 2)", "1|2");
        assertRows("SELECT no, shop FROM p WHERE (no, shop) <> (1, 2) ORDER BY no, shop", "1|1", "2|1", "2|2", "3|1");
        assertRows("SELECT no, shop FROM p WHERE (no, shop) > (1, 2) ORDER BY no, shop", "2|1", "2|2", "3|1");
        assertRows("SELECT no, shop FROM p WHERE (no, shop) >= (1, 2) ORDER BY no, shop", "1|2", "2|1", "2|2", "3|1");
        assertRows("SELECT no, shop FROM p WHERE (no, shop) < (2, 1) ORDER BY no, shop", "1|1", "1|2");
        assertRows("SELECT no, shop FROM p WHERE (no, shop) <= (2, 1) ORDER BY no, shop", "1|1", "1|2", "2|1");
        assertRows("SELECT no, shop FROM p WHERE (no, shop, name) <= (2, 1, 'b') ORDER BY no, shop", "1|1", "1|2");
        assertRows("SELECT id FROM t WHERE NOT (i, s) = (10, 'kim') ORDER BY id", "2", "3", "5");
        assertRows("SELECT a.id, b.id FROM t a JOIN t b ON (a.i, a.s) = (b.i, b.s) AND a.id < b.id", "1|6");
    }

    @Test
    @DisplayName("A row value in a list takes its parameters in the order they are written")
    void rowInList() throws SQLException {
        assertRows("SELECT name FROM p WHERE (no, shop) IN ((1, 2), (2, 1), (9, 9)) ORDER BY no", "b", "c");
        assertRows("SELECT name FROM p WHERE (no, shop) NOT IN ((1, 2), (2, 1)) ORDER BY no", "a", "d", "null");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT name FROM p WHERE name <> ? AND (no, shop) IN ((?, ?), (?, ?)) AND (no, shop) >= (?, ?) ORDER BY name")) {
            ps.setString(1, "a");
            for (int i = 2; i <= 7; i++) {
                ps.setInt(i, List.of(1, 1, 2, 1, 1, 2).get(i - 2));
            }
            try (ResultSet rs = ps.executeQuery()) {
                assertEquals(true, rs.next());
                assertEquals("c", rs.getString(1));
                assertEquals(false, rs.next());
            }
        }
    }

    @Test
    @DisplayName("Many row values in a list do not nest deeply")
    void longRowList() throws SQLException {
        String list = String.join(", ", Collections.nCopies(5000, "(9, 9)"));
        assertRows("SELECT name FROM p WHERE (no, shop) IN (" + list + ", (2, 2))", "d");
    }

    @Test
    @DisplayName("A row value is looked up in a subquery, which may read the outer row")
    void rowInSubquery() throws SQLException {
        assertRows("SELECT id FROM t WHERE (i, s) IN (SELECT x.i, x.s FROM t x WHERE x.id = 1) ORDER BY id", "1", "6");
        assertRows("SELECT id, (i, s) IN (SELECT x.i, x.s FROM t x WHERE x.id IN (1, 4)) FROM t ORDER BY id",
                "1|true", "2|null", "3|null", "4|null", "5|null", "6|true");
        assertRows("SELECT id FROM t WHERE (i, s) NOT IN (SELECT x.i, x.s FROM t x WHERE x.id > 9) ORDER BY id", "1", "2", "3", "4", "5", "6");
        assertRows("SELECT a.id FROM t a WHERE (a.i, a.s) IN (SELECT x.i, x.s FROM t x WHERE x.id > a.id)", "1");
        assertRows("SELECT name FROM p WHERE (no, shop) IN (SELECT q.no, q.shop FROM p q WHERE q.name = 'd')", "d");
        assertRows("SELECT s, sum(i) FROM t GROUP BY s HAVING (s, count(*)) IN (SELECT x.s, 2 FROM t x)", "kim|20");
    }

    @Test
    @DisplayName("A row that differs in one column is not equal even when another column is NULL, where H2 answers NULL")
    void rowDiffersBesideNull() throws SQLException {
        assertRows("SELECT id, (i, id) NOT IN (SELECT x.i, x.id FROM t x WHERE x.id = 4) FROM t ORDER BY id",
                "1|true", "2|true", "3|true", "4|null", "5|true", "6|true");
        assertRows("SELECT id, (id, i) NOT IN ((1, 10), (2, -7)) FROM t ORDER BY id", "1|false", "2|false", "3|true", "4|true", "5|true", "6|true");
    }

    @Test
    @DisplayName("A subquery behind a new condition keeps the columns that only it reads")
    void subqueryKeepsItsColumns() throws SQLException {
        assertRows("SELECT a.id FROM t a JOIN p ON p.no = a.id WHERE a.b >= ALL (SELECT x.b FROM t x WHERE x.i = a.i) AND p.shop = 1 ORDER BY a.id", "1", "2", "3");
        assertRows("SELECT count(*) FROM t a WHERE (a.s, a.b) IN (SELECT x.s, x.b FROM t x WHERE x.i = a.i)", "5");
        assertRows("SELECT k.s, count(*) FROM t k WHERE k.b < ANY (SELECT x.b FROM t x WHERE x.s = k.s) GROUP BY k.s", "kim|1");
    }

    @Test
    @DisplayName("The new conditions work in UPDATE and DELETE")
    void updateAndDelete() throws SQLException {
        // when
        int updated = st.executeUpdate("UPDATE p SET name = 'x' WHERE (no, shop) IN ((1, 1), (2, 2))");
        int deleted = st.executeUpdate("DELETE FROM p WHERE name IS DISTINCT FROM 'x' AND (no, shop) > (1, 2)");

        // then
        assertEquals(2, updated);
        assertEquals(2, deleted);
        assertRows("SELECT no, shop, name FROM p ORDER BY no, shop", "1|1|x", "1|2|b", "2|2|x");
    }

    @Test
    @DisplayName("Row values of different size, or in a place for one value, are syntax errors")
    void wrongRowValues() {
        for (String condition : List.of("(no, shop) = (1, 2, 3)", "(no, shop) = 1", "no = (1, 2)", "(no, shop) IN ((1, 2), (1, 2, 3))",
                "(no, shop) IN (1, 2)", "(no, shop) IN (SELECT no FROM p)", "no IN (SELECT no, shop FROM p)", "no > ALL (SELECT no, shop FROM p)",
                "(no, shop) IN (SELECT * FROM p)", "(no, shop)", "(no, shop) + 1 = 2", "no BETWEEN (1, 2) AND 3", "name LIKE (1, 2)")) {
            assertState("42000", "SELECT name FROM p WHERE " + condition);
        }
    }

    @Test
    @DisplayName("Row values compared inside of row values over and over are refused at once")
    void nestedRowValues() {
        for (int depth : List.of(22, 40)) {
            String compared = "(1, 1) < (1, 1)";
            String inList = "(1, 1) IN ((1, 1), (1, 2), (1, 3))";
            String inSubquery = "(1, 1) < (1, 1)";
            for (int i = 0; i < depth; i++) {
                compared = "(" + compared + ", 1) < (TRUE, 1)";
                inList = "(" + inList + ", 1) IN ((TRUE, 1), (TRUE, 2), (TRUE, 3))";
                inSubquery = "((SELECT count(*) FROM p WHERE " + inSubquery + "), 1) >= (2, 1)";
            }
            for (String condition : List.of(compared, inList, inSubquery)) {
                assertState("54001", "SELECT 1 WHERE " + condition);
                assertState("54001", "DELETE FROM p WHERE " + condition);
            }
        }
    }

    @Test
    @DisplayName("One row value may hold a subquery or a condition that compares another one")
    void rowValueInsideAnother() throws SQLException {
        String count = "(SELECT count(*) FROM t WHERE (id, i) < (3, 0))";
        assertRows("SELECT no, shop FROM p WHERE (no, " + count + ") = (1, 2) ORDER BY shop", "1|1", "1|2");
        assertRows("SELECT no, shop FROM p WHERE (no, " + count + ") > (2, 1) ORDER BY no, shop", "2|1", "2|2", "3|1");
        assertRows("SELECT no, shop FROM p WHERE ((no, shop) < (2, 1), 1) >= (TRUE, 1) ORDER BY no, shop", "1|1", "1|2");
        String list = String.join(", ", Collections.nCopies(1000, "(9, 9)"));
        assertRows("SELECT no, shop FROM p WHERE (no, " + count + ") IN (" + list + ", (3, 2))", "3|1");
    }

    @Test
    @DisplayName("NEXT VALUE FOR inside a row value is refused, because it could be drawn twice")
    void nextValueInRow() throws SQLException {
        // given
        st.execute("CREATE SEQUENCE sq");

        // when / then
        assertState("0A000", "SELECT (NEXT VALUE FOR sq, 1) < (5, 5)");
        assertRows("SELECT NEXT VALUE FOR sq", "1");
    }

    @Test
    @DisplayName("NATURAL JOIN and CROSS JOIN with ON are syntax errors, FULL JOIN is not supported")
    void refusedJoins() throws SQLException {
        assertState("42000", "SELECT * FROM t NATURAL JOIN p");
        assertState("42000", "SELECT * FROM t a NATURAL LEFT JOIN p");
        assertState("42000", "SELECT * FROM t CROSS JOIN p ON t.id = p.no");
        assertState("0A000", "SELECT * FROM t FULL JOIN p ON t.id = p.no");
        assertState("0A000", "SELECT * FROM t a FULL OUTER JOIN p ON a.id = p.no");
        assertRows("SELECT count(*) FROM t CROSS JOIN p", "30");
    }

    @Test
    @DisplayName("NATURAL, FULL, ANY and ALL stay usable as names where no join or subquery follows")
    void wordsStayNames() throws SQLException {
        // given
        st.execute("CREATE TABLE natural (full INT, any INT)");
        st.executeUpdate("INSERT INTO natural (full, any) VALUES (1, 2)");

        // when / then
        assertRows("SELECT natural.full, natural.any FROM natural JOIN t ON t.id = natural.full WHERE any = 2", "1|2");
        assertRows("SELECT full.full FROM natural full WHERE full.any > 1", "1");
        assertRows("SELECT id FROM t natural WHERE natural.id = 1", "1");
    }

    @Test
    @DisplayName("A list long enough for a hash set gives NULL, TRUE and FALSE as its comparisons written out do")
    void longLists() throws SQLException {
        // given
        String rest = IntStream.range(0, 8).mapToObj(i -> "(" + (20 + i) + ", " + (200 + i) + ")").collect(Collectors.joining(", "));
        st.executeUpdate("INSERT INTO t VALUES (7, 'x', 10, NULL), (8, 'x', NULL, 100)");

        // when, then
        assertRows("SELECT id, (i, b) IN ((10, 100), " + rest + "), (i, b) NOT IN (" + rest + ") FROM t ORDER BY id",
                "1|true|true", "2|false|true", "3|false|true", "4|null|null", "5|false|true", "6|false|true", "7|null|true", "8|null|true");
        assertRows("SELECT id FROM t WHERE (i, b) NOT IN ((NULL, 100), (10, NULL), " + rest + ") ORDER BY id", "2", "3", "5");
        assertRows("SELECT id FROM t WHERE (i, b) IN ((10.0, '100'), (1E1, 7), (3.5, 9), (-7, NULL), " + rest + ", " + rest + ") ORDER BY id", "1", "6");
        assertRows("SELECT id FROM t WHERE (s, i) IN (('kim', 10), ('', '-7'), ('KIM', 10), " + rest.replaceAll("\\((\\d+)", "('$1'") + ") OR b = 9 ORDER BY id",
                "1", "2", "5", "6");
        assertRows("SELECT a.id, p.name FROM t a LEFT JOIN p ON a.id = p.no AND (p.no, p.shop) IN ((1, 2), (2, 1), " + rest + ") WHERE a.id < 4 ORDER BY a.id",
                "1|b", "2|c", "3|null");
        assertRows("SELECT i, b FROM t GROUP BY i, b HAVING (i, b) IN ((10, 7), (0, 0), " + rest + ") ORDER BY i", "0|0", "10|7");
    }

    @Test
    @DisplayName("A condition that fails beside a long list fails for the same rows as before and after it")
    void longListBesideFailure() throws SQLException {
        String rest = IntStream.range(0, 8).mapToObj(i -> "i = " + (20 + i) + " AND b = 1").collect(Collectors.joining(" OR "));
        assertRows("SELECT id FROM t WHERE i = 3 AND b = 9 OR " + rest + " OR 1 / (i - 3) = 1", "5");
        assertState("22012", "SELECT id FROM t WHERE " + rest + " OR 1 / (i - 3) = 1 OR i = 3 AND b = 9");
        assertState("22012", "SELECT id FROM t WHERE 1 / (i - 3) = 1 OR i = 3 AND b = 9 OR " + rest);
    }

    @Test
    @DisplayName("An infinite DOUBLE equals a DECIMAL beyond its range in a long list too")
    void infiniteInLongList() throws SQLException {
        st.execute("CREATE TABLE w (d DOUBLE PRECISION, i INT)");
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO w VALUES (?, 1), (0.5, 1)")) {
            ps.setDouble(1, Double.POSITIVE_INFINITY);
            ps.executeUpdate();
        }
        String rest = IntStream.range(0, 8).mapToObj(i -> " OR d = " + i + " AND i = 1").collect(Collectors.joining());
        assertRows("SELECT i FROM w WHERE d = 1E999 AND i = 1", "1");
        assertRows("SELECT i FROM w WHERE d = 1E999 AND i = 1" + rest, "1");
        assertRows("SELECT d FROM w WHERE d = 0.50 AND i = 1" + rest, "0.5");
    }

    private void assertRows(String sql, String... expected) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= columns; i++) {
                    row.add(String.valueOf(rs.getObject(i)));
                }
                out.add(String.join("|", row));
            }
        }
        assertEquals(List.of(expected), out, sql);
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.execute(sql), sql);
        assertEquals(expected, e.getSQLState(), sql + " -> " + e.getMessage());
    }
}
