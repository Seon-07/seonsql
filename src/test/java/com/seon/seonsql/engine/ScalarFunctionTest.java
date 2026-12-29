package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Functions, date literals and aggregates of H2Dialect; the expected values are the answers of H2 2.3.232. */
class ScalarFunctionTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("""
                CREATE TABLE t (id INT PRIMARY KEY, s VARCHAR(100), i INT, b BIGINT, d DOUBLE PRECISION, n DECIMAL(12,3),
                    f BOOLEAN, dt DATE, ts TIMESTAMP(6), k VARCHAR(20))""");
        st.executeUpdate("""
                INSERT INTO t VALUES
                    (1, 'kim', 10, 100, 1.5, 12.345, TRUE, '2024-02-29', '2024-02-29 13:14:15.123456', 'a'),
                    (2, '', -7, -100, -2.5, -12.345, FALSE, '2023-12-31', '2023-12-31 23:59:59', 'a'),
                    (3, '한글 이름', 0, 0, 0, 0, TRUE, '2021-01-01', '2021-01-01 00:00:00', 'b'),
                    (4, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, 'b'),
                    (5, '  pad  ', 3, 9000000000, 1234.5678, 99999.999, FALSE, '2026-03-31', '2026-03-31 08:05:09.5', 'b'),
                    (6, 'kim', 10, 7, 0.1, 2.500, NULL, '2020-12-28', '2020-12-28 01:02:03', 'c')""");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("TRIM removes the given characters from the given side, a space by default")
    void trim() throws SQLException {
        assertRows("SELECT trim(s), trim(LEADING FROM s), trim(TRAILING FROM s), trim(BOTH ' ' FROM s) FROM t WHERE id = 5",
                "pad|pad  |  pad|pad");
        assertRows("SELECT trim(LEADING 'k' FROM s), trim(TRAILING 'm' FROM s), trim('ki' FROM 'kimki') FROM t ORDER BY id",
                "im|ki|m", "||m", "한글 이름|한글 이름|m", "null|null|m", "  pad  |  pad  |m", "im|ki|m");
        assertRows("SELECT ltrim('xyxz', 'xy'), rtrim('zxyx', 'xy'), ltrim('a', ''), ltrim(s), rtrim(s) FROM t WHERE id = 5",
                "z|z|a|pad  |  pad");
    }

    @Test
    @DisplayName("LOCATE and POSITION count from 1, and a negative start searches backwards from the end")
    void locate() throws SQLException {
        assertRows("SELECT locate('i', s), position('m' IN s), locate('m', s, 2) FROM t ORDER BY id",
                "2|3|3", "0|0|0", "0|0|0", "null|null|null", "0|0|0", "2|3|3");
        assertRows("SELECT locate('a', 'banana', 3), locate('a', 'banana', -1), locate('a', 'banana', -3), locate('a', 'banana', 7)",
                "4|6|4|0");
    }

    @Test
    @DisplayName("LEFT, RIGHT, LPAD, RPAD, REPEAT and SPACE cut and fill")
    void cutAndFill() throws SQLException {
        assertRows("SELECT left(s, 2), right(s, 2), left(s, 0), left(s, -1), right(s, 99) FROM t WHERE id IN (1, 3) ORDER BY id",
                "ki|im|||kim", "한글|이름|||한글 이름");
        assertRows("SELECT lpad('kim', 6, 'ab'), rpad('한글', 3, '*'), lpad('kim', 5), rpad('kim', 2), lpad('kim', -1), lpad('a', 3, NULL)",
                "aaakim|한글*|  kim|ki||null");
        assertRows("SELECT repeat('ab', 3), repeat('ab', 0), repeat('ab', -1), space(2), repeat(NULL, 2)", "ababab|||  |null");
    }

    @Test
    @DisplayName("REPLACE and INSERT change text, and an INSERT outside of it changes nothing")
    void replaceAndInsert() throws SQLException {
        assertRows("SELECT replace(s, 'k', 'K'), replace(s, 'i') FROM t ORDER BY id",
                "Kim|km", "|", "한글 이름|한글 이름", "null|null", "  pad  |  pad  ", "Kim|km");
        assertRows("SELECT insert('abcdef', 2, 3, 'XY'), insert('abcdef', 7, 1, 'X'), insert('abcdef', 6, 9, 'X'), insert('abcdef', 0, 1, 'X')",
                "aXYef|abcdefX|abcdeX|abcdef");
        assertRows("SELECT insert(s, 1, 1, 'Y'), insert(s, NULL, 1, 'Y') FROM t WHERE id IN (1, 4) ORDER BY id", "Yim|kim", "Y|null");
    }

    @Test
    @DisplayName("OVERLAY, which H2 does not have, replaces as much as it puts in unless FOR says otherwise")
    void overlay() throws SQLException {
        assertEquals(List.of("aXYdef|aXYcdef|aXYbcdef"), rows("""
                SELECT overlay('abcdef' PLACING 'XY' FROM 2), overlay('abcdef' PLACING 'XY' FROM 2 FOR 1),
                    overlay('abcdef' PLACING 'XY' FROM 2 FOR 0)"""));
    }

    @Test
    @DisplayName("ASCII, CHAR, OCTET_LENGTH, BIT_LENGTH, CONCAT_WS and SUBSTRING FROM FOR")
    void otherTextFunctions() throws SQLException {
        assertRows("SELECT ascii('kim'), ascii('가'), ascii(''), char(65), chr(54620), octet_length('한글 이름'), bit_length('한글 이름')",
                "107|44032|null|A|한|13|104");
        assertRows("SELECT concat_ws(',', s, 'a', k) FROM t ORDER BY id",
                "kim,a,a", ",a,a", "한글 이름,a,b", "a,b", "  pad  ,a,b", "kim,a,c");
        assertRows("SELECT substring('hello' FROM 2 FOR 3), substring('hello' FROM 2), substring('hello', 2, 1)", "ell|ello|e");
    }

    @Test
    @DisplayName("Rounding keeps the type of its argument and rounds half away from zero")
    void rounding() throws SQLException {
        assertRows("SELECT round(i, -1), round(b), round(d), round(n), round(n, 1), round(n, -1) FROM t WHERE id IN (1, 2) ORDER BY id",
                "10|100|2.0|12|12.3|10", "-10|-100|-3.0|-12|-12.3|-10");
        assertRows("SELECT floor(d), ceiling(d), ceil(n), floor(n), trunc(d), truncate(n, 1), sign(d), sign(i) FROM t WHERE id IN (1, 2) ORDER BY id",
                "1.0|2.0|13|12|1.0|12.3|1|1", "-3.0|-2.0|-12|-13|-2.0|-12.3|-1|-1");
        assertRows("SELECT round(12.5), round(-2.5), round(55, -2), round(500.5, -4), trunc(-17, -1), trunc(ts) FROM t WHERE id = 1",
                "13|-3|100|0|-10|2024-02-29 00:00:00.0");
    }

    @Test
    @DisplayName("MOD has the sign of its first and the type of its second argument")
    void mod() throws SQLException {
        assertRows("SELECT mod(-7, 3), mod(7, -3), mod(7.5, 2), mod(5, 2.0), mod(NULL, 0), mod(i, b) FROM t WHERE id = 2", "-1|1|2|1.0|null|-7");
    }

    @Test
    @DisplayName("Logarithms, powers and angles are DOUBLE, and a root of a negative number is NaN as in H2")
    void mathFunctions() throws SQLException {
        assertRows("SELECT sqrt(16), exp(0), ln(1), log(2, 8), log(1000), log10(1000), power(2, 10), sqrt(-1), power(0, -1)",
                "4.0|1.0|0.0|3.0|6.907755278982137|3.0|1024.0|NaN|Infinity");
        assertRows("SELECT sin(0), cos(0), tan(0), asin(0), acos(1), atan(0), atan2(0, 1), sinh(0), cosh(0), tanh(0), degrees(pi()), radians(180)",
                "0.0|1.0|0.0|0.0|0.0|0.0|0.0|0.0|1.0|0.0|180.0|3.141592653589793");
        assertRows("SELECT bitand(i, 3), bitor(i, 3), bitxor(i, 3), bitand(-1, 9000000000) FROM t WHERE id = 1", "2|11|9|9000000000");
    }

    @Test
    @DisplayName("GREATEST and LEAST are NULL as soon as one argument is")
    void greatestAndLeast() throws SQLException {
        assertRows("SELECT greatest(i, 3), least(i, 3), greatest(i, b), greatest(s, k), least(dt, DATE '2024-01-01') FROM t ORDER BY id",
                "10|3|100|kim|2024-01-01", "3|-7|-7|a|2023-12-31", "3|0|0|한글 이름|2021-01-01",
                "null|null|null|null|null", "3|3|9000000000|b|2024-01-01", "10|3|10|kim|2020-12-28");
        assertRows("SELECT greatest(1, NULL, 3), least(NULL, 1), greatest(1, 2.5), least(1, 2.5), greatest('a', 'B')", "null|null|2.5|1|a");
    }

    @Test
    @DisplayName("EXTRACT reads every field, and SECOND leaves the fraction to NANOSECOND")
    void extract() throws SQLException {
        assertRows("""
                SELECT extract(YEAR FROM ts), extract(MONTH FROM ts), extract(DAY FROM ts), extract(HOUR FROM ts), extract(MINUTE FROM ts),
                    extract(SECOND FROM ts), extract(NANOSECOND FROM ts), extract(QUARTER FROM ts) FROM t WHERE id IN (1, 4, 5) ORDER BY id""",
                "2024|2|29|13|14|15|123456000|1", "null|null|null|null|null|null|null|null", "2026|3|31|8|5|9|500000000|1");
        assertRows("""
                SELECT extract(ISO_WEEK FROM dt), extract(ISO_DAY_OF_WEEK FROM dt), extract(DAY_OF_YEAR FROM dt), extract(EPOCH FROM ts)
                FROM t WHERE id IN (1, 2, 3, 6) ORDER BY id""",
                "9|4|60|1709212455.123456", "52|7|365|1704067199", "53|5|1|1609459200", "53|1|363|1609117323");
        assertRows("SELECT year(dt), month(dt), day(dt), hour(ts), minute(ts), second(ts), quarter(dt), iso_week(dt) FROM t WHERE id = 1",
                "2024|2|29|13|14|15|1|9");
        assertRows("SELECT id FROM t WHERE extract(second FROM ts) + extract(nanosecond FROM ts) / 1e9 = 9.5", "5");
    }

    @Test
    @DisplayName("DATEADD keeps a DATE for whole days, gives a TIMESTAMP for times and stops at the end of a month")
    void dateAdd() throws SQLException {
        assertRows("SELECT dateadd(day, 1, dt), dateadd(month, 1, dt), dateadd(year, 1, dt), dateadd(hour, 1, dt) FROM t WHERE id IN (1, 5) ORDER BY id",
                "2024-03-01|2024-03-29|2025-02-28|2024-02-29 01:00:00.0", "2026-04-01|2026-04-30|2027-03-31|2026-03-31 01:00:00.0");
        assertRows("SELECT dateadd(second, -10, ts), dateadd('week', 1, ts), timestampadd(day, 3, dt), dateadd(quarter, -1, dt) FROM t WHERE id = 5",
                "2026-03-31 08:04:59.5|2026-04-07 08:05:09.5|2026-04-03|2025-12-31");
        assertRows("SELECT dateadd(day, 1, dt), dateadd(day, NULL, ts) FROM t WHERE id = 4", "null|null");
    }

    @Test
    @DisplayName("DATEDIFF counts the boundaries that were crossed, not the units that have passed")
    void dateDiff() throws SQLException {
        assertRows("""
                SELECT datediff(month, DATE '2024-01-31', DATE '2024-02-01'), datediff(year, DATE '2023-12-31', DATE '2024-01-01'),
                    datediff(day, DATE '2024-03-01', DATE '2024-02-28'), datediff(iso_week, DATE '2024-12-29', DATE '2024-12-30'),
                    datediff(hour, TIMESTAMP '2024-01-01 00:59:59', TIMESTAMP '2024-01-01 01:00:00'),
                    timestampdiff(quarter, DATE '2024-03-31', DATE '2024-04-01')""", "1|1|-2|1|1|1");
        assertRows("SELECT datediff(day, dt, ts), datediff(nanosecond, dt, ts) FROM t WHERE id IN (1, 4) ORDER BY id", "0|47655123456000", "null|null");
    }

    @Test
    @DisplayName("FORMATDATETIME takes a Java pattern, also one that differs from row to row")
    void formatDateTime() throws SQLException {
        assertRows("SELECT formatdatetime(ts, 'yyyy-MM-dd HH:mm:ss.SSS'), formatdatetime(dt, 'dd/MM/yy') FROM t WHERE id IN (1, 4) ORDER BY id",
                "2024-02-29 13:14:15.123|29/02/24", "null|null");
        assertRows("SELECT formatdatetime(dt, CASE WHEN id = 1 THEN 'yyyy' ELSE 'MM' END) FROM t WHERE id < 4 ORDER BY id", "2024", "12", "01");
    }

    @Test
    @DisplayName("DATE and TIMESTAMP literals have their type and compare with columns")
    void dateLiterals() throws SQLException {
        assertRows("SELECT DATE '2026-03-01', TIMESTAMP '2026-03-03 00:00:00.000000000', TIMESTAMP '2026-03-03 01:02:03.5'",
                "2026-03-01|2026-03-03 00:00:00.0|2026-03-03 01:02:03.5");
        assertRows("SELECT id FROM t WHERE dt >= DATE '2024-01-01' AND ts < TIMESTAMP '2026-01-01 00:00:00' ORDER BY id", "1");
        assertTypes("SELECT DATE '2026-03-01', TIMESTAMP '2026-03-03 00:00:00' FROM t", "DATE", "TIMESTAMP");
    }

    @Test
    @DisplayName("LISTAGG skips NULL, keeps empty text and follows its own ORDER BY")
    void listagg() throws SQLException {
        assertRows("SELECT listagg(s, ',') WITHIN GROUP (ORDER BY k DESC, s) FROM t", "kim,  pad  ,한글 이름,,kim");
        assertRows("SELECT listagg(DISTINCT s, '|') WITHIN GROUP (ORDER BY s) FROM t", "|  pad  |kim|한글 이름");
        assertRows("SELECT listagg(coalesce(s, '-'), ',') WITHIN GROUP (ORDER BY id DESC NULLS LAST) FROM t", "kim,  pad  ,-,한글 이름,,kim");
        assertRows("SELECT k, listagg(i, '/') WITHIN GROUP (ORDER BY id), count(*) FROM t GROUP BY k ORDER BY k", "a|10/-7|2", "b|0/3|3", "c|10|1");
        assertRows("SELECT listagg(s, ',') WITHIN GROUP (ORDER BY id) FROM t WHERE id = 4", "null");
        assertRows("SELECT listagg(id, ',') WITHIN GROUP (ORDER BY i), listagg(id, ',') WITHIN GROUP (ORDER BY i DESC) FROM t WHERE k = 'b'", "4,3,5|5,3,4");
        assertRows("SELECT k FROM t GROUP BY k HAVING listagg(i) WITHIN GROUP (ORDER BY i) = '-7,10'", "a");
    }

    @Test
    @DisplayName("Deviations and variances, with NULL for a sample of one row")
    void variances() throws SQLException {
        assertRows("SELECT var_samp(i), var_pop(i), variance(i) FROM t WHERE k = 'a'", "144.5|72.25|144.5");
        assertRows("SELECT stddev_pop(i), stddev(i), stddev_samp(i), var_pop(i) FROM t WHERE k = 'c'", "0.0|null|null|0.0");
        assertRows("SELECT stddev_pop(i) FROM t WHERE k = 'a'", "8.5");
        assertRows("SELECT stddev(i), var_pop(i) FROM t WHERE id = 4", "null|null");
    }

    @Test
    @DisplayName("EVERY, ANY and SOME skip NULL")
    void truthAggregates() throws SQLException {
        assertRows("SELECT every(i > 0), any(i > 5), some(i > 100), bool_and(f), bool_or(f) FROM t", "false|true|false|false|true");
        assertRows("SELECT every(f), any(f) FROM t WHERE id = 4", "null|null");
        assertRows("SELECT k, every(i >= 0) FROM t GROUP BY k ORDER BY k", "a|false", "b|true", "c|true");
    }

    @Test
    @DisplayName("FILTER limits one aggregate and leaves the others alone")
    void filter() throws SQLException {
        assertRows("SELECT count(*), count(*) FILTER (WHERE i > 0), count(DISTINCT s) FILTER (WHERE i > 0), min(i) FILTER (WHERE i > 0) FROM t",
                "6|3|2|3");
        assertRows("SELECT k, count(*) FILTER (WHERE f), avg(i) FILTER (WHERE i > 100) FROM t GROUP BY k ORDER BY k", "a|1|null", "b|1|null", "c|0|null");
        assertRows("SELECT listagg(s, ',') WITHIN GROUP (ORDER BY id) FILTER (WHERE i > 0) FROM t", "kim,  pad  ,kim");
    }

    @Test
    @DisplayName("The reported column types match the values")
    void resultTypes() throws SQLException {
        assertTypes("SELECT trim(s), locate('a', s), octet_length(s), sqrt(i), round(i), round(d), greatest(i, b), power(i, 2) FROM t",
                "VARCHAR", "INTEGER", "BIGINT", "DOUBLE", "INTEGER", "DOUBLE", "BIGINT", "DOUBLE");
        assertTypes("SELECT extract(DAY FROM ts), dateadd(day, 1, dt), dateadd(hour, 1, dt), datediff(day, dt, ts), sign(d), i > 1 FROM t",
                "INTEGER", "DATE", "TIMESTAMP", "BIGINT", "INTEGER", "BOOLEAN");
        assertTypes("SELECT listagg(s), every(f), stddev(i), count(*) FILTER (WHERE f), max(dt) FILTER (WHERE f) FROM t",
                "VARCHAR", "BOOLEAN", "DOUBLE", "BIGINT", "DATE");
    }

    @Test
    @DisplayName("Parameters work as arguments, and a function can sit in WHERE, GROUP BY, ORDER BY and a subquery")
    void functionsInClauses() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM t WHERE left(s, ?) = ? AND year(dt) = ?")) {
            ps.setInt(1, 2);
            ps.setString(2, "ki");
            ps.setInt(3, 2020);
            try (ResultSet rs = ps.executeQuery()) {
                assertEquals(true, rs.next());
                assertEquals(6, rs.getInt(1));
            }
        }
        assertRows("SELECT year(dt), count(*) FROM t WHERE dt IS NOT NULL GROUP BY year(dt) ORDER BY year(dt) DESC",
                "2026|1", "2024|1", "2023|1", "2021|1", "2020|1");
        assertRows("SELECT a.id FROM t a WHERE EXISTS (SELECT 1 FROM t b WHERE b.id = mod(a.id, 3) + 1 AND left(b.s, 1) = 'k') ORDER BY a.id", "3", "6");
        assertRows("SELECT upper(left(s, 1)), sum(i) FROM t WHERE i > 0 GROUP BY s ORDER BY sum(i) DESC", "K|20", " |3");
    }

    @Test
    @DisplayName("Words that are functions or literals in front of a bracket or text stay usable as names")
    void wordsStayNames() throws SQLException {
        // given
        st.execute("CREATE TABLE w (date DATE, timestamp TIMESTAMP, position INT, filter INT, repeat INT, trim VARCHAR(5), within INT)");
        st.executeUpdate("INSERT INTO w (date, timestamp, position, filter, repeat, trim, within) "
                + "VALUES (DATE '2024-01-02', TIMESTAMP '2024-01-02 03:04:05', 1, 2, 3, ' x ', 4)");

        // when / then
        assertRows("SELECT date, timestamp, position, filter, repeat, trim(trim), within FROM w WHERE date = '2024-01-02' ORDER BY position",
                "2024-01-02|2024-01-02 03:04:05.0|1|2|3|x|4");
        assertRows("SELECT count(*) filter FROM w", "1");
        assertRows("SELECT a.id, b.id FROM t a LEFT JOIN t b ON left(b.s, 1) = right(a.k, 1) WHERE a.id = 1", "1|null");
    }

    @Test
    @DisplayName("A wrong number of arguments is a syntax error, also in functions that were there before")
    void argumentCounts() {
        for (String call : List.of("left('a')", "lpad('a')", "sqrt()", "mod(1)", "lower()", "upper('a', 'b')", "coalesce()", "nullif(1)",
                "substring('a')", "abs(1, 2)", "length()", "date_trunc('day')", "sum()", "sum(i, b)", "count(i, b)", "sum(*)", "lower(*)",
                "listagg(s, ',', 'x')", "year()", "current_date(1)")) {
            assertState("42000", "SELECT " + call + " FROM t");
        }
    }

    @Test
    @DisplayName("Values outside of what a function is defined for, and results that would be too long, are refused")
    void refusedArguments() {
        for (String call : List.of("ln(0)", "ln(-1)", "log10(0)", "log(1, 5)", "asin(2)", "acos(2)", "round(2147483647, -1)")) {
            assertState("22003", "SELECT " + call);
        }
        assertState("22012", "SELECT mod(1, 0)");
        for (String call : List.of("repeat('ab', 300000000)", "lpad('a', 500000000)", "rpad('a', 2147483647, 'b')", "space(500000000)")) {
            assertState("54000", "SELECT " + call);
        }
        assertState("22P02", "SELECT DATE '2026-02-30'");
        assertState("22P02", "SELECT TIMESTAMP '2026-02-28 25:00:00'");
        assertState("0A000", "SELECT extract(nope FROM ts) FROM t");
        assertState("0A000", "SELECT dateadd(nope, 1, ts) FROM t");
        assertState("0A000", "SELECT nope(1)");
    }

    @Test
    @DisplayName("REPLACE is refused before it makes a text that is too long, and not before")
    void longReplace() throws SQLException {
        assertState("54000", "SELECT replace(repeat('a', 16777216), 'a', repeat('b', 127))");
        assertState("54000", "SELECT replace(repeat('ab', 8388608), 'b', 'cc')");
        assertRows("SELECT length(replace(repeat('a', 8388608), 'a', 'bb')), length(replace(repeat('ab', 8388608), 'b', 'c')),"
                + " length(replace(repeat('ab', 8388608), 'b')), length(replace(repeat('ab', 8388608), 'x', 'yyy'))", "16777216|16777216|8388608|16777216");
        assertRows("SELECT replace('aaa', 'aa', 'xyz'), replace('kim', 'i', 'iii')", "xyza|kiiim");
    }

    @Test
    @DisplayName("More digits than a DECIMAL can have are refused before anything is computed with them")
    void tooManyDigits() throws SQLException {
        for (String call : List.of("round(1.5, -100000)", "round(1.5, 100000)", "round(15, -10000000)", "trunc(1.5, -500000000)", "round(sqrt(2), -100000)",
                "cast(1.5 AS DECIMAL(100005, 100000))", "cast(1.5 AS DECIMAL(500000005, 500000000))")) {
            assertState("22003", "SELECT " + call);
        }
        st.execute("CREATE TABLE wide (d DECIMAL(500000005, 500000000))");
        assertState("22003", "INSERT INTO wide VALUES (1.5)");
        assertRows("SELECT round(15, -1), round(1.25, 1), round(1.5, 1000), trunc(159.5, -2), round(7.5, -1000), round(1.5, -2000), round(NULL, -100000)",
                "20|1.3|1.5|100|0|0|null");
        assertRows("SELECT length(cast(1.5 AS DECIMAL(1005, 1000))), length(cast(1.5 AS DECIMAL(1505, 1500))), cast(1.25 AS DECIMAL(5, 1)),"
                + " cast(0 AS DECIMAL(100005, 100000))", "1002|1502|1.3|0");
    }

    @Test
    @DisplayName("An aggregate inside another one, or inside its ORDER BY or FILTER, is refused")
    void nestedAggregates() {
        assertState("42803", "SELECT sum(count(*)) FROM t");
        assertState("42803", "SELECT listagg(s, ',') WITHIN GROUP (ORDER BY sum(i)) FROM t");
        assertState("42803", "SELECT count(*) FILTER (WHERE sum(i) > 1) FROM t");
        assertState("42803", "SELECT id FROM t WHERE listagg(s, ',') WITHIN GROUP (ORDER BY id) = 'a'");
        assertState("42000", "SELECT sum(i) WITHIN GROUP (ORDER BY i) FROM t");
    }

    @Test
    @DisplayName("CHECK takes the new functions and refuses the same things as before")
    void checkConstraint() throws SQLException {
        // given
        st.execute("CREATE TABLE c (id INT, s VARCHAR(10), CHECK (left(s, 1) = 'k' AND mod(id, 2) = 0))");

        // when
        st.executeUpdate("INSERT INTO c VALUES (2, 'kim')");

        // then
        assertState("23514", "INSERT INTO c VALUES (3, 'kim')");
        assertState("23514", "INSERT INTO c VALUES (4, 'lee')");
        assertRows("SELECT id FROM c", "2");
    }

    private void assertRows(String sql, String... expected) throws SQLException {
        assertEquals(List.of(expected), rows(sql), sql);
    }

    private void assertTypes(String sql, String... expected) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData meta = rs.getMetaData();
            List<String> types = new ArrayList<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                types.add(meta.getColumnTypeName(i));
            }
            assertEquals(List.of(expected), types, sql);
        }
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.execute(sql), sql);
        assertEquals(expected, e.getSQLState(), sql + " -> " + e.getMessage());
    }

    private List<String> rows(String sql) throws SQLException {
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
        return out;
    }
}
