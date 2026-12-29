package com.seon.seonsql.jdbc;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.List;
import java.util.TimeZone;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TIME and BINARY through the JDBC setters, getters, literals, functions and metadata, as H2 2.3.232 does them. */
class TimeAndBinaryJdbcTest {
    private static final LocalTime AT = LocalTime.parse("09:30:15.567891");
    private static final UUID ID = UUID.fromString("00000001-2345-6789-ffff-fffffffffffb");
    private static final byte[] ID_BYTES = {0, 0, 0, 1, 0x23, 0x45, 0x67, (byte) 0x89, -1, -1, -1, -1, -1, -1, -1, -5};

    private String url;
    private Connection conn;

    @FunctionalInterface
    private interface Setter {
        void set(PreparedStatement ps) throws SQLException;
    }

    @FunctionalInterface
    private interface Getter {
        Object get(ResultSet rs) throws SQLException;
    }

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (at TIME(6), secs TIME, text VARCHAR, ts TIMESTAMP, data VARBINARY(100), id BINARY(16), big BLOB)");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    /** @return what the getter reads from a new row whose column got the parameter of the setter */
    private Object stored(String column, Setter setter, Getter getter) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("DELETE FROM t");
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (" + column + ") VALUES (?)")) {
            setter.set(ps);
            assertEquals(1, ps.executeUpdate());
        }
        return query("SELECT " + column + " FROM t", getter);
    }

    private Object query(String sql, Getter getter) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return getter.get(rs);
        }
    }

    private String state(String sql) {
        return assertThrows(SQLException.class, () -> query(sql, rs -> rs.getString(1)), sql).getSQLState();
    }

    private static Calendar calendar(String zone) {
        return Calendar.getInstance(TimeZone.getTimeZone(zone));
    }

    private static Time time(String text, int millis) {
        return new Time(Time.valueOf(text).getTime() + millis);
    }

    @Test
    @DisplayName("Every way to set a time keeps its milliseconds, LocalTime its microseconds")
    void setTimes() throws SQLException {
        Time millis = time("09:30:15", 567);
        for (Setter setter : List.<Setter>of(ps -> ps.setTime(1, millis), ps -> ps.setTime(1, millis, null),
                ps -> ps.setObject(1, millis), ps -> ps.setObject(1, millis, Types.TIME))) {
            assertEquals("09:30:15.567", stored("at", setter, rs -> rs.getString(1)));
            assertEquals("09:30:16", stored("secs", setter, rs -> rs.getString(1)));
        }
        LocalDateTime moment = LocalDate.of(2026, 3, 1).atTime(AT);
        for (Setter setter : List.<Setter>of(ps -> ps.setObject(1, AT), ps -> ps.setObject(1, AT, Types.TIME),
                ps -> ps.setObject(1, AT, Types.TIME, 6), ps -> ps.setString(1, AT.toString()),
                ps -> ps.setObject(1, moment, Types.TIME), ps -> ps.setObject(1, Timestamp.valueOf(moment), Types.TIME))) {
            assertEquals(AT, stored("at", setter, rs -> rs.getObject(1, LocalTime.class)));
        }
        assertEquals("09:30:00", stored("text", ps -> ps.setObject(1, "09:30", Types.TIME), rs -> rs.getString(1)));
        assertNull(stored("at", ps -> ps.setTime(1, null), rs -> rs.getTime(1)));
        assertNull(stored("at", ps -> ps.setObject(1, null, Types.TIME), rs -> rs.getObject(1, LocalTime.class)));
        assertEquals("22P02", assertThrows(SQLException.class,
                () -> stored("at", ps -> ps.setObject(1, "no time", Types.TIME), rs -> null)).getSQLState());
    }

    @Test
    @DisplayName("A calendar gives the wall clock of its zone, both ways and with milliseconds")
    void calendars() throws SQLException {
        // given
        Time millis = time("09:30:15", 567);
        Calendar zone = calendar("UTC");
        Calendar other = calendar("GMT+05:30");
        LocalTime inUtc = Instant.ofEpochMilli(millis.getTime()).atOffset(ZoneOffset.UTC).toLocalTime();

        // when, then
        assertEquals(inUtc, stored("at", ps -> ps.setTime(1, millis, zone), rs -> rs.getObject(1, LocalTime.class)));
        assertEquals(millis, stored("at", ps -> ps.setTime(1, millis, zone), rs -> rs.getTime(1, zone)));
        assertEquals(millis, stored("at", ps -> ps.setTime(1, millis, other), rs -> rs.getTime(1, other)));
        assertEquals(millis, stored("at", ps -> ps.setTime(1, millis), rs -> rs.getTime(1, null)));
    }

    @Test
    @DisplayName("Times are read as Time, LocalTime and OffsetTime from TIME, VARCHAR and TIMESTAMP")
    void getTimes() throws SQLException {
        for (String column : List.of("at", "text")) {
            Setter setter = ps -> ps.setObject(1, AT);
            assertEquals(time("09:30:15", 567), stored(column, setter, rs -> rs.getTime(1)));
            assertEquals(time("09:30:15", 567), stored(column, setter, rs -> rs.getObject(1, Time.class)));
            assertEquals(AT, stored(column, setter, rs -> rs.getObject(1, LocalTime.class)));
            assertEquals("09:30:15.567891", stored(column, setter, rs -> rs.getString(1)));
        }
        assertEquals(time("09:30:15", 567), stored("at", ps -> ps.setObject(1, AT), rs -> rs.getObject(1)));
        assertEquals("09:30:16", stored("secs", ps -> ps.setObject(1, AT), rs -> rs.getString(1)));
        Setter moment = ps -> ps.setString(1, "2026-03-01 09:30:15.567891");
        assertEquals(time("09:30:15", 567), stored("ts", moment, rs -> rs.getTime(1)));
        assertEquals(AT, stored("ts", moment, rs -> rs.getObject(1, LocalTime.class)));
        assertEquals("22P02", assertThrows(SQLException.class,
                () -> stored("data", ps -> ps.setBytes(1, ID_BYTES), rs -> rs.getTime(1))).getSQLState());
    }

    @Test
    @DisplayName("An OffsetTime becomes the local time of the JVM in a TIME and stays as it is in a VARCHAR")
    void offsetTimes() throws SQLException {
        // given
        OffsetTime away = AT.atOffset(ZoneOffset.ofHours(3));
        ZoneOffset here = OffsetTime.now().getOffset();
        LocalTime local = away.withOffsetSameInstant(here).toLocalTime();

        // when, then
        for (Setter setter : List.<Setter>of(ps -> ps.setObject(1, away), ps -> ps.setObject(1, away, Types.TIME))) {
            assertEquals(local, stored("at", setter, rs -> rs.getObject(1, LocalTime.class)));
            assertEquals(local.atOffset(here), stored("at", setter, rs -> rs.getObject(1, OffsetTime.class)));
        }
        assertEquals("09:30:15.567891+03:00", stored("text", ps -> ps.setObject(1, away), rs -> rs.getString(1)));
    }

    @Test
    @DisplayName("Every way to set bytes stores the same bytes, and every getter returns them")
    void bytes() throws SQLException {
        List<Setter> setters = new ArrayList<>(List.of(ps -> ps.setBytes(1, ID_BYTES), ps -> ps.setObject(1, ID_BYTES),
                ps -> ps.setObject(1, ID), ps -> ps.setBinaryStream(1, new ByteArrayInputStream(ID_BYTES)),
                ps -> ps.setBinaryStream(1, new ByteArrayInputStream(Arrays.copyOf(ID_BYTES, 40)), 16),
                ps -> ps.setBinaryStream(1, new ByteArrayInputStream(ID_BYTES), 999L),
                ps -> ps.setBlob(1, new ByteArrayInputStream(ID_BYTES)), ps -> ps.setBlob(1, blob(ID_BYTES))));
        for (int type : new int[] {Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB}) {
            setters.add(ps -> ps.setObject(1, ID_BYTES, type));
            setters.add(ps -> ps.setObject(1, ID, type));
            setters.add(ps -> ps.setObject(1, new ByteArrayInputStream(ID_BYTES), type));
            setters.add(ps -> ps.setObject(1, blob(ID_BYTES), type, 16));
        }
        List<Getter> getters = List.of(rs -> rs.getBytes(1), rs -> rs.getObject(1), rs -> rs.getObject(1, byte[].class),
                rs -> read(rs.getBinaryStream(1)), rs -> read(rs.getObject(1, InputStream.class)),
                rs -> rs.getBlob(1).getBytes(1, 99), rs -> rs.getObject(1, Blob.class).getBytes(1, 99));

        // when, then
        for (String column : List.of("data", "id", "big")) {
            for (Setter setter : setters) {
                assertArrayEquals(ID_BYTES, (byte[]) stored(column, setter, rs -> rs.getBytes(1)));
            }
            for (Getter getter : getters) {
                assertArrayEquals(ID_BYTES, (byte[]) stored(column, setters.get(0), getter));
            }
            assertEquals(ID, stored(column, setters.get(0), rs -> rs.getObject(1, UUID.class)));
            assertEquals(ID.toString(), stored(column, setters.get(0), rs -> rs.getString(1)));
            assertEquals("AQID", stored(column, ps -> ps.setBytes(1, new byte[] {1, 2, 3}), rs -> rs.getString(1)));
            assertNull(stored(column, ps -> ps.setBytes(1, null), rs -> rs.getBytes(1)));
            assertNull(stored(column, ps -> ps.setBinaryStream(1, null), rs -> rs.getBinaryStream(1)));
            assertNull(stored(column, ps -> ps.setBlob(1, (Blob) null), rs -> rs.getBlob(1)));
            assertNull(stored(column, ps -> ps.setObject(1, null, Types.BLOB), rs -> rs.getObject(1, byte[].class)));
        }
        assertEquals("22018", assertThrows(SQLException.class, () -> stored("data", ps -> ps.setBytes(1, new byte[3]),
                rs -> rs.getObject(1, UUID.class))).getSQLState());
    }

    @Test
    @DisplayName("Arrays given to setBytes and taken from getBytes belong to the caller; a stored row never changes")
    void ownArrays() throws SQLException {
        // given
        byte[] given = {1, 2, 3};
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t (data) VALUES (?)")) {
            ps.setBytes(1, given);
            given[0] = 9;
            ps.executeUpdate();
        }

        // when
        query("SELECT data FROM t", rs -> {
            rs.getBytes(1)[0] = 8;
            rs.getObject(1, byte[].class)[0] = 8;
            rs.getBlob(1).setBytes(1, new byte[] {8});
            rs.getBlob(1).truncate(1);
            assertArrayEquals(new byte[] {1, 2, 3}, rs.getBytes(1));
            return null;
        });

        // then
        assertArrayEquals(new byte[] {1, 2, 3}, (byte[]) query("SELECT data FROM t", rs -> rs.getBytes(1)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AQL9", "abc", "00000001-2345-6789-FFFF-fffffffffffb", "00000001-2345-6789-ffff-fffffffffffb", "", "AQL9=",
            "\uD55C\uAE00", "zzzzzzzz-2345-6789-ffff-fffffffffffb"})
    @DisplayName("getBytes of a VARCHAR column of 3.1.0 gives the bytes that 3.1.0 gave")
    void textForBytes(String text) throws SQLException {
        byte[] expected = switch (text) {
            case "AQL9" -> new byte[] {1, 2, -3};
            case "00000001-2345-6789-FFFF-fffffffffffb", "00000001-2345-6789-ffff-fffffffffffb" -> ID_BYTES;
            default -> text.getBytes(StandardCharsets.UTF_8);
        };
        Setter setter = ps -> ps.setString(1, text);
        assertArrayEquals(expected, (byte[]) stored("text", setter, rs -> rs.getBytes(1)));
        assertArrayEquals(expected, (byte[]) stored("text", setter, rs -> read(rs.getBinaryStream(1))));
        assertArrayEquals(expected, (byte[]) stored("text", setter, rs -> rs.getObject(1, byte[].class)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "TIME '9:5' | 09:05:00", "TIME '09:30:15.1234567' | 09:30:15.123457", "CAST('09:30:15.5' AS TIME) | 09:30:16",
            "CAST(TIMESTAMP '2026-03-01 09:30:15.25' AS TIME(1)) | 09:30:15.3", "CAST(TIME '09:30:15' AS VARCHAR) | 09:30:15",
            "EXTRACT(HOUR FROM TIME '09:30:15.25') | 9", "MINUTE(TIME '09:30:15') | 30", "SECOND(TIME '09:30:15') | 15",
            "EXTRACT(NANOSECOND FROM TIME '09:30:15.25') | 250000000", "EXTRACT(YEAR FROM TIME '09:30:15') | 1970",
            "DATEADD(HOUR, 1, TIME '09:30:15') | 10:30:15", "DATEADD(MINUTE, -31, TIME '00:30:00') | 23:59:00",
            "DATEADD(NANOSECOND, 5*1e9, TIME '23:59:58') | 00:00:03",
            "DATEDIFF(NANOSECOND, TIME '09:30:15', TIME '09:30:16.5') | 1500000000",
            "DATEDIFF(HOUR, TIME '09:59:00', TIME '08:00:00') | -1", "FORMATDATETIME(TIME '09:30:15', 'HH-mm') | 09-30",
            "TIME '09:30:15' = '09:30:15' | true", "TIME '09:30' BETWEEN TIME '09:00' AND TIME '10:00' | true",
            "HOUR(CURRENT_TIME) = HOUR(LOCALTIME()) OR HOUR(LOCALTIME(3)) >= 0 | true", "COALESCE(NULL, TIME '01:02:03') | 01:02:03",
            "X'0a0B0c' | CgsM", "LENGTH(X'0A0B0C') | 3", "CHAR_LENGTH(X'') | 0", "OCTET_LENGTH(X'0A0B0C') | 3", "BIT_LENGTH(X'0A0B0C') | 24",
            "X'0A' < X'0AFF' | true", "CAST(X'0A0B0C' AS BINARY(2)) | Cgs=", "X'0000000123456789fffffffffffffffb' | 00000001-2345-6789-ffff-fffffffffffb"})
    @DisplayName("Literals and functions of both types give the values of H2")
    void expressions(String sql, String expected) throws SQLException {
        assertEquals(expected, query("SELECT " + sql, rs -> rs.getString(1)));
    }

    @Test
    @DisplayName("Bad literals, and dates asked from a time, are refused")
    void refused() throws SQLException {
        assertEquals("22P02", state("SELECT TIME '25:00'"));
        assertEquals("22P02", state("SELECT X'0A0'"));
        assertEquals("22P02", state("SELECT X'0G'"));
        assertEquals("HY024", state("SELECT DATEADD(DAY, 1, TIME '09:30:15')"));
        assertEquals("HY024", state("SELECT FORMATDATETIME(TIME '09:30:15', 'yyyy')"));
        assertEquals("22P02", state("SELECT CAST(TIME '09:30:15' AS TIMESTAMP)"));
        try (Statement st = conn.createStatement()) {
            assertEquals("42000", assertThrows(SQLException.class, () -> st.execute("SELECT DATEADD(DAY, 1)")).getSQLState());
        }
    }

    @Test
    @DisplayName("Results of time and byte expressions have the types TIME and VARBINARY")
    void resultTypes() throws SQLException {
        query("SELECT LOCALTIME, DATEADD(HOUR, 1, TIME '09:30'), X'00', MAX(at), DATEADD(DAY, 1, DATE '2026-03-01'), "
                + "DATEADD(HOUR, 1, DATE '2026-03-01') FROM t", rs -> {
            int[] types = {Types.TIME, Types.TIME, Types.VARBINARY, Types.TIME, Types.DATE, Types.TIMESTAMP};
            for (int i = 0; i < types.length; i++) {
                assertEquals(types[i], rs.getMetaData().getColumnType(i + 1), "column " + (i + 1));
            }
            assertEquals("java.sql.Time", rs.getMetaData().getColumnClassName(1));
            return null;
        });
    }

    @Test
    @DisplayName("DEFAULT CURRENT_TIME and a time or byte text fill an omitted column")
    void defaults() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE d (id INT, a TIME DEFAULT CURRENT_TIME, b TIME(3) DEFAULT LOCALTIME(3), c TIME DEFAULT '09:30', "
                    + "d BINARY(16) DEFAULT '" + ID + "')");
            st.execute("INSERT INTO d (id) VALUES (1)");
        }
        assertEquals("09:30:00", query("SELECT c FROM d WHERE a IS NOT NULL AND b IS NOT NULL", rs -> rs.getString(1)));
        assertArrayEquals(ID_BYTES, (byte[]) query("SELECT d FROM d", rs -> rs.getBytes(1)));
    }

    @Test
    @DisplayName("getColumns tells BINARY, VARBINARY and BLOB apart as declared and gives the digits of a TIME, also from a file")
    void columns(@TempDir Path dir) throws SQLException {
        // given
        String files = TestDb.fileUrl(dir, "db");
        try (Connection file = TestDb.connect(files); Statement st = file.createStatement()) {
            st.execute("CREATE TABLE m (a TIME, b TIME(3), c TIME(6), d BINARY(16), e VARBINARY(255), f BLOB, g BINARY LARGE OBJECT, h BYTEA)");
        }
        TestDb.closeDatabase(files);

        // when
        List<String> found = new ArrayList<>();
        try (Connection file = TestDb.connect(files); ResultSet rs = file.getMetaData().getColumns(null, null, "m", null)) {
            while (rs.next()) {
                found.add(rs.getString("TYPE_NAME") + " " + rs.getInt("DATA_TYPE") + " " + rs.getInt("COLUMN_SIZE") + " "
                        + rs.getInt("DECIMAL_DIGITS"));
            }
        }
        TestDb.closeDatabase(files);

        // then
        assertEquals(List.of("TIME 92 8 0", "TIME 92 12 3", "TIME 92 15 6", "BINARY -2 16 0", "VARBINARY -3 255 0", "BLOB 2004 65535 0",
                "BLOB 2004 65535 0", "VARBINARY -3 65535 0"), found);
    }

    @Test
    @DisplayName("getTypeInfo gives the literals and the parameters of both types")
    void typeInfo() throws SQLException {
        List<String> found = new ArrayList<>();
        try (ResultSet rs = conn.getMetaData().getTypeInfo()) {
            while (rs.next()) {
                if (rs.getInt("DATA_TYPE") == Types.TIME || rs.getInt("DATA_TYPE") == Types.VARBINARY) {
                    found.add(rs.getString("TYPE_NAME") + " " + rs.getString("LITERAL_PREFIX") + rs.getString("LITERAL_SUFFIX") + " "
                            + rs.getString("CREATE_PARAMS") + " " + rs.getInt("MAXIMUM_SCALE"));
                }
            }
        }
        assertEquals(List.of("VARBINARY X'' length 0", "TIME '' scale 6"), found);
    }

    private static byte[] read(InputStream in) {
        try (in) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Blob blob(byte[] bytes) throws SQLException {
        Blob blob = conn.createBlob();
        blob.setBytes(1, bytes);
        return blob;
    }
}
