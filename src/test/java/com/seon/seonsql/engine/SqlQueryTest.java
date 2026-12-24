package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SqlQueryTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    /**
     * 3값 논리 검증용. 조건 c 가 UNKNOWN 인 행은 WHERE c 와 WHERE NOT (c) 어느 쪽에도 나오지 않는다.
     * tv: 1(a=1,b=NULL) 2(a=0,b=NULL) 3(a=NULL,b=NULL) 4(a=1,b=1) 5(a=0,b=0) 6(a=5,b=5)
     */
    @Nested
    @DisplayName("NULL 3값 논리")
    class ThreeValuedLogic {
        @BeforeEach
        void createRows() throws SQLException {
            st.execute("CREATE TABLE tv (id INT PRIMARY KEY, a INT, b INT)");
            st.executeUpdate("""
                    INSERT INTO tv (id, a, b) VALUES
                    (1, 1, NULL), (2, 0, NULL), (3, NULL, NULL), (4, 1, 1), (5, 0, 0), (6, 5, 5)""");
        }

        @Test
        @DisplayName("AND: TRUE AND UNKNOWN 은 UNKNOWN, FALSE AND UNKNOWN 은 FALSE")
        void and() throws SQLException {
            assertEquals(List.of(4), ids("SELECT id FROM tv WHERE a = 1 AND b = 1 ORDER BY id"));
            assertEquals(List.of(2, 5, 6), ids("SELECT id FROM tv WHERE NOT (a = 1 AND b = 1) ORDER BY id"));
        }

        @Test
        @DisplayName("OR: TRUE OR UNKNOWN 은 TRUE, FALSE OR UNKNOWN 은 UNKNOWN")
        void or() throws SQLException {
            assertEquals(List.of(1, 4), ids("SELECT id FROM tv WHERE a = 1 OR b = 1 ORDER BY id"));
            assertEquals(List.of(5, 6), ids("SELECT id FROM tv WHERE NOT (a = 1 OR b = 1) ORDER BY id"));
        }

        @Test
        @DisplayName("IN 목록에 NULL 이 있으면 일치하지 않는 값은 UNKNOWN 이고 NOT IN 은 아무 행도 내지 않는다")
        void inWithNullInList() throws SQLException {
            assertEquals(List.of(1, 4), ids("SELECT id FROM tv WHERE a IN (1, NULL) ORDER BY id"));
            assertEquals(List.of(), ids("SELECT id FROM tv WHERE NOT (a IN (1, NULL)) ORDER BY id"));
            assertEquals(List.of(), ids("SELECT id FROM tv WHERE a NOT IN (1, NULL) ORDER BY id"));
        }

        @Test
        @DisplayName("IN 목록에 NULL 이 없으면 NULL 피연산자만 UNKNOWN")
        void inWithoutNull() throws SQLException {
            assertEquals(List.of(1, 4), ids("SELECT id FROM tv WHERE a IN (1, 9) ORDER BY id"));
            assertEquals(List.of(2, 5, 6), ids("SELECT id FROM tv WHERE a NOT IN (1, 9) ORDER BY id"));
        }

        @Test
        @DisplayName("BETWEEN: NULL 피연산자는 UNKNOWN")
        void betweenWithNullOperand() throws SQLException {
            assertEquals(List.of(4, 5), ids("SELECT id FROM tv WHERE b BETWEEN 0 AND 1 ORDER BY id"));
            assertEquals(List.of(6), ids("SELECT id FROM tv WHERE NOT (b BETWEEN 0 AND 1) ORDER BY id"));
            assertEquals(List.of(6), ids("SELECT id FROM tv WHERE b NOT BETWEEN 0 AND 1 ORDER BY id"));
        }

        @Test
        @DisplayName("BETWEEN: 경계 하나가 NULL 이어도 다른 경계에서 거짓이면 FALSE")
        void betweenWithNullBound() throws SQLException {
            // a BETWEEN 2 AND NULL == (a >= 2 AND a <= NULL): a=0,1 -> FALSE, a=5 -> UNKNOWN
            assertEquals(List.of(), ids("SELECT id FROM tv WHERE a BETWEEN 2 AND NULL ORDER BY id"));
            assertEquals(List.of(1, 2, 4, 5), ids("SELECT id FROM tv WHERE NOT (a BETWEEN 2 AND NULL) ORDER BY id"));
            assertEquals(List.of(1, 2, 4, 5), ids("SELECT id FROM tv WHERE a NOT BETWEEN 2 AND NULL ORDER BY id"));
        }

        @Test
        @DisplayName("IS [NOT] TRUE / FALSE never yields UNKNOWN")
        void isTruth() throws SQLException {
            assertEquals(List.of(2, 3, 5, 6), ids("SELECT id FROM tv WHERE (a = 1) IS NOT TRUE ORDER BY id"));
            assertEquals(List.of(1, 4), ids("SELECT id FROM tv WHERE (a = 1) IS TRUE ORDER BY id"));
            assertEquals(List.of(2, 5, 6), ids("SELECT id FROM tv WHERE (a = 1) IS FALSE ORDER BY id"));
            assertEquals(List.of(1, 3, 4), ids("SELECT id FROM tv WHERE (a = 1) IS NOT FALSE ORDER BY id"));
            assertEquals(List.of("false:false:true"), strings("SELECT NULL IS TRUE, NULL IS FALSE, NULL IS NOT TRUE"));
        }

        @Test
        @DisplayName("NULL = NULL 은 UNKNOWN 이고 IS NULL 로만 찾는다")
        void nullEquality() throws SQLException {
            assertEquals(List.of(), ids("SELECT id FROM tv WHERE a = NULL ORDER BY id"));
            assertEquals(List.of(), ids("SELECT id FROM tv WHERE NOT (a = NULL) ORDER BY id"));
            assertEquals(List.of(3), ids("SELECT id FROM tv WHERE a IS NULL ORDER BY id"));
            assertEquals(List.of(1, 2, 4, 5, 6), ids("SELECT id FROM tv WHERE a IS NOT NULL ORDER BY id"));
        }
    }

    @Nested
    @DisplayName("JOIN")
    class Joins {
        @BeforeEach
        void createRows() throws SQLException {
            st.execute("CREATE TABLE dept (id INT PRIMARY KEY, name VARCHAR(20))");
            st.execute("CREATE TABLE emp (id INT PRIMARY KEY, name VARCHAR(20), dept_id INT)");
            st.executeUpdate("INSERT INTO dept (id, name) VALUES (10, 'dev'), (20, 'ops'), (30, 'empty')");
            st.executeUpdate("""
                    INSERT INTO emp (id, name, dept_id) VALUES
                    (1, 'kim', 10), (2, 'lee', 10), (3, 'park', 20), (4, 'choi', NULL), (5, 'jung', 99)""");
        }

        @Test
        @DisplayName("INNER JOIN 은 양쪽에 짝이 있는 행만 낸다")
        void innerJoin() throws SQLException {
            assertEquals(List.of("kim:dev", "lee:dev", "park:ops"), strings("""
                    SELECT e.name, d.name FROM emp e INNER JOIN dept d ON e.dept_id = d.id ORDER BY e.id"""));
        }

        @Test
        @DisplayName("LEFT JOIN 은 짝이 없는 왼쪽 행을 NULL 로 채운다")
        void leftJoin() throws SQLException {
            assertEquals(List.of("kim:dev", "lee:dev", "park:ops", "choi:null", "jung:null"), strings("""
                    SELECT e.name, d.name FROM emp e LEFT JOIN dept d ON e.dept_id = d.id ORDER BY e.id"""));
        }

        @Test
        @DisplayName("LEFT JOIN 후 오른쪽 IS NULL 로 짝 없는 행만 고른다")
        void leftJoinAntiPattern() throws SQLException {
            assertEquals(List.of("empty"), strings("""
                    SELECT d.name FROM dept d LEFT JOIN emp e ON e.dept_id = d.id WHERE e.id IS NULL ORDER BY d.id"""));
        }
    }

    @Nested
    @DisplayName("GROUP BY 와 집계")
    class Grouping {
        @Test
        @DisplayName("GROUP BY + HAVING 으로 그룹을 거른다")
        void groupByHaving() throws SQLException {
            st.execute("CREATE TABLE sales (id INT PRIMARY KEY, region VARCHAR(10), amount INT)");
            st.executeUpdate("""
                    INSERT INTO sales (id, region, amount) VALUES
                    (1, 'east', 10), (2, 'east', 20), (3, 'west', 5), (4, 'north', 7), (5, 'north', 8), (6, 'north', NULL)""");

            assertEquals(List.of("east:2:30", "north:3:15", "west:1:5"), strings("""
                    SELECT region, COUNT(*), SUM(amount) FROM sales GROUP BY region ORDER BY region"""));
            assertEquals(List.of("east:2:30", "north:3:15"), strings("""
                    SELECT region, COUNT(*), SUM(amount) FROM sales GROUP BY region HAVING COUNT(*) >= 2 ORDER BY region"""));
            assertEquals(List.of("north:2"), strings("""
                    SELECT region, COUNT(amount) FROM sales GROUP BY region HAVING SUM(amount) < 20 AND COUNT(*) > 1 ORDER BY region"""));
        }

        @Test
        @DisplayName("빈 테이블 집계: COUNT 는 0, SUM/MIN/MAX/AVG 는 NULL 인 한 행")
        void aggregatesOnEmptyTable() throws SQLException {
            st.execute("CREATE TABLE empty_t (id INT PRIMARY KEY, v INT)");
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COUNT(v), SUM(v), MIN(v), MAX(v), AVG(v) FROM empty_t")) {
                assertTrue(rs.next());
                assertEquals(0L, rs.getLong(1));
                assertFalse(rs.wasNull());
                assertEquals(0L, rs.getLong(2));
                assertFalse(rs.wasNull());
                for (int col = 3; col <= 6; col++) {
                    assertNull(rs.getObject(col), "column " + col);
                }
                assertFalse(rs.next());
            }
        }

        @Test
        @DisplayName("집계는 NULL 을 건너뛴다")
        void aggregatesSkipNull() throws SQLException {
            st.execute("CREATE TABLE agg (id INT PRIMARY KEY, v INT)");
            st.executeUpdate("INSERT INTO agg (id, v) VALUES (1, 10), (2, NULL), (3, 30)");
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COUNT(v), SUM(v), MIN(v), MAX(v), AVG(v) FROM agg")) {
                assertTrue(rs.next());
                assertEquals(3L, rs.getLong(1));
                assertEquals(2L, rs.getLong(2));
                assertEquals(40L, rs.getLong(3));
                assertEquals(10L, rs.getLong(4));
                assertEquals(30L, rs.getLong(5));
                assertEquals(20.0, rs.getDouble(6), 1e-9);
            }
        }
    }

    @Nested
    @DisplayName("ORDER BY 와 LIMIT/OFFSET")
    class Ordering {
        @BeforeEach
        void createRows() throws SQLException {
            st.execute("CREATE TABLE o (id INT PRIMARY KEY, v INT)");
            st.executeUpdate("INSERT INTO o (id, v) VALUES (1, 20), (2, NULL), (3, 10), (4, 30), (5, NULL)");
        }

        @Test
        @DisplayName("NULLS FIRST / NULLS LAST 는 ASC, DESC 모두에서 지켜진다")
        void nullsFirstLast() throws SQLException {
            assertEquals(List.of(2, 5, 3, 1, 4), ids("SELECT id FROM o ORDER BY v ASC NULLS FIRST, id"));
            assertEquals(List.of(3, 1, 4, 2, 5), ids("SELECT id FROM o ORDER BY v ASC NULLS LAST, id"));
            assertEquals(List.of(2, 5, 4, 1, 3), ids("SELECT id FROM o ORDER BY v DESC NULLS FIRST, id"));
            assertEquals(List.of(4, 1, 3, 2, 5), ids("SELECT id FROM o ORDER BY v DESC NULLS LAST, id"));
        }

        @Test
        @DisplayName("LIMIT 과 OFFSET 은 정렬 뒤에 적용된다")
        void limitOffset() throws SQLException {
            assertEquals(List.of(1, 2), ids("SELECT id FROM o ORDER BY id LIMIT 2"));
            assertEquals(List.of(2, 3), ids("SELECT id FROM o ORDER BY id LIMIT 2 OFFSET 1"));
            assertEquals(List.of(4, 5), ids("SELECT id FROM o ORDER BY id LIMIT 10 OFFSET 3"));
            assertEquals(List.of(), ids("SELECT id FROM o ORDER BY id LIMIT 2 OFFSET 5"));
            assertEquals(List.of(4, 1), ids("SELECT id FROM o ORDER BY v DESC NULLS LAST LIMIT 2"));
            assertEquals(List.of(3, 4), ids("SELECT id FROM o ORDER BY id OFFSET 2 ROWS FETCH FIRST 2 ROWS ONLY"));
        }
    }

    @Nested
    @DisplayName("phase 3 value semantics")
    class Phase3Semantics {
        @Test
        @DisplayName("aggregates inside CASE / IS NULL / BETWEEN / IN / LIKE, nested aggregate is 42803")
        void aggregatesInsideExpressions() throws SQLException {
            st.execute("CREATE TABLE g (k INT, v INT)");
            st.executeUpdate("INSERT INTO g (k, v) VALUES (1, 10), (1, 20), (2, NULL), (2, 5), (3, NULL)");
            assertEquals(List.of("1:big", "2:small", "3:small"),
                    strings("SELECT k, CASE WHEN SUM(v) > 20 THEN 'big' ELSE 'small' END FROM g GROUP BY k ORDER BY k"));
            assertEquals(List.of(3), ids("SELECT k FROM g GROUP BY k HAVING MAX(v) IS NULL"));
            assertEquals(List.of(2), ids("SELECT k FROM g GROUP BY k HAVING SUM(v) BETWEEN 1 AND 10"));
            assertEquals(List.of(1), ids("SELECT k FROM g GROUP BY k HAVING COUNT(v) IN (2)"));
            assertEquals(List.of(1), ids("SELECT k FROM g GROUP BY k HAVING CAST(SUM(v) AS VARCHAR) LIKE '3%'"));
            assertEquals(List.of("21"), strings("SELECT COALESCE(MAX(v), 0) + 1 + SUM(v) - SUM(v) + 0 * COUNT(*) FROM g WHERE k = 1 AND v > 15 OR v = 30"));
            assertState("42803", "SELECT SUM(MAX(v)) FROM g");
            assertState("42803", "SELECT k FROM g WHERE COUNT(*) > 1");
        }

        @Test
        @DisplayName("ORDER BY integer literal is a select-list position; out of range is 42000")
        void orderByPosition() throws SQLException {
            st.execute("CREATE TABLE o2 (id INT PRIMARY KEY, v INT)");
            st.executeUpdate("INSERT INTO o2 (id, v) VALUES (1, 20), (2, NULL), (3, 10), (4, 30), (5, NULL)");
            assertEquals(List.of("4:30", "1:20", "3:10", "2:null", "5:null"), strings("SELECT id, v FROM o2 ORDER BY 2 DESC, 1"));
            assertEquals(List.of(5, 4, 3, 2, 1), ids("SELECT * FROM o2 ORDER BY 1 DESC"));
            assertState("42000", "SELECT id, v FROM o2 ORDER BY 9");
            assertState("42000", "SELECT id FROM o2 ORDER BY 0");
        }

        @Test
        @DisplayName("FETCH FIRST ROW ONLY, leading-dot numbers, long-overflowing integer literals")
        void parserForms() throws SQLException {
            st.execute("CREATE TABLE f (id INT PRIMARY KEY)");
            st.executeUpdate("INSERT INTO f (id) VALUES (3), (1), (2)");
            assertEquals(List.of(1), ids("SELECT id FROM f ORDER BY id FETCH FIRST ROW ONLY"));
            assertEquals(List.of(1), ids("SELECT id FROM f ORDER BY id FETCH NEXT 1 ROWS ONLY"));
            assertEquals(List.of("1.5"), strings("SELECT .5 + 1"));
            assertEquals(List.of("99999999999999999999"), strings("SELECT 99999999999999999999"));
        }

        @Test
        @DisplayName("SUBSTRING uses the standard window and rejects a negative length with 22011")
        void substring() throws SQLException {
            assertEquals(List.of("ab:bc::abc"), strings("SELECT SUBSTRING('abcdef', 0, 3), SUBSTRING('abc', 2), SUBSTRING('abc', 9, 2), SUBSTRING('abc', -5, 100)"));
            assertState("22011", "SELECT SUBSTRING('abc', 2, -1)");
            assertState("22012", "SELECT 1 / 0");
            assertState("22003", "SELECT 2147483647 + 1");
        }

        @Test
        @DisplayName("INT index probes with fractional and out-of-range constants keep exact semantics")
        void integerIndexProbeBounds() throws SQLException {
            st.execute("CREATE TABLE ix (a INT PRIMARY KEY)");
            st.executeUpdate("INSERT INTO ix (a) VALUES (4), (5), (6)");
            assertEquals(List.of(4, 5), ids("SELECT a FROM ix WHERE a < 5.7 ORDER BY a"));
            assertEquals(List.of(4, 5), ids("SELECT a FROM ix WHERE 5.7 > a ORDER BY a"));
            assertEquals(List.of(), ids("SELECT a FROM ix WHERE a = 5.5"));
            assertEquals(List.of(5, 6), ids("SELECT a FROM ix WHERE a > 4.2 ORDER BY a"));
            assertEquals(List.of(5, 6), ids("SELECT a FROM ix WHERE a >= 4.7 ORDER BY a"));
            assertEquals(List.of(5), ids("SELECT a FROM ix WHERE a IN (5, 5.5) ORDER BY a"));
            assertEquals(List.of(5), ids("SELECT a FROM ix WHERE a BETWEEN 4.5 AND 5.5 ORDER BY a"));
            assertEquals(List.of(), ids("SELECT a FROM ix WHERE a > 9999999999"));
            assertEquals(List.of(4, 5, 6), ids("SELECT a FROM ix WHERE a < 9999999999 ORDER BY a"));
            assertEquals(List.of(), ids("SELECT a FROM ix WHERE a = 4294967300"));
        }

        @Test
        @DisplayName("hash join matches INT keys with DECIMAL keys")
        void hashJoinAcrossNumericTypes() throws SQLException {
            st.execute("CREATE TABLE hi (id INT)");
            st.execute("CREATE TABLE hd (k DECIMAL(5, 2))");
            st.executeUpdate("INSERT INTO hi (id) VALUES (1), (2), (3)");
            st.executeUpdate("INSERT INTO hd (k) VALUES (1.00), (2.50), (3)");
            assertEquals(List.of(1, 3), ids("SELECT hi.id FROM hi JOIN hd ON hi.id = hd.k ORDER BY hi.id"));
            assertEquals(List.of(1, 2, 3), ids("SELECT hi.id FROM hi LEFT JOIN hd ON hi.id = hd.k ORDER BY hi.id"));
        }
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> {
            try (ResultSet rs = st.executeQuery(sql)) {
                while (rs.next()) {
                    rs.getObject(1);
                }
            }
        });
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    private List<Integer> ids(String sql) throws SQLException {
        List<Integer> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getInt(1));
            }
        }
        return out;
    }

    private List<String> strings(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            int cols = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) {
                        sb.append(':');
                    }
                    sb.append(rs.getString(i));
                }
                out.add(sb.toString());
            }
        }
        return out;
    }
}
