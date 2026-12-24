package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A TIMESTAMP is the date and time one sees, whatever the time zone of the JVM is. */
class WallClockTimestampTest {
    private static final List<String> TIMES = List.of(
            "2026-02-01 09:30:00.0", "2026-02-01 09:30:00.123456", "1969-12-31 23:59:59.999999", "1970-01-01 00:00:00.0",
            // skipped in New York in 2026, in Seoul in 1961; twice in New York on 2026-11-01
            "2026-03-08 02:30:00.0", "1961-08-10 00:10:00.0", "2026-11-01 01:30:00.0",
            "1582-10-04 12:00:00.0", "1582-10-10 12:00:00.0", "1582-10-15 00:00:00.0", "1500-03-01 00:00:00.0",
            "0001-01-01 00:00:00.0", "1900-01-01 00:00:00.1", "9999-12-31 23:59:59.999999");

    @TempDir
    private Path dir;
    private final TimeZone original = TimeZone.getDefault();
    private String url;

    @AfterEach
    void tearDown() throws SQLException {
        TimeZone.setDefault(original);
        if (url != null) {
            TestDb.closeDatabase(url);
        }
    }

    private static List<String> strings(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                st.setObject(i + 1, params[i]);
            }
            List<String> found = new ArrayList<>();
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    found.add(rs.getString(1));
                }
            }
            return found;
        }
    }

    private static void run(Connection conn, String... statements) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    private static LocalDateTime wallClock(String text) {
        return LocalDateTime.parse(text.replace(' ', 'T'));
    }

    private void createTimes(Connection conn) throws SQLException {
        run(conn, "CREATE TABLE z (id INT PRIMARY KEY, t TIMESTAMP, d DATE)", "CREATE INDEX z_t ON z (t)");
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO z VALUES (?, ?, ?)")) {
            for (int i = 0; i < TIMES.size(); i++) {
                // every second row is bound as an object, the others as text
                ps.setInt(1, i);
                ps.setObject(2, i % 2 == 0 ? TIMES.get(i) : wallClock(TIMES.get(i)));
                ps.setObject(3, i % 2 == 0 ? TIMES.get(i).substring(0, 10) : wallClock(TIMES.get(i)).toLocalDate());
                ps.addBatch();
            }
            ps.executeBatch();
        }
    }

    private static void assertTimes(Connection conn) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT t, d FROM z ORDER BY id")) {
            for (String time : TIMES) {
                assertTrue(rs.next());
                assertEquals(time, rs.getString(1));
                assertEquals(wallClock(time), rs.getObject(1, LocalDateTime.class));
                assertEquals(wallClock(time).toLocalDate(), rs.getObject(2, LocalDate.class));
                assertEquals(time.substring(0, 10), rs.getString(2));
            }
        }
        for (int i = 0; i < TIMES.size(); i++) {
            List<String> expected = List.of(String.valueOf(i));
            assertEquals(expected, strings(conn, "SELECT id FROM z WHERE t = '" + TIMES.get(i) + "'"), TIMES.get(i));
            assertEquals(expected, strings(conn, "SELECT id FROM z WHERE t = ?", wallClock(TIMES.get(i))), TIMES.get(i));
        }
        assertEquals(TIMES.stream().sorted().toList(), strings(conn, "SELECT t FROM z ORDER BY t"));
        assertEquals(TIMES.stream().sorted().toList(), strings(conn, "SELECT t FROM z GROUP BY t ORDER BY 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "America/New_York", "Asia/Seoul", "Pacific/Apia"})
    @DisplayName("times written in Seoul are the same, and found by the same text, in a JVM in another zone")
    void sameTimesAfterReopenInAnotherZone(String zone) throws SQLException {
        // given
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        url = TestDb.fileUrl(dir, "zones");
        try (Connection conn = TestDb.connect(url)) {
            createTimes(conn);
        }
        TestDb.closeDatabase(url);

        // when
        TimeZone.setDefault(TimeZone.getTimeZone(zone));

        // then
        try (Connection conn = TestDb.connect(url)) {
            assertTimes(conn);
        }
    }

    @Test
    @DisplayName("times are kept over a remote connection too")
    void sameTimesOverTheNetwork() throws SQLException {
        // given
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        url = TestDb.uniqueMemUrl();
        TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests").close();
        String remoteUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + url.substring(url.lastIndexOf(':') + 1);

        try (Connection remote = DriverManager.getConnection(remoteUrl, "anyone", "secret-for-tests")) {
            // when
            createTimes(remote);

            // then
            assertTimes(remote);
        }
    }

    @Test
    @DisplayName("java.sql.Timestamp and Calendar are converted with the zone only at the JDBC border")
    void legacyTypesUseTheZoneAtTheBorder() throws SQLException {
        // given
        TimeZone.setDefault(TimeZone.getTimeZone("America/New_York"));
        url = TestDb.uniqueMemUrl();
        ZoneId tokyo = ZoneId.of("Asia/Tokyo");
        Calendar tokyoCalendar = Calendar.getInstance(TimeZone.getTimeZone(tokyo));
        // 02:30 in Tokyo is a time that New York skips on that day
        LocalDateTime skippedHere = LocalDateTime.of(2026, 3, 8, 2, 30);
        try (Connection conn = TestDb.connect(url); PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
            run(conn, "CREATE TABLE t (id INT PRIMARY KEY, at TIMESTAMP)");
            ps.setInt(1, 1);
            ps.setTimestamp(2, Timestamp.from(skippedHere.atZone(tokyo).toInstant()), tokyoCalendar);
            ps.executeUpdate();
            ps.setInt(1, 2);
            ps.setTimestamp(2, Timestamp.valueOf("2026-07-01 12:00:00.5"));
            ps.executeUpdate();

            // when / then
            assertEquals(List.of("2026-03-08 02:30:00.0", "2026-07-01 12:00:00.5"), strings(conn, "SELECT at FROM t ORDER BY id"));
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT at FROM t ORDER BY id")) {
                rs.next();
                assertEquals(skippedHere.atZone(tokyo).toInstant(), rs.getTimestamp(1, tokyoCalendar).toInstant());
                assertEquals(Timestamp.valueOf(skippedHere), rs.getTimestamp(1));
                rs.next();
                assertEquals(Timestamp.valueOf("2026-07-01 12:00:00.5"), rs.getObject(1));
                assertEquals(Timestamp.class, rs.getObject(1).getClass());
            }
        }
    }

    @Test
    @DisplayName("stored and cast times are rounded to microseconds, like in H2")
    void roundsToMicroseconds() throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection conn = TestDb.connect(url)) {
            run(conn, "CREATE TABLE t (id INT PRIMARY KEY, at TIMESTAMP UNIQUE)",
                    "INSERT INTO t VALUES (1, '2026-02-01 09:30:00.123456789'), (2, '2026-02-01 23:59:59.9999995'), "
                            + "(3, '1969-12-31 23:59:59.9999994'), (4, '1960-01-01 00:00:00.0000005')");

            // when / then
            assertEquals(List.of("2026-02-01 09:30:00.123457", "2026-02-02 00:00:00.0", "1969-12-31 23:59:59.999999",
                    "1960-01-01 00:00:00.000001"), strings(conn, "SELECT at FROM t ORDER BY id"));
            assertEquals(List.of("1"), strings(conn, "SELECT id FROM t WHERE at = '2026-02-01 09:30:00.123457'"));
            assertEquals(List.of("1"), strings(conn, "SELECT id FROM t WHERE at = CAST('2026-02-01 09:30:00.123456789' AS TIMESTAMP)"));
            assertEquals("23505", assertThrows(SQLException.class,
                    () -> run(conn, "INSERT INTO t VALUES (5, '2026-02-01 09:30:00.1234571')")).getSQLState());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("the last nanosecond of a day as an upper bound does not reach into the next day")
    void endOfDayBoundIsNotRounded(boolean isRemote) throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests").close();
        String remoteUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + url.substring(url.lastIndexOf(':') + 1);
        try (Connection conn = isRemote ? DriverManager.getConnection(remoteUrl, "anyone", "secret-for-tests") : TestDb.connect(url)) {
            for (String table : List.of("plain", "indexed")) {
                run(conn, "CREATE TABLE " + table + " (id INT, at TIMESTAMP)", "INSERT INTO " + table
                        + " VALUES (1, '2026-02-01 00:00:00'), (2, '2026-02-01 23:59:59.999999'), (3, '2026-02-02 00:00:00')");
            }
            run(conn, "CREATE INDEX indexed_at ON indexed (at)");
            LocalDate day = LocalDate.of(2026, 2, 1);

            // when / then
            for (String table : List.of("plain", "indexed")) {
                assertEquals(List.of("1", "2"), strings(conn, "SELECT id FROM " + table + " WHERE at BETWEEN ? AND ? ORDER BY id",
                        day.atStartOfDay(), day.atTime(LocalTime.MAX)));
                assertEquals(List.of("1", "2"), strings(conn, "SELECT id FROM " + table
                        + " WHERE at BETWEEN '2026-02-01 00:00:00' AND '2026-02-01 23:59:59.999999999' ORDER BY id"));
            }
        }
    }

    @Test
    @DisplayName("a time outside the range of TIMESTAMP is 22003 instead of another time")
    void outOfRange() throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection conn = TestDb.connect(url); PreparedStatement ps = conn.prepareStatement("SELECT ?")) {
            // when / then
            for (Object value : List.of(LocalDateTime.MAX, LocalDateTime.MIN, LocalDate.MAX, LocalDate.MIN)) {
                assertEquals("22003", assertThrows(SQLException.class, () -> ps.setObject(1, value)).getSQLState());
            }
            assertEquals(List.of("200000-12-31 23:59:59.0"), strings(conn, "SELECT ?", LocalDateTime.of(200_000, 12, 31, 23, 59, 59)));
        }
    }

    @Test
    @DisplayName("boundary values of every type survive a reopen")
    void boundaryValuesOfEveryType() throws SQLException {
        // given
        url = TestDb.fileUrl(dir, "types");
        List<List<Object>> columns = List.of(
                List.of(0, -1, Integer.MIN_VALUE, Integer.MAX_VALUE),
                List.of(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE),
                List.of(-0.0, Double.MIN_VALUE, Double.NaN, Double.NEGATIVE_INFINITY),
                List.of(new BigDecimal("1.0"), new BigDecimal("1.00"), new BigDecimal(Long.MIN_VALUE).movePointLeft(3),
                        new BigDecimal("-92233720368547758.09123456789")),
                List.of(true, false, true, false),
                List.of("", "\ud55c\uae00 \ud83d\ude00", "00123", " x "),
                List.of(Timestamp.valueOf("1969-12-31 23:59:59.999999"), Timestamp.valueOf("9999-12-31 23:59:59.999999"),
                        Timestamp.valueOf("1970-01-01 00:00:00"), Timestamp.valueOf("0001-01-01 00:00:00")),
                List.of(java.sql.Date.valueOf("1969-12-31"), java.sql.Date.valueOf("9999-12-31"),
                        java.sql.Date.valueOf("1500-01-01"), java.sql.Date.valueOf("0001-01-01")));
        try (Connection conn = TestDb.connect(url)) {
            run(conn, "CREATE TABLE v (id INT PRIMARY KEY, a INT, b BIGINT, c DOUBLE, d DECIMAL, e BOOLEAN, f VARCHAR, g TIMESTAMP, h DATE)",
                    "INSERT INTO v (id) VALUES (4)");
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO v VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                for (int row = 0; row < 4; row++) {
                    ps.setInt(1, row);
                    for (int c = 0; c < columns.size(); c++) {
                        ps.setObject(c + 2, columns.get(c).get(row));
                    }
                    ps.executeUpdate();
                }
            }
        }

        // when
        TestDb.closeDatabase(url);

        // then
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT a, b, c, d, e, f, g, h FROM v ORDER BY id")) {
            for (int row = 0; row <= 4; row++) {
                assertTrue(rs.next());
                for (int c = 0; c < columns.size(); c++) {
                    assertEquals(row == 4 ? null : columns.get(c).get(row), rs.getObject(c + 1), "row " + row + " column " + c);
                }
            }
        }
    }

    @Test
    @DisplayName("a text time compared with an indexed TIMESTAMP reads the index")
    void textConditionReadsTheIndex() throws SQLException {
        // given
        url = TestDb.uniqueMemUrl();
        try (Connection conn = TestDb.connect(url)) {
            createTimes(conn);
            SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
            long hits = db.getIndexHitCount();
            long scans = db.getFullScanCount();

            // when
            List<String> found = strings(conn, "SELECT id FROM z WHERE t >= '2026-03-08' AND t < '2026-12-01 00:00:00' ORDER BY id");

            // then
            assertEquals(List.of("4", "6"), found);
            assertEquals(1, db.getIndexHitCount() - hits);
            assertEquals(0, db.getFullScanCount() - scans);
        }
    }
}
