package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Aggregates give the same whether rows are added up while they are read or kept first. */
class AggregationTest {
    private static final String OVERFLOW = "22003";
    private static final String DIVISION_BY_ZERO = "22012";

    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, g INT, a INT, big BIGINT, n DECIMAL(10,2), f DOUBLE, c VARCHAR(20), d DATE)");
        st.execute("""
                INSERT INTO t VALUES
                (1, 1, 5, 9223372036854775807, 1.50, 0.5, 'b', '2024-01-02'),
                (2, 2, 7, 1, 2.25, -0.0, 'a', '2024-01-01'),
                (3, 1, NULL, 1, NULL, 2.5, NULL, NULL),
                (4, NULL, 5, 3, 1.50, NULL, 'b', '2024-01-02'),
                (5, 2, 8, 4, -9.99, 1e10, 'c', '1969-12-31'),
                (6, NULL, NULL, NULL, 0.00, 0.1, '', NULL)""");
        st.execute("CREATE TABLE e (id INT PRIMARY KEY, g INT, a INT)");
        st.execute("CREATE TABLE one (k INT)");
        st.execute("INSERT INTO one VALUES (1)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= columns; i++) {
                    Object v = rs.getObject(i);
                    row.add(v == null ? "null" : v.toString());
                }
                out.add(String.join(":", row));
            }
        }
        return out;
    }

    /** @return the rows with their Java types, or the error */
    private String outcome(String sql) {
        StringBuilder out = new StringBuilder();
        try (ResultSet rs = st.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                for (int i = 1; i <= columns; i++) {
                    Object v = rs.getObject(i);
                    out.append(v == null ? "null" : v.getClass().getSimpleName() + " " + v).append(", ");
                }
                out.append('\n');
            }
            return out.toString();
        } catch (SQLException e) {
            return e.getSQLState() + " " + e.getMessage();
        }
    }

    /** Same value and errors as expr, but a subquery makes the groups keep their rows until the aggregate is asked for. */
    private static String keepingRows(String expr) {
        return "COALESCE(" + expr + ", (SELECT k FROM one WHERE k = 2))";
    }

    private String failure(String sql) {
        return outcome(sql).substring(0, 5);
    }

    @ParameterizedTest
    @ValueSource(strings = {"id", "g", "a", "big", "n", "f", "c", "d"})
    @DisplayName("읽으면서 더한 결과가 행을 모은 것, 조인한 것, 잠근 것과 같다")
    void everyWayGivesTheSame(String column) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            Random r = new Random(column.hashCode());
            for (int id = 7; id < 300; id++) {
                ps.setInt(1, id);
                Object[] row = {r.nextInt(20), r.nextInt(50), r.nextLong() >> 12, r.nextInt(100_000) / 100.0, r.nextGaussian(), "c" + r.nextInt(9), "2024-02-0" + (1 + r.nextInt(9))};
                for (int i = 0; i < row.length; i++) {
                    ps.setObject(i + 2, r.nextInt(9) == 0 ? null : row[i]);
                }
                ps.executeUpdate();
            }
        }
        for (String function : List.of("COUNT(", "SUM(", "AVG(", "MIN(", "MAX(", "COUNT(DISTINCT ", "SUM(DISTINCT ", "AVG(DISTINCT ", "MAX(DISTINCT ")) {
            for (String tail : List.of(" WHERE id > 1", "", " GROUP BY g", " GROUP BY c, g HAVING COUNT(*) > 1", " WHERE id < 0", " WHERE id < 0 GROUP BY g")) {
                String select = "SELECT COUNT(*), " + function + column + ") FROM t";
                String expected = outcome("SELECT COUNT(*), " + function + keepingRows(column) + ") FROM t" + tail);
                assertEquals(expected, outcome(select + tail), select + tail);
                assertEquals(expected, outcome("SELECT COUNT(*), " + function + "COALESCE(" + column + ", " + column + ")) FROM t" + tail), select + tail);
                assertEquals(expected, outcome(select + " JOIN one ON k = 1" + tail), "joined " + select + tail);
                assertEquals(expected, outcome(select + tail + " FOR UPDATE"), "locked " + select + tail);
                assertEquals(expected, outcome(select + tail.replace("BY g", "BY COALESCE(g, g)")), "key that may fail " + select + tail);
            }
        }
    }

    @Test
    @DisplayName("행이 없거나 모두 NULL 이면 COUNT 는 0, 나머지는 NULL 이다")
    void nothingToAdd() throws SQLException {
        String all = "SELECT COUNT(*), COUNT(a), SUM(a), AVG(a), MIN(a), MAX(a), COUNT(DISTINCT a), SUM(DISTINCT a) FROM ";
        assertEquals(List.of("0:0:null:null:null:null:0:null"), rows(all + "e"));
        assertEquals(List.of(), rows(all + "e GROUP BY g"));
        assertEquals(List.of("2:0:null:null:null:null:0:null"), rows(all + "t WHERE id IN (3, 6)"));
        assertEquals(List.of("1:0:null:null:null:null:0:null", "1:0:null:null:null:null:0:null"), rows(all + "t WHERE a IS NULL GROUP BY g"));
        assertEquals(List.of("1"), rows("SELECT 1 FROM e HAVING COUNT(*) = 0"));
    }

    @Test
    @DisplayName("SUM 넘침은 그 값을 쓰는 묶음에서만 오류다")
    void overflowOnlyWhereItIsUsed() throws SQLException {
        assertEquals(OVERFLOW, failure("SELECT SUM(big) FROM t"));
        assertEquals(OVERFLOW, failure("SELECT g, SUM(big) FROM t GROUP BY g"));
        assertEquals(List.of("2:5", "null:3"), rows("SELECT g, SUM(big) FROM t GROUP BY g HAVING g = 2 OR g IS NULL"));
        assertEquals(List.of("1:many", "2:5", "null:3"),
                rows("SELECT g, CASE WHEN MAX(big) > 100 THEN 'many' ELSE CAST(SUM(big) AS VARCHAR(20)) END FROM t GROUP BY g"));
        assertEquals(OVERFLOW, failure("SELECT g FROM t GROUP BY g ORDER BY SUM(big)"));
        assertEquals(List.of("1"), rows("SELECT g FROM t WHERE g = 1 GROUP BY g ORDER BY SUM(big)"));
        assertEquals(List.of(), rows("SELECT id FROM t WHERE id = 1 AND EXISTS (SELECT SUM(big) FROM t HAVING COUNT(*) > 99)"));
    }

    @Test
    @DisplayName("NaN 의 AVG 는 그 값을 쓸 때 오류고 SUM, MIN, MAX 는 오류가 아니다")
    void averageOfNaN() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (id, g, f) VALUES (?, 3, ?)")) {
            ps.setInt(1, 7);
            ps.setDouble(2, Double.NaN);
            ps.executeUpdate();
            ps.setInt(1, 8);
            ps.setDouble(2, 1.5);
            ps.executeUpdate();
        }
        assertEquals(OVERFLOW, failure("SELECT AVG(f) FROM t"));
        assertEquals(List.of("NaN:1.5:NaN:2"), rows("SELECT SUM(f), MIN(f), MAX(f), COUNT(DISTINCT f) FROM t WHERE g = 3"));
        assertEquals(List.of("2:5.0E9"), rows("SELECT g, AVG(f) FROM t GROUP BY g HAVING g = 2"));
    }

    @Test
    @DisplayName("여러 오류가 있으면 WHERE, GROUP BY, HAVING, SELECT 순서로 먼저 나는 것이 나온다")
    void firstErrorWins() {
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big) FROM t WHERE 1 / (id - 6) < 5"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big) FROM t WHERE 1 / (id - 6) < 5 GROUP BY 9"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT nope FROM t WHERE 1 / (id - 6) < 5 GROUP BY g"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big) FROM t GROUP BY 1 / (id - 6)"));
        assertEquals(OVERFLOW, failure("SELECT SUM(big), SUM(1 / (id - 6)) FROM t"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(1 / (id - 6)), SUM(big) FROM t"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big) FROM t HAVING SUM(1 / (id - 6)) > 0"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big * (1 / (id - 6))) FROM t"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a / (id - 4)", "10 / (id - 9)", "CAST(c AS INT)", "big * 2", "n / a", "big + 0 / (id - 6)", "CAST(n AS DECIMAL(2,1))",
            "SUBSTRING(c, 1, 3 - id)", "CASE WHEN id = 5 THEN 1 / 0 WHEN id = 2 THEN CAST(c AS INT) ELSE big END", "c + 1", "COUNT(*)", "nope"})
    @DisplayName("실패하는 인자도 행을 모아서 계산한 것과 값과 오류가 같다")
    void failingArgumentsGiveTheSame(String expr) {
        for (String function : List.of("COUNT(", "SUM(", "AVG(", "MIN(", "MAX(", "SUM(DISTINCT ")) {
            String direct = function + expr + ")";
            String kept = function + keepingRows(expr) + ")";
            for (String query : List.of("SELECT # FROM t", "SELECT # FROM t WHERE id < 0", "SELECT # FROM t WHERE id < 4", "SELECT g, # FROM t GROUP BY g",
                    "SELECT g, # FROM t GROUP BY g HAVING g = 1", "SELECT g, # FROM t GROUP BY g HAVING g IS NULL", "SELECT id, # FROM t GROUP BY id",
                    "SELECT g, CASE WHEN g = 2 THEN # END FROM t GROUP BY g", "SELECT SUM(big), # FROM t", "SELECT #, SUM(big) FROM t",
                    "SELECT g FROM t GROUP BY g ORDER BY #", "SELECT COUNT(*) FROM t ORDER BY #", "SELECT # FROM t JOIN one ON k = 1",
                    "SELECT x.id, (SELECT # FROM t WHERE t.id <= x.id) FROM t x")) {
                assertEquals(outcome(query.replace("#", kept)), outcome(query.replace("#", direct)), query.replace("#", direct));
            }
        }
    }

    @Test
    @DisplayName("인자의 오류는 뒤쪽 행에서 나도 앞쪽 행의 SUM 넘침보다 먼저고, 인자끼리는 첫 행의 것이다")
    void argumentErrorComesFirst() {
        assertEquals(OVERFLOW, failure("SELECT SUM(big + 0 / (id - 6)) FROM t WHERE id < 6"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(big + 0 / (id - 6)) FROM t"));
        assertEquals("22P02", failure("SELECT SUM(CASE id WHEN 2 THEN CAST(c AS INT) WHEN 4 THEN 1 / 0 ELSE big END) FROM t"));
        assertEquals(DIVISION_BY_ZERO, failure("SELECT SUM(CASE id WHEN 4 THEN CAST(c AS INT) WHEN 2 THEN 1 / 0 ELSE big END) FROM t"));
    }

    @Test
    @DisplayName("묻지 않은 집계는 인자가 실패해도 오류가 아니고, 시퀀스도 나아가지 않는다")
    void unaskedArgumentsDoNothing() throws SQLException {
        assertEquals(List.of("1:-13", "2:5"), rows("SELECT g, SUM(10 / (id - 4)) FROM t GROUP BY g HAVING g IS NOT NULL"));
        assertEquals(List.of("1:-13", "2:5", "null:0"),
                rows("SELECT g, CASE WHEN COUNT(g) = 0 THEN 0 ELSE SUM(10 / (id - 4)) END FROM t GROUP BY g"));
        assertEquals(List.of("6"), rows("SELECT COUNT(*) FROM t ORDER BY SUM(10 / (id - 4))"));
        st.execute("CREATE SEQUENCE s START WITH 1");
        assertEquals(List.of("1"), rows("SELECT CASE WHEN COUNT(*) > 0 THEN 1 ELSE SUM(a + NEXT VALUE FOR s) END FROM t"));
        assertEquals(List.of("1"), rows("SELECT CASE WHEN COUNT(*) > 0 THEN 1 ELSE SUM((SELECT NEXT VALUE FOR s FROM one)) END FROM t"));
        assertEquals(List.of("1"), rows("SELECT NEXT VALUE FOR s"));
    }

    @Test
    @DisplayName("식 안의 집계, 묶지 않은 컬럼, 집계로 정렬")
    void aggregatesInsideExpressions() throws SQLException {
        assertEquals(List.of("5"), rows("SELECT SUM(a) / COUNT(*) + 1 FROM t WHERE id < 7"));
        // id is the one of the first row of the group
        assertEquals(List.of("1:1:2", "2:2:2", "4:null:2"), rows("SELECT id, g, COUNT(*) FROM t GROUP BY g"));
        assertEquals(List.of("2:15", "null:5", "1:5"), rows("SELECT g, SUM(a) FROM t GROUP BY g ORDER BY SUM(a) DESC, MIN(id) DESC"));
        assertEquals(List.of("2:15"), rows("SELECT g, SUM(a) FROM t GROUP BY g HAVING SUM(a) > 5 ORDER BY SUM(a) + COUNT(*), g"));
    }

    @Test
    @DisplayName("같은 컬럼의 집계는 함께 쓰지만 상수만 다른 식은 따로 센다")
    void equalLookingCallsStayApart() throws SQLException {
        assertEquals(List.of("25:25:25:5:25.0:25.00"),
                rows("SELECT SUM(a), SUM(t.a), SUM(A), COUNT(1) - 1, SUM(a * 1.0), SUM(a * 1.00) FROM t"));
        assertEquals(List.of("1:1.0:1.00"), rows("SELECT MAX(1), MAX(1.0), MAX(1.00) FROM t"));
        assertEquals(List.of("4:3:25:20"), rows("SELECT COUNT(a), COUNT(DISTINCT a), SUM(a), SUM(DISTINCT a) FROM t"));
    }

    @Test
    @DisplayName("하위 질의의 집계는 바깥 행의 컬럼을 더할 수 있다")
    void outerColumnsInAggregates() throws SQLException {
        assertEquals(List.of("1:30:5", "2:42:7", "3:null:null", "5:48:8"),
                rows("SELECT id, (SELECT SUM(x.a) FROM t), (SELECT MAX(x.a) FROM one) FROM t x WHERE id IN (1, 2, 3, 5) ORDER BY id"));
        assertEquals(List.of("1:10", "2:14"),
                rows("SELECT id, (SELECT SUM(y.a) + x.a FROM t y WHERE y.a = x.a AND y.id < 4) FROM t x WHERE id < 3"));
        assertEquals(List.of("0:null", "0:null"), rows("SELECT (SELECT COUNT(x.a) FROM e), (SELECT SUM(x.a) FROM e) FROM t x WHERE id < 3"));
        assertEquals(List.of("6:5", "6:7"), rows("SELECT (SELECT COUNT(*) FROM t GROUP BY x.a), (SELECT x.a FROM t GROUP BY x.a) FROM t x WHERE id < 3"));
    }

    @Test
    @DisplayName("같은 값의 묶음은 처음 나온 순서로, 처음 나온 모양으로 하나다")
    void groupKeys() throws SQLException {
        st.execute("CREATE TABLE k (n DECIMAL, f DOUBLE, c VARCHAR(5))");
        st.execute("INSERT INTO k VALUES (1.00, CAST('-0.0' AS DOUBLE), NULL), (NULL, 0.0, 'a'), (1.0, 1, NULL), (1, NULL, 'A'), (NULL, 0, 'a')");

        assertEquals(rows("SELECT COALESCE(n, n), COUNT(*) FROM k GROUP BY COALESCE(n, n), 'x'"), rows("SELECT n, COUNT(*) FROM k GROUP BY n"));
        assertEquals(List.of("1.00:3", "null:2"), rows("SELECT n, COUNT(*) FROM k GROUP BY n"));
        assertEquals(List.of("-0.0:3", "1.0:1", "null:1"), rows("SELECT f, COUNT(*) FROM k GROUP BY f"));
        assertEquals(List.of("null:2", "a:2", "A:1"), rows("SELECT c, COUNT(*) FROM k GROUP BY c"));
        assertEquals(List.of("1.00:null:2", "null:a:2", "1:A:1"), rows("SELECT n, c, COUNT(*) FROM k GROUP BY n, c"));
        assertEquals(List.of("1:2"), rows("SELECT COUNT(DISTINCT n), COUNT(DISTINCT f) FROM k"));
    }

    @Test
    @DisplayName("시퀀스는 집계마다 행 수만큼만 나아가고 정렬이 다시 부르지 않는다")
    void sequencesAdvanceOncePerRow() throws SQLException {
        st.execute("CREATE SEQUENCE s START WITH 1");

        assertEquals(List.of("21"), rows("SELECT SUM(NEXT VALUE FOR s) FROM t"));
        assertEquals(List.of("7"), rows("SELECT NEXT VALUE FOR s"));
        assertEquals(List.of("6"), rows("SELECT COUNT(a) + 2 FROM t WHERE NEXT VALUE FOR s > 0"));
        assertEquals(List.of("14"), rows("SELECT NEXT VALUE FOR s"));
        assertEquals(3, rows("SELECT g FROM t GROUP BY g ORDER BY SUM(NEXT VALUE FOR s)").size());
        assertEquals(List.of("21"), rows("SELECT NEXT VALUE FOR s"));
    }

    @Test
    @DisplayName("집계 안의 집계는 행이 있을 때만 오류다")
    void nestedAggregate() throws SQLException {
        assertEquals("42803", failure("SELECT SUM(COUNT(*)) FROM t"));
        assertEquals(List.of("null"), rows("SELECT SUM(COUNT(*)) FROM e"));
    }

    @Test
    @DisplayName("Aggregates of plain columns, which are read without objects, equal those of an expression with the same values")
    void plainColumns() throws SQLException {
        st.execute("CREATE TABLE p (a INT, b BIGINT, n DECIMAL(10,2), w DECIMAL, f DOUBLE, c VARCHAR(20), d DATE, ts TIMESTAMP, ok BOOLEAN)");
        String[][] cells = {
                {"5", "-3", "2147483647", "-2147483648", "0"}, {"7", "-1", "9223372036854775807", "-9223372036854775808", "0"},
                {"1.50", "-0.25", "99999999.99", "0"}, {"1.0", "1.00", "92233720368547758.07", "12345678901234567890123.456", "0.000", "3"},
                {"0.5", "-0.0", "0.0", "1e300", "0.1", "123456.789"}, {"'a'", "'b'", "''", "'5'"}, {"'2024-01-01'", "'1969-12-31'", "'2024-01-02'"},
                {"'2024-01-01 10:00:00.5'", "'2024-01-01 10:00:00'"}, {"TRUE", "FALSE"}};
        List<String> columns = List.of("a", "b", "n", "w", "f", "c", "d", "ts", "ok");
        Random random = new Random(29);
        int errors = 0;
        for (int round = 0; round < 12; round++) {
            st.execute("DELETE FROM p");
            for (int i = random.nextInt(4) * 10; i >= 0; i--) {
                List<String> row = new ArrayList<>();
                for (String[] cell : cells) {
                    row.add(random.nextInt(5) == 0 ? "NULL" : cell[random.nextInt(round % 3 == 0 ? cell.length : 2)]);
                }
                st.execute("INSERT INTO p VALUES (" + String.join(", ", row) + ")");
            }
            for (String where : List.of("", " WHERE a > 0", " WHERE a > 0 AND c = 'nothing'")) {
                for (String key : List.of("", "a", "b", "n", "w", "f", "c", "d", "ts", "ok")) {
                    for (String column : columns) {
                        String by = key.isEmpty() ? "" : " GROUP BY " + key;
                        String select = key.isEmpty() ? "" : key + ", ";
                        String functions = "COUNT(*), COUNT(%1$s), MIN(%1$s), MAX(%1$s), COUNT(DISTINCT %1$s)"
                                + (random.nextInt(columns.indexOf(column) < 5 ? 1 : 4) == 0 ? ", SUM(%1$s), AVG(%1$s), SUM(DISTINCT %1$s)" : "");
                        String plain = "SELECT " + select + functions.formatted(column) + " FROM p" + where + by;
                        String kept = "SELECT " + select + functions.formatted("COALESCE(" + column + ", " + column + ")") + " FROM p" + where + by;
                        String expected = outcome(kept);
                        assertEquals(expected, outcome(plain), plain);
                        errors += !expected.startsWith("[") ? 1 : 0;
                        if (!key.isEmpty()) {
                            assertEquals(expected, outcome("SELECT " + select.replace(key, "COALESCE(" + key + ", " + key + ")") + functions.formatted(column)
                                    + " FROM p" + where + " GROUP BY COALESCE(" + key + ", " + key + ")"), plain);
                        }
                    }
                }
            }
        }
        assertTrue(errors > 20, errors + " errors");
    }
}
