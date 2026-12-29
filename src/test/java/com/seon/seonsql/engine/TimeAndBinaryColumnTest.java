package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.ChildDatabase;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeAndBinaryColumnTest {
    private String url;
    private Connection conn;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    private static int update(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            return ps.executeUpdate();
        }
    }

    /** @return the first column of every row as text */
    private static List<String> column(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            List<String> values = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    values.add(rs.getString(1));
                }
            }
            return values;
        }
    }

    private void assertThroughIndex(List<String> expected, String sql, Object... params) throws SQLException {
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        long scans = db.getFullScanCount();
        long hits = db.getIndexHitCount();
        assertEquals(expected, column(conn, sql, params), sql);
        assertEquals(0, db.getFullScanCount() - scans, "full reads for " + sql);
        assertTrue(db.getIndexHitCount() > hits, sql);
    }

    private static String state(Connection conn, String sql, Object... params) {
        return assertThrows(SQLException.class, () -> update(conn, sql, params)).getSQLState();
    }

    private static byte[] bytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    @Test
    @DisplayName("A binary(16) primary key is found by bytes and by UUID, in ranges and in order, all through its index")
    void uuidKey() throws SQLException {
        // given
        update(conn, "CREATE TABLE t (id BINARY(16) PRIMARY KEY, n INT)");
        Random random = new Random(16);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            ids.add(new UUID(random.nextLong(), random.nextLong()));
            update(conn, "INSERT INTO t VALUES (?, ?)", i % 2 == 0 ? bytes(ids.get(i)) : ids.get(i), i);
        }
        List<UUID> sorted = new ArrayList<>(ids);
        sorted.sort((a, b) -> Arrays.compareUnsigned(bytes(a), bytes(b)));
        List<String> texts = sorted.stream().map(UUID::toString).toList();

        // when, then
        for (int i = 0; i < 3000; i += 97) {
            for (Object key : List.of(bytes(ids.get(i)), ids.get(i), ids.get(i).toString())) {
                assertThroughIndex(List.of(String.valueOf(i)), "SELECT n FROM t WHERE id = ?", key);
            }
        }
        assertThroughIndex(texts.subList(100, 121), "SELECT id FROM t WHERE id BETWEEN ? AND ? ORDER BY id", bytes(sorted.get(100)), bytes(sorted.get(120)));
        assertThroughIndex(texts.subList(2990, 3000), "SELECT id FROM t WHERE id >= ? ORDER BY id", bytes(sorted.get(2990)));
        assertThroughIndex(texts.subList(5, 7), "SELECT id FROM t WHERE id IN (?, ?) ORDER BY id", sorted.get(5), bytes(sorted.get(6)));
        assertEquals(texts, column(conn, "SELECT id FROM t ORDER BY id"));
        assertEquals(texts.subList(2990, 3000), column(conn, "SELECT id FROM t WHERE id >= ? ORDER BY id", sorted.get(2990)));
        assertEquals(List.of("2999"), column(conn, "SELECT COUNT(*) FROM t WHERE id <> ?", sorted.get(0)));
        assertEquals(List.of(), column(conn, "SELECT n FROM t WHERE id = ?", new UUID(1, 1)));
        assertEquals(List.of(), column(conn, "SELECT n FROM t WHERE id = 'no uuid'"));
        assertEquals("23505", state(conn, "INSERT INTO t VALUES (?, 1)", (Object) bytes(ids.get(7))));
        assertEquals("23505", state(conn, "INSERT INTO t VALUES (?, 1)", ids.get(7)));
        assertEquals(1, update(conn, "DELETE FROM t WHERE id = ?", (Object) bytes(ids.get(7))));
        assertEquals(1, update(conn, "INSERT INTO t VALUES (?, 1)", ids.get(7)));
    }

    @Test
    @DisplayName("Tables whose ids are 3.1.0 text and new bytes are joined through the index, in both directions")
    void joinOfTextAndBytes() throws SQLException {
        update(conn, "CREATE TABLE old (id VARCHAR(36) PRIMARY KEY, n INT)");
        update(conn, "CREATE TABLE new (id BINARY(16) PRIMARY KEY, n INT)");
        for (int i = 0; i < 50; i++) {
            update(conn, "INSERT INTO old VALUES (?, ?)", new UUID(i, 7), i);
            update(conn, "INSERT INTO new VALUES (?, ?)", bytes(new UUID(i * 2L, 7)), i * 2);
        }
        List<String> expected = List.of("0", "2", "4", "6", "8");
        assertEquals(expected, column(conn, "SELECT o.n FROM old o JOIN new w ON w.id = o.id WHERE o.n < 10 ORDER BY o.n"));
        assertEquals(expected, column(conn, "SELECT w.n FROM new w JOIN old o ON w.id = o.id WHERE w.n < 10 ORDER BY w.n"));
        assertEquals(expected, column(conn, "SELECT n FROM new WHERE n < 10 AND id IN (SELECT id FROM old) ORDER BY n"));
    }

    private static String mixedCase(UUID id) {
        return id.toString().substring(0, 20).toUpperCase() + id.toString().substring(20);
    }

    @ParameterizedTest
    @CsvSource({"BINARY(16),PRIMARY KEY", "BINARY(16),", "VARBINARY,", "BLOB,"})
    @DisplayName("A UUID text in upper or mixed case is stored as 16 bytes and equal to them in every condition")
    void uuidInAnyCase(String type, String key) throws SQLException {
        // given
        update(conn, "CREATE TABLE t (id " + type + (key == null ? "" : " " + key) + ", n INT)");
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            ids.add(new UUID(0xABCDEF0000000000L + i, 0xFEDCBA0000000000L + i));
            String text = ids.get(i).toString();
            update(conn, "INSERT INTO t VALUES (?, ?)", i % 3 == 0 ? text.toUpperCase() : i % 3 == 1 ? mixedCase(ids.get(i)) : text, i);
        }
        List<String> all = ids.stream().map(UUID::toString).toList();
        assertEquals(all, column(conn, "SELECT id FROM t ORDER BY n"));
        assertEquals(List.of("60"), column(conn, "SELECT COUNT(*) FROM t WHERE LENGTH(id) = 16"));

        for (int i = 0; i < 6; i++) {
            for (String text : List.of(all.get(i), all.get(i).toUpperCase(), mixedCase(ids.get(i)))) {
                // when, then
                List<String> one = List.of(String.valueOf(i));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id = ?", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id = '" + text + "'"));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id IN ('no uuid', ?)", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id IN (?" + ", 'no uuid'".repeat(20) + ")", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id = ? OR id = 'no uuid'", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE CASE WHEN id = ? THEN 1 ELSE 0 END = 1", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE CASE id WHEN ? THEN 1 ELSE 0 END = 1", text));
                assertEquals(one, column(conn, "SELECT n FROM t WHERE id IS NOT DISTINCT FROM ?", text));
                assertEquals(List.of("59"), column(conn, "SELECT COUNT(*) FROM t WHERE id <> ?", text));
                assertEquals(List.of("59"), column(conn, "SELECT COUNT(*) FROM t WHERE id NOT IN (?" + ", 'no uuid'".repeat(20) + ")", text));
            }
        }
        if (key != null) {
            assertThroughIndex(List.of("5"), "SELECT n FROM t WHERE id = ?", all.get(5).toUpperCase());
            assertEquals("23505", state(conn, "INSERT INTO t VALUES (?, 99)", all.get(5).toUpperCase()));
        }
    }

    @ParameterizedTest
    @CsvSource({"PRIMARY KEY,PRIMARY KEY", "PRIMARY KEY,", ",PRIMARY KEY", ","})
    @DisplayName("Columns of text and of bytes are equal for a UUID in any case, with an index at either side or none")
    void columnsOfTextInAnyCase(String textKey, String bytesKey) throws SQLException {
        // given
        update(conn, "CREATE TABLE v (id VARCHAR(36) " + (textKey == null ? "" : textKey) + ", n INT)");
        update(conn, "CREATE TABLE b (id BINARY(16) " + (bytesKey == null ? "" : bytesKey) + ", n INT)");
        List<UUID> ids = new ArrayList<>();
        Random random = new Random(19);
        for (int i = 0; i < 300; i++) {
            UUID id = new UUID(random.nextLong(), random.nextLong());
            ids.add(id);
            update(conn, "INSERT INTO b VALUES (?, ?)", bytes(id), i);
            if (i % 2 == 0) {
                update(conn, "INSERT INTO v VALUES (?, ?)", i % 3 == 0 ? id.toString().toUpperCase() : i % 3 == 1 ? mixedCase(id) : id.toString(), i);
            }
        }

        // when, then
        for (String from : List.of("v JOIN b ON v.id = b.id", "b JOIN v ON v.id = b.id", "b LEFT JOIN v ON v.id = b.id", "v RIGHT JOIN b ON v.id = b.id",
                "(SELECT id, n FROM b) b JOIN (SELECT id, n FROM v) v ON v.id = b.id", "v, b WHERE v.id = b.id AND v.n = b.n")) {
            assertEquals(List.of("150"), column(conn, "SELECT COUNT(v.n) FROM " + from), from);
        }
        assertEquals(List.of("150"), column(conn, "SELECT COUNT(*) FROM v WHERE id IN (SELECT id FROM b)"));
        assertEquals(List.of("150"), column(conn, "SELECT COUNT(*) FROM b WHERE id IN (SELECT id FROM v)"));
        assertEquals(List.of("0"), column(conn, "SELECT COUNT(*) FROM v WHERE id NOT IN (SELECT id FROM b)"));
        assertEquals(List.of("150"), column(conn, "SELECT COUNT(*) FROM b WHERE id NOT IN (SELECT id FROM v)"));
        assertEquals(List.of("150"), column(conn, "SELECT COUNT(*) FROM v WHERE (id, n) IN (SELECT id, n FROM b)"));
        assertEquals(List.of("150"), column(conn, "SELECT COUNT(*) FROM b WHERE EXISTS (SELECT 1 FROM v WHERE v.id = b.id)"));
        for (int i = 0; i < 12; i += 2) {
            List<String> one = List.of(String.valueOf(i));
            assertEquals(one, column(conn, "SELECT v.n FROM b JOIN v ON v.id = b.id WHERE b.n = ?", i));
            assertEquals(one, column(conn, "SELECT v.n FROM v JOIN b ON v.id = b.id WHERE b.id = ?", ids.get(i).toString()));
            assertEquals(one, column(conn, "SELECT n FROM v WHERE id = (SELECT id FROM b WHERE n = ?)", i));
            assertEquals(one, column(conn, "SELECT n FROM v WHERE id IN (SELECT id FROM b WHERE n = ?)", i));
            // two texts are still compared as they are
            assertEquals(i % 3 == 2 ? one : List.of(), column(conn, "SELECT n FROM v WHERE id = ?", ids.get(i).toString()));
        }
    }

    @Test
    @DisplayName("A VARCHAR column that 3.1.0 made for bytes stores and finds the same text as before")
    void textColumnForBytes() throws SQLException {
        // given
        byte[] small = {1, 2, -3};
        UUID id = new UUID(5, 6);
        update(conn, "CREATE TABLE f (id INT PRIMARY KEY, data VARCHAR)");
        update(conn, "CREATE INDEX f_data ON f (data)");
        update(conn, "INSERT INTO f VALUES (1, 'AQL9')");
        update(conn, "INSERT INTO f VALUES (2, ?)", (Object) small);
        update(conn, "INSERT INTO f VALUES (3, ?)", (Object) bytes(id));

        // when, then
        assertEquals(List.of("AQL9", "AQL9", id.toString()), column(conn, "SELECT data FROM f ORDER BY id"));
        assertThroughIndex(List.of("1", "2"), "SELECT id FROM f WHERE data = ? ORDER BY id", (Object) small);
        assertThroughIndex(List.of("3"), "SELECT id FROM f WHERE data IN (?)", (Object) bytes(id));
        assertEquals(List.of("3"), column(conn, "SELECT id FROM f WHERE data <> ?", (Object) small));
        assertEquals(List.of("1", "2"), column(conn, "SELECT id FROM f WHERE data >= ? ORDER BY id", (Object) small));
        try (PreparedStatement ps = conn.prepareStatement("SELECT data FROM f WHERE id = 2"); ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertArrayEquals(small, rs.getBytes(1));
        }
    }

    @Test
    @DisplayName("Every SQL name of the two types makes such a column, with its length or digits")
    void typeNames() throws SQLException {
        update(conn, "CREATE TABLE n (a BINARY(2), b VARBINARY(2), c BINARY VARYING(2), d BYTEA, e BLOB, f BINARY LARGE OBJECT, "
                + "g TIME, h TIME(3), i TIME(9) WITHOUT TIME ZONE, j TIME WITHOUT TIME ZONE)");
        byte[] three = {1, 2, 3};
        for (String name : List.of("a", "b", "c")) {
            assertEquals("22001", state(conn, "INSERT INTO n (" + name + ") VALUES (?)", (Object) three), name);
        }
        for (String name : List.of("d", "e", "f")) {
            update(conn, "INSERT INTO n (" + name + ") VALUES (?)", (Object) three);
            assertEquals(List.of("AQID"), column(conn, "SELECT " + name + " FROM n WHERE " + name + " = ?", (Object) three));
        }
        LocalTime time = LocalTime.parse("12:30:15.123456");
        update(conn, "INSERT INTO n (g, h, i, j) VALUES (?, ?, ?, ?)", time, time, time, time);
        assertEquals(List.of("12:30:15 12:30:15.123 12:30:15.123456 12:30:15"),
                column(conn, "SELECT g || ' ' || h || ' ' || i || ' ' || j FROM n WHERE g IS NOT NULL"));
        assertEquals("42000", state(conn, "CREATE TABLE z (t TIME WITH TIME ZONE)"));
        assertEquals(List.of("12:30:16"), column(conn, "SELECT CAST('12:30:15.5' AS TIME) FROM n WHERE g IS NOT NULL"));
        assertEquals(List.of("12:30:15.5"), column(conn, "SELECT CAST('12:30:15.5' AS TIME(1)) FROM n WHERE g IS NOT NULL"));
        assertEquals(List.of("AQI="), column(conn, "SELECT CAST(d AS BINARY(2)) FROM n WHERE d IS NOT NULL"));
    }

    @Test
    @DisplayName("TIME conditions with a LocalTime or a text find the same rows with an index and without")
    void timeConditions() throws SQLException {
        // given
        for (String table : List.of("plain", "indexed")) {
            update(conn, "CREATE TABLE " + table + " (id INT PRIMARY KEY, at TIME(6))");
            for (int i = 0; i < 400; i++) {
                update(conn, "INSERT INTO " + table + " VALUES (?, ?)", i, i % 50 == 0 ? null : LocalTime.of(0, 0).plusNanos(i * 200_000_001_000L));
            }
        }
        update(conn, "CREATE INDEX indexed_at ON indexed (at)");
        String[] texts = {"09:30", "00:03:20.000001", " 23:59:59.999999 ", "0:0"};

        for (String text : texts) {
            for (String op : List.of("=", "<", "<=", ">", ">=")) {
                for (Object value : List.of(text, LocalTime.parse(text.equals("0:0") ? "00:00" : text.trim()))) {
                    // when
                    List<String> expected = column(conn, "SELECT id FROM plain WHERE at " + op + " ? ORDER BY id", value);

                    // then
                    assertThroughIndex(expected, "SELECT id FROM indexed WHERE at " + op + " ? ORDER BY id", value);
                }
            }
        }
        assertEquals(List.of("170", "171", "172"), column(conn, "SELECT id FROM plain WHERE at >= '09:26:40' AND at < '09:36:40' ORDER BY at"));
        assertEquals(List.of("00:03:20.000001"), column(conn, "SELECT MIN(at) FROM plain"));
        assertEquals(List.of("22:10:00.000399"), column(conn, "SELECT MAX(at) FROM indexed"));
        for (String table : List.of("plain", "indexed")) {
            assertEquals("22P02", assertThrows(SQLException.class, () -> column(conn, "SELECT id FROM " + table + " WHERE at = 'noon'")).getSQLState());
        }
    }

    @Test
    @DisplayName("Many pages of random and of rising times are skipped only when no row of theirs matches, also after changes")
    void timeInManyPages() throws SQLException {
        // given
        Random random = new Random(24);
        update(conn, "CREATE TABLE t (id INT PRIMARY KEY, rising TIME(6), mixed TIME(6), pad VARCHAR)");
        conn.setAutoCommit(false);
        LocalTime[][] times = new LocalTime[4000][];
        long[] units = {60_000_000_000L, 1_000_000_000L, 1_000_000L, 1000L};
        for (int i = 0; i < times.length; i++) {
            long unit = units[random.nextInt(4)];
            times[i] = new LocalTime[] {LocalTime.ofNanoOfDay(i * 20_000_000_000L / unit * unit), LocalTime.ofNanoOfDay(random.nextLong(86_400_000_000_000L / unit) * unit)};
            update(conn, "INSERT INTO t VALUES (?, ?, ?, ?)", i, times[i][0], times[i][1], "x".repeat(random.nextInt(60)));
        }
        conn.commit();
        conn.setAutoCommit(true);

        for (int round = 0; round < 120; round++) {
            // when
            int c = round % 2;
            LocalTime from = times[random.nextInt(times.length)][c];
            LocalTime to = from.plusSeconds(random.nextInt(2000));
            String name = c == 0 ? "rising" : "mixed";
            long inRange = Arrays.stream(times).filter(t -> !t[c].isBefore(from) && t[c].isBefore(to)).count();
            long equal = Arrays.stream(times).filter(t -> t[c].equals(from)).count();

            // then
            assertEquals(List.of(String.valueOf(inRange)), column(conn, "SELECT COUNT(*) FROM t WHERE " + name + " >= ? AND " + name + " < ?", from, to));
            assertEquals(List.of(String.valueOf(equal)), column(conn, "SELECT COUNT(*) FROM t WHERE " + name + " = ?", from));
            assertEquals(List.of(String.valueOf(times.length - equal)), column(conn, "SELECT COUNT(*) FROM t WHERE " + name + " <> ?", from.toString()));
            int changed = random.nextInt(times.length);
            times[changed][c] = times[random.nextInt(times.length)][c];
            update(conn, "UPDATE t SET " + name + " = ? WHERE id = ?", times[changed][c], changed);
        }
        assertEquals(List.of(String.valueOf(Arrays.stream(times).map(t -> t[1]).distinct().count())), column(conn, "SELECT COUNT(DISTINCT mixed) FROM t"));
    }

    @Test
    @DisplayName("Equal BINARY values fall into one group")
    void groups() throws SQLException {
        update(conn, "CREATE TABLE t (id INT PRIMARY KEY, data VARBINARY(20))");
        for (int i = 0; i < 90; i++) {
            update(conn, "INSERT INTO t VALUES (?, ?)", i, i % 9 == 0 ? null : (Object) new byte[] {(byte) (i % 3 - 1), 5});
        }
        assertEquals(List.of("30", "30", "20", "10"), column(conn, "SELECT COUNT(*) FROM t GROUP BY data ORDER BY data NULLS LAST"));
        assertEquals(List.of("AAU=", "AQU=", "/wU="), column(conn, "SELECT DISTINCT data FROM t WHERE data IS NOT NULL ORDER BY data"));
        assertEquals(List.of("/wU="), column(conn, "SELECT MAX(data) FROM t"));
    }

    @ParameterizedTest
    @CsvSource({"BINARY(16),BINARY(16)", "VARCHAR(36),BINARY(16)", "BINARY(16),VARCHAR(36)"})
    @DisplayName("A foreign key holds between new BINARY ids and those that 3.1.0 stores as text")
    void foreignKeys(String parentType, String childType) throws SQLException {
        // given
        UUID first = new UUID(1, 1);
        UUID second = new UUID(2, 2);
        update(conn, "CREATE TABLE p (id " + parentType + " PRIMARY KEY)");
        update(conn, "CREATE TABLE c (id INT PRIMARY KEY, pid " + childType + ", FOREIGN KEY (pid) REFERENCES p (id) ON DELETE CASCADE)");
        update(conn, "CREATE TABLE r (id INT PRIMARY KEY, pid " + childType + ", FOREIGN KEY (pid) REFERENCES p (id))");
        update(conn, "INSERT INTO p VALUES (?), (?)", (Object) bytes(first), bytes(second));

        // when, then
        update(conn, "INSERT INTO c VALUES (1, ?), (2, ?), (3, ?)", bytes(first), bytes(second), bytes(first));
        update(conn, "INSERT INTO r VALUES (1, ?)", (Object) bytes(second));
        assertEquals("23503", state(conn, "INSERT INTO c VALUES (4, ?)", (Object) bytes(new UUID(3, 3))));
        assertEquals("23503", state(conn, "DELETE FROM p WHERE id = ?", (Object) bytes(second)));
        assertEquals(1, update(conn, "DELETE FROM p WHERE id = ?", (Object) bytes(first)));
        assertEquals(List.of("2"), column(conn, "SELECT id FROM c"));
    }

    @Test
    @DisplayName("A key of a text in mixed case and of bytes finds its parent behind one that differs in the case of the text only")
    void foreignKeyOfMixedCaseText() throws SQLException {
        UUID id = new UUID(0xABCDEF0000000001L, 0xFEDCBA0000000002L);
        String before = "aBCDEF01-0000-4000-8000-0000000000AB";
        String wanted = "aBCDEF01-0000-4000-8000-0000000000Ab";
        update(conn, "CREATE TABLE p (a VARCHAR(36), id VARCHAR(36), PRIMARY KEY (a, id))");
        update(conn, "CREATE TABLE c (n INT PRIMARY KEY, a VARCHAR(36), pid BINARY(16), FOREIGN KEY (a, pid) REFERENCES p (a, id))");
        update(conn, "INSERT INTO p VALUES (?, ?), (?, ?)", before, id.toString(), wanted, id.toString());
        assertEquals(1, update(conn, "INSERT INTO c VALUES (1, ?, ?)", wanted, bytes(id)));
        assertEquals("23503", state(conn, "INSERT INTO c VALUES (2, ?, ?)", wanted.toLowerCase(), bytes(id)));
    }

    @ParameterizedTest
    @CsvSource({"p ALTER COLUMN id,CASCADE", "p ALTER COLUMN id,SET NULL", "p ALTER COLUMN id,NO ACTION",
            "c ALTER COLUMN pid,CASCADE", "c ALTER COLUMN pid,SET NULL", "c ALTER COLUMN pid,NO ACTION"})
    @DisplayName("A foreign key with one side changed to BINARY holds for Base64 of any length and for a UUID in upper case")
    void foreignKeysOfTextAndBytes(String altered, String action) throws SQLException {
        for (boolean isPair : new boolean[] {false, true}) {
            // given
            byte[] base64 = "twenty bytes, no uid".getBytes();
            UUID upper = new UUID(0xABCDEF0000000001L, 0xFEDCBA0000000002L);
            byte[] free = "another key of a row".getBytes();
            update(conn, "CREATE TABLE p (n INT, g INT, id VARCHAR(255), PRIMARY KEY (" + (isPair ? "g, id" : "id") + "))");
            update(conn, "CREATE TABLE c (n INT PRIMARY KEY, g INT, pid VARCHAR(255), FOREIGN KEY (" + (isPair ? "pid, g) REFERENCES p (id, g)" : "pid) REFERENCES p (id)")
                    + " ON DELETE " + action + " ON UPDATE " + action + ")");
            update(conn, "INSERT INTO p VALUES (1, 7, ?), (2, 7, ?), (3, 7, ?)", base64, upper.toString().toUpperCase(), free);
            update(conn, "INSERT INTO c VALUES (1, 7, ?), (2, 7, ?)", base64, upper.toString().toUpperCase());

            // when
            update(conn, "ALTER TABLE " + altered + " SET DATA TYPE VARBINARY(255)");

            // then
            update(conn, "INSERT INTO c VALUES (3, 7, ?), (4, 7, ?), (5, 7, ?)", base64, bytes(upper), upper);
            assertEquals("23503", state(conn, "INSERT INTO c VALUES (6, 7, ?)", (Object) bytes(new UUID(1, 1))));
            assertEquals("23503", state(conn, "INSERT INTO c VALUES (6, 7, 'plain text')"));
            assertEquals("23503", state(conn, "UPDATE c SET pid = ? WHERE n = 1", (Object) new byte[] {1, 2, 3}));
            String children = "SELECT COALESCE(p.n, -1) FROM c LEFT JOIN p ON p.id = c.pid ORDER BY c.n";
            assertEquals(1, update(conn, "UPDATE p SET id = ? WHERE n = 2", upper.toString()));
            assertEquals(List.of("1", "2", "1", "2", "2"), column(conn, children));
            assertEquals(1, update(conn, "DELETE FROM p WHERE n = 3"));
            if (action.equals("NO ACTION")) {
                assertEquals("23503", state(conn, "DELETE FROM p WHERE n = 1"));
                assertEquals("23503", state(conn, "DELETE FROM p WHERE n = 2"));
                assertEquals("23503", state(conn, "UPDATE p SET id = ? WHERE n = 1", (Object) free));
            } else {
                assertEquals(1, update(conn, "UPDATE p SET id = ? WHERE n = 1", (Object) free));
                assertEquals(1, update(conn, "DELETE FROM p WHERE n = 2"));
                assertEquals(action.equals("CASCADE") ? List.of("1", "1") : List.of("-1", "-1", "-1", "-1", "-1"), column(conn, children));
            }
            update(conn, "DROP TABLE c");
            update(conn, "DROP TABLE p");
        }
    }

    @Test
    @DisplayName("Rows of both types survive a clean restart and a killed process, with their indexes")
    void reopened(@TempDir Path dir) throws Exception {
        // given
        String files = TestDb.fileUrl(dir, "db");
        UUID first = new UUID(-1, 1);
        UUID second = new UUID(2, 2);
        try (ChildDatabase child = ChildDatabase.open(dir.resolve("db"),
                "CREATE TABLE t (id BINARY(16) PRIMARY KEY, at TIME(6), data BLOB)",
                "CREATE INDEX t_at ON t (at)",
                "INSERT INTO t VALUES ('" + first + "', '09:30:15.123456', '" + "x".repeat(300) + "')",
                "INSERT INTO t VALUES ('" + second + "', '00:00', '')",
                "UPDATE t SET data = 'changed' WHERE id = '" + second + "'")) {
            assertEquals("OPENED", child.outcome());

            // when
            child.kill();
        }

        // then
        byte[] big = new byte[20_000];
        new Random(1).nextBytes(big);
        for (int opening = 0; opening < 3; opening++) {
            try (Connection file = TestDb.connect(files)) {
                assertEquals(List.of("09:30:15.123456"), column(file, "SELECT at FROM t WHERE id = ?", first));
                assertEquals(List.of(second.toString()), column(file, "SELECT id FROM t WHERE at = '00:00'"));
                assertEquals(List.of(second.toString(), first.toString()),
                        column(file, "SELECT id FROM t WHERE id IN (?, ?) ORDER BY id", first, second));
                assertEquals("23505", state(file, "INSERT INTO t (id) VALUES (?)", first));
                if (opening == 0) {
                    update(file, "INSERT INTO t VALUES (?, ?, ?)", bytes(new UUID(3, 3)), LocalTime.MAX, big);
                }
                try (PreparedStatement ps = file.prepareStatement("SELECT data FROM t ORDER BY at"); ResultSet rs = ps.executeQuery()) {
                    for (byte[] data : List.of("changed".getBytes(), "x".repeat(300).getBytes(), big)) {
                        assertTrue(rs.next());
                        assertArrayEquals(data, rs.getBytes(1));
                    }
                }
            }
            TestDb.closeDatabase(files);
        }
    }
}
