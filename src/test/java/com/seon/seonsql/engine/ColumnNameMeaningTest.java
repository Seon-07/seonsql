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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What column names mean and when a bad one fails must not depend on looking names up before rows are read. */
class ColumnNameMeaningTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, up INT, a INT, c VARCHAR(20), at TIMESTAMP)");
        st.execute("INSERT INTO t VALUES (1, NULL, 5, 'ab', '2024-01-01 10:00:00'), (2, 1, 7, 'B', '2024-01-02 10:00:00'), (3, 1, 5, NULL, NULL)");
        st.execute("CREATE TABLE e (id INT PRIMARY KEY, a INT, c VARCHAR(20))");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("같은 테이블끼리의 조인은 별칭마다 자기 행을 읽는다")
    void selfJoin() throws SQLException {
        assertEquals(List.of("2:1:7:5", "3:1:5:5"), rows("SELECT x.id, y.id, x.a, y.a FROM t x JOIN t y ON x.up = y.id ORDER BY x.id"));
        assertEquals(List.of("1:null", "2:1", "3:1"), rows("SELECT x.id, y.id FROM t x LEFT JOIN t y ON x.up = y.id AND y.a < x.a + 1 ORDER BY 1"));
        assertEquals(List.of("5", "7", "5"), rows("SELECT a FROM t x JOIN t y ON x.id = y.id ORDER BY y.id"));
    }

    @Test
    @DisplayName("하위 질의는 자기 테이블, 바깥 질의 순서로 이름을 찾는다")
    void correlatedSubquery() throws SQLException {
        assertEquals(List.of("1:2", "2:0", "3:0"), rows("SELECT id, (SELECT COUNT(*) FROM t y WHERE y.up = x.id) FROM t x ORDER BY id"));
        assertEquals(List.of("1", "3"), rows("SELECT id FROM t x WHERE EXISTS (SELECT 1 FROM t WHERE t.a = x.a AND t.id <> x.id) ORDER BY id"));
        // the subquery reads no row of e, and then a can only be the column of t
        assertEquals(List.of("5:0", "7:0", "5:0"), rows("SELECT (SELECT a + COUNT(*) FROM e), (SELECT COUNT(a) FROM e) FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("GROUP BY 와 ORDER BY 는 별칭, 번호, 식을 전과 같이 가린다")
    void groupAndOrder() throws SQLException {
        assertEquals(List.of("5:2", "7:1"), rows("SELECT a AS k, COUNT(*) FROM t GROUP BY k ORDER BY k"));
        assertEquals(List.of("10:2", "14:1"), rows("SELECT a * 2, COUNT(*) FROM t GROUP BY 1 HAVING MAX(a * 2) > '9' ORDER BY COUNT(*) DESC"));
        assertEquals(List.of("7", "5"), rows("SELECT a FROM t GROUP BY a ORDER BY MIN(1), a DESC"));
        // the label hides the column in ORDER BY but not in an expression
        assertEquals(List.of("-7", "-5", "-5"), rows("SELECT -a AS a FROM t ORDER BY a"));
        assertEquals(List.of("-5", "-5", "-7"), rows("SELECT -a AS a FROM t ORDER BY a + 0"));
        assertState("42000", "SELECT a FROM e ORDER BY 2");
    }

    @ParameterizedTest
    @DisplayName("없는 이름과 읽을 수 없는 상수는 행을 읽을 때만 오류다")
    @ValueSource(strings = {
            "SELECT id FROM # WHERE nope = 1", "SELECT id FROM # x WHERE #.id = 1", "SELECT id FROM # WHERE a = 'x'", "SELECT id FROM # WHERE a = 1 / 0",
            "SELECT nope + 1 AS n FROM #", "SELECT COUNT(*) FROM # GROUP BY nope", "SELECT CAST('x' AS INT) FROM #", "UPDATE # SET nope = 1", "UPDATE # SET a = nope", "DELETE FROM # WHERE nope = 1"
    })
    void badNamesFailWithTheFirstRow(String sql) throws SQLException {
        st.execute(sql.replace("#", "e"));

        String withRows = sql.replace("#", "t");
        String state = sql.contains("'x'") ? "22P02" : sql.contains("/ 0") ? "22012" : "42703";
        assertState(state, withRows);
    }

    @Test
    @DisplayName("오류가 날 조건이라도 앞 조건이 거른 행에서는 계산하지 않는다")
    void shortCircuit() throws SQLException {
        assertEquals(List.of(), rows("SELECT id FROM t WHERE a > 100 AND nope = 1"));
        assertEquals(List.of("1", "2", "3"), rows("SELECT id FROM t WHERE a > 0 OR a = 'x' ORDER BY id"));
        assertEquals(List.of(), rows("SELECT id FROM t WHERE at IS NULL AND at = '2024-13-01'"));
        try (ResultSet rs = st.executeQuery("SELECT 0 AND a = 5 FROM t WHERE id = 1")) {
            rs.next();
            assertEquals(false, rs.getObject(1));
        }
    }

    @Test
    @DisplayName("문자 상수는 숫자와 날짜 컬럼에 전과 같이 견준다")
    void textConstants() throws SQLException {
        assertEquals(List.of("1", "3"), rows("SELECT id FROM t WHERE a = ' 5.0 ' ORDER BY id"));
        assertEquals(List.of("2"), rows("SELECT id FROM t WHERE at > '2024-01-02'"));
        assertEquals(List.of("1"), rows("SELECT id FROM t WHERE at BETWEEN '2024-01-01' AND '2024-01-02'"));
        assertEquals(List.of("1"), rows("SELECT id FROM t WHERE at IN ('2024-01-01 10:00:00', '2024-01-02')"));
    }

    @Test
    @DisplayName("준비된 문장은 테이블 정의가 바뀐 뒤 새 번호로 읽는다")
    void preparedStatementAfterAlter() throws SQLException {
        try (PreparedStatement select = conn.prepareStatement("SELECT c, a FROM t WHERE a = ? AND c IS NOT NULL");
             PreparedStatement update = conn.prepareStatement("UPDATE t SET a = a + ? WHERE c = 'ab'")) {
            select.setInt(1, 5);
            update.setInt(1, 1);
            assertEquals(List.of("ab:5"), rows(select));
            assertEquals(1, update.executeUpdate());

            st.execute("ALTER TABLE t DROP COLUMN up");
            select.setInt(1, 6);
            assertEquals(List.of("ab:6"), rows(select));
            assertEquals(1, update.executeUpdate());

            st.execute("ALTER TABLE t DROP COLUMN a");
            assertEquals("42703", assertThrows(SQLException.class, () -> rows(select)).getSQLState());
            st.execute("ALTER TABLE t ADD COLUMN a INT DEFAULT 6");
            assertEquals(List.of("ab:6", "B:6"), rows(select));
        }
    }

    @Test
    @DisplayName("CHECK 는 별칭과 상관없이 테이블 이름으로 읽고 앞 제약부터 본다")
    void checks() throws SQLException {
        st.execute("CREATE TABLE ck (id INT PRIMARY KEY, a INT, b INT, CHECK (ck.a >= '0'), CHECK (a / b < 10))");

        assertEquals(2, st.executeUpdate("INSERT INTO ck VALUES (1, 5, 1), (2, NULL, 0)"));
        assertState("23514", "INSERT INTO ck VALUES (3, -1, 0)");
        assertState("22012", "INSERT INTO ck VALUES (3, 1, 0)");
        assertState("23514", "UPDATE ck x SET a = x.a * 2 WHERE x.id = 1");
        assertEquals(1, st.executeUpdate("UPDATE ck x SET b = a, a = b WHERE x.id = 1"));
        assertEquals(List.of("1:1:5", "2:null:0"), rows("SELECT * FROM ck ORDER BY id"));
    }

    @Test
    @DisplayName("LIKE 의 _ 는 두 자리로 저장되는 글자도 한 글자로 센다")
    void likeCountsCodePoints() throws SQLException {
        String face = Character.toString(0x1F600);
        st.execute("INSERT INTO e VALUES (1, 1, '" + face + "b" + face + "')");
        for (String pattern : List.of("_b_", "%_", "___%", face + "%", "%B" + face, "%b%_", "%")) {
            assertEquals(List.of("1"), rows("SELECT id FROM e WHERE c ILIKE '" + pattern + "'"), pattern);
        }
        for (String pattern : List.of("__", "____", "%b", "b%", "")) {
            assertEquals(List.of(), rows("SELECT id FROM e WHERE c LIKE '" + pattern + "'"), pattern);
        }
    }

    @Test
    @DisplayName("소수 자릿수만 다른 바깥 값은 하위 질의 결과를 나눠 쓰지 않는다")
    void outerValuesThatReadDifferently() throws SQLException {
        st.execute("CREATE TABLE f (id INT PRIMARY KEY, v DOUBLE)");
        st.execute("INSERT INTO f VALUES (1, 0.0), (2, -0.0), (3, 1.5)");

        assertEquals(rows("SELECT CAST(v AS VARCHAR(20)) FROM f ORDER BY id"),
                rows("SELECT (SELECT CAST(f.v AS VARCHAR(20)) FROM t WHERE t.id = 1) FROM f ORDER BY id"));
    }

    @Test
    @DisplayName("아주 긴 식도 행이 없으면 오류가 아니다")
    void longChainOnAnEmptyTable() throws SQLException {
        assertEquals(0, st.executeUpdate("UPDATE e SET a = a" + " + 0".repeat(100_000)));
    }

    private void assertState(String state, String sql) {
        assertEquals(state, assertThrows(SQLException.class, () -> st.execute(sql), sql).getSQLState(), sql);
    }

    private List<String> rows(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            return read(rs);
        }
    }

    private static List<String> rows(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            return read(rs);
        }
    }

    private static List<String> read(ResultSet rs) throws SQLException {
        List<String> rows = new ArrayList<>();
        while (rs.next()) {
            List<String> cells = new ArrayList<>();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                cells.add(rs.getString(i));
            }
            rows.add(String.join(":", cells));
        }
        return rows;
    }
}
