package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.support.ZestRevenueSql;
import com.seon.seonsql.support.ZestRevenueSql.Period;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

class PeriodQueryTest {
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

    /** Reads each row like zest does: the first column as text, every other one only when it is a Number. */
    private static List<String> series(ResultSet rs) throws SQLException {
        List<String> out = new ArrayList<>();
        int columns = rs.getMetaData().getColumnCount();
        for (int i = 2; i <= columns; i++) {
            assertEquals(i == columns ? Types.BIGINT : Types.DECIMAL, rs.getMetaData().getColumnType(i));
        }
        while (rs.next()) {
            StringBuilder row = new StringBuilder(rs.getString(1));
            for (int i = 2; i <= columns; i++) {
                row.append(':').append(assertInstanceOf(Number.class, rs.getObject(i)).longValue());
            }
            out.add(row.toString());
        }
        return out;
    }

    private String value(String expression) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT " + expression)) {
            rs.next();
            return rs.getString(1);
        }
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return out;
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.executeQuery(sql), sql);
        assertEquals(expected, e.getSQLState(), sql + " -> " + e.getMessage());
    }

    @Test
    @DisplayName("The zest earnings query runs unchanged for day, month, quarter and year")
    void zestEarnings() throws SQLException {
        // given
        st.execute("CREATE TABLE point_histories (user_id VARCHAR(36), type VARCHAR(40), amount BIGINT, created_at TIMESTAMP(6))");
        st.execute("""
                INSERT INTO point_histories VALUES
                ('u1', 'AUCTION_SETTLE', 1000, '2026-04-01 00:00:00'),
                ('u1', 'AUCTION_SETTLE', 100, '2025-12-31 23:59:59.999999'),
                ('u1', 'DEPOSIT_FORFEIT_SETTLE', 10, '2026-01-01 00:00:00'),
                ('u1', 'AUCTION_SETTLE', 1, '2026-02-03 00:00:00'),
                ('u1', 'AUCTION_SETTLE', 2, '2026-02-03 23:59:59'),
                ('u1', 'CHARGE', 5000, '2026-02-03 12:00:00'),
                ('u2', 'AUCTION_SETTLE', 5000, '2026-02-03 12:00:00'),
                ('u1', 'AUCTION_SETTLE', 5000, '2024-12-31 23:59:59'),
                ('u1', 'AUCTION_SETTLE', 5000, '2027-01-01 00:00:00')""");
        Map<String, List<String>> actual = new HashMap<>();

        // when
        for (Period period : ZestRevenueSql.PERIODS) {
            String sql = ZestRevenueSql.myEarnings(period).replaceAll(":[a-zA-Z]+", "?");
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, "u1");
                ps.setTimestamp(2, Timestamp.valueOf("2025-01-01 00:00:00"));
                ps.setTimestamp(3, Timestamp.valueOf("2027-01-01 00:00:00"));
                actual.put(period.unit(), series(ps.executeQuery()));
            }
        }

        // then
        assertEquals(Map.of(
                "day", List.of("2025-12-31:100:1", "2026-01-01:10:1", "2026-02-03:3:2", "2026-04-01:1000:1"),
                "month", List.of("2025-12:100:1", "2026-01:10:1", "2026-02:3:2", "2026-04:1000:1"),
                "quarter", List.of("2025-Q4:100:1", "2026-Q1:13:3", "2026-Q2:1000:1"),
                "year", List.of("2025:100:1", "2026:1013:4")), actual);
    }

    @Test
    @DisplayName("The zest admin revenue query runs unchanged for day, month, quarter and year")
    void zestAdminRevenue() throws SQLException {
        // given
        st.execute("CREATE TABLE platform_revenues (revenue_type VARCHAR(30), amount BIGINT, occurred_at TIMESTAMP(6))");
        st.execute("""
                INSERT INTO platform_revenues VALUES
                ('CANCEL_PENALTY', 7, '2026-09-30 23:59:59'),
                ('TRADE_COMMISSION', 100, '2026-10-01 00:00:00'),
                ('CANCEL_PENALTY', 20, '2026-10-01 09:00:00'),
                ('TRADE_COMMISSION', 300, '2025-03-15 12:00:00')""");
        Map<String, List<String>> actual = new HashMap<>();

        // when
        for (Period period : ZestRevenueSql.PERIODS) {
            String sql = ZestRevenueSql.adminRevenue(period).replaceAll(":[a-zA-Z]+", "?");
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, Timestamp.valueOf("2025-01-01 00:00:00"));
                ps.setTimestamp(2, Timestamp.valueOf("2027-01-01 00:00:00"));
                actual.put(period.unit(), series(ps.executeQuery()));
            }
        }

        // then
        assertEquals(Map.of(
                "day", List.of("2025-03-15:300:0:1", "2026-09-30:0:7:1", "2026-10-01:100:20:2"),
                "month", List.of("2025-03:300:0:1", "2026-09:0:7:1", "2026-10:100:20:2"),
                "quarter", List.of("2025-Q1:300:0:1", "2026-Q3:0:7:1", "2026-Q4:100:20:2"),
                "year", List.of("2025:300:0:1", "2026:100:27:3")), actual);
    }

    @Test
    @DisplayName("GROUP BY takes a column before a SELECT alias, ORDER BY takes the alias first")
    void aliasRules() throws SQLException {
        // given
        st.execute("CREATE TABLE t (a INT, b INT)");
        st.execute("INSERT INTO t VALUES (1, 10), (1, 20), (2, 30)");

        // when
        List<String> byColumn = rows("SELECT MIN(b) AS a, COUNT(*) FROM t GROUP BY a ORDER BY 2");
        List<String> byAlias = rows("SELECT b / 20 AS Half, COUNT(*) FROM t GROUP BY half ORDER BY HALF DESC");
        List<String> orderedByAlias = rows("SELECT 0 - b AS a, b FROM t ORDER BY a");

        // then
        assertEquals(List.of("30:1", "10:2"), byColumn);
        assertEquals(List.of("1:2", "0:1"), byAlias);
        assertEquals(List.of("-30:30", "-20:20", "-10:10"), orderedByAlias);
        assertState("42803", "SELECT COUNT(*) AS n FROM t GROUP BY n");
        assertState("42702", "SELECT a + 1 AS x, b + 1 AS x FROM t GROUP BY x");
        assertState("42703", "SELECT COUNT(*) AS n FROM t GROUP BY missing");
    }

    @Test
    @DisplayName("In a subquery a SELECT alias hides a column of the outer query in GROUP BY")
    void aliasInSubquery() throws SQLException {
        // given
        st.execute("CREATE TABLE o (x INT)");
        st.execute("CREATE TABLE i (y INT)");
        st.execute("INSERT INTO o VALUES (7)");
        st.execute("INSERT INTO i VALUES (1), (2)");

        // when
        List<String> groups = rows("SELECT x, (SELECT y AS x FROM i GROUP BY x ORDER BY x DESC LIMIT 1) FROM o");

        // then
        assertEquals(List.of("7:2"), groups);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "DATE_TRUNC('day', TIMESTAMP_VALUE)     | 2026-08-09 00:00:00.0",
            "DATE_TRUNC('MONTH', TIMESTAMP_VALUE)   | 2026-08-01 00:00:00.0",
            "DATE_TRUNC('Quarter', TIMESTAMP_VALUE) | 2026-07-01 00:00:00.0",
            "DATE_TRUNC('year', TIMESTAMP_VALUE)    | 2026-01-01 00:00:00.0",
            "DATE_TRUNC('month', CAST('2026-08-09' AS DATE)) | 2026-08-01 00:00:00.0",
            "DATE_TRUNC('day', CAST(NULL AS TIMESTAMP)) | ",
            "TO_CHAR(TIMESTAMP_VALUE, 'YYYY-MM-DD') | 2026-08-09",
            "TO_CHAR(TIMESTAMP_VALUE, 'yyyy/mm.dd') | 2026/08.09",
            "TO_CHAR(TIMESTAMP_VALUE, 'YYYY\"Year MM\" Q') | 2026Year MM 3",
            "TO_CHAR(CAST('0099-01-02' AS DATE), 'YYYYMMDD') | 00990102",
            "TO_CHAR(TIMESTAMP_VALUE, NULL) | ",
    })
    @DisplayName("DATE_TRUNC and TO_CHAR follow PostgreSQL for the supported units and patterns")
    void dateFunctions(String expression, String expected) throws SQLException {
        // when
        String actual = value(expression.replace("TIMESTAMP_VALUE", "CAST('2026-08-09 12:34:56.789' AS TIMESTAMP)"));

        // then
        assertEquals(expected, actual);
    }

    @ParameterizedTest
    @ValueSource(strings = {"HH24:MI", "YYYY-MON", "DDD", "YY", "FMMM", "YYYY \"open", "YYYY\\", "Day"})
    @DisplayName("A TO_CHAR pattern that is not supported is 0A000 instead of wrong text")
    void unsupportedFormat(String format) {
        // when, then
        assertState("0A000", "SELECT TO_CHAR(CURRENT_TIMESTAMP, '" + format + "')");
    }

    @Test
    @DisplayName("Unsupported units, argument counts and argument types are refused")
    void badArguments() {
        // when, then
        assertState("0A000", "SELECT DATE_TRUNC('week', CURRENT_TIMESTAMP)");
        assertState("0A000", "SELECT DATE_TRUNC('', CURRENT_TIMESTAMP)");
        assertState("42000", "SELECT DATE_TRUNC('day')");
        assertState("42000", "SELECT TO_CHAR(CURRENT_TIMESTAMP, 'YYYY', 'MM')");
        assertState("22P02", "SELECT TO_CHAR(5, 'YYYY')");
        assertState("22P02", "SELECT DATE_TRUNC('day', 'not a date')");
    }

    @Test
    @DisplayName("Computed columns report the type of their values, so tools and native queries get numbers and dates")
    void resultTypes() throws SQLException {
        // given
        st.execute("CREATE TABLE t (i INT, l BIGINT, d DOUBLE, s VARCHAR(5), at TIMESTAMP)");

        // when
        List<Integer> types = new ArrayList<>();
        try (ResultSet rs = st.executeQuery("""
                SELECT COALESCE(i, 0), COALESCE(SUM(l), 0), MAX(l), MIN(at), CASE WHEN i > 0 THEN i ELSE l END,
                CASE WHEN i > 0 THEN NULL ELSE d END, NULLIF(i, 0), COALESCE(i, s), COALESCE(s, 'x'),
                DATE_TRUNC('day', at), TO_CHAR(at, 'YYYY'), CASE WHEN i > 0 THEN i END FROM t GROUP BY i, l, d, s, at""")) {
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                types.add(rs.getMetaData().getColumnType(i));
            }
        }

        // then
        assertEquals(List.of(Types.INTEGER, Types.DECIMAL, Types.BIGINT, Types.TIMESTAMP, Types.BIGINT, Types.DOUBLE,
                Types.INTEGER, Types.VARCHAR, Types.VARCHAR, Types.TIMESTAMP, Types.VARCHAR, Types.INTEGER), types);
    }
}
