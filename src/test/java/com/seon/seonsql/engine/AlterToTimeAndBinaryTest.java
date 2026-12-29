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
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ALTER COLUMN SET DATA TYPE to BINARY, as Hibernate update sends it for the byte[] columns of a 3.1.0 database, and of TIME. */
class AlterToTimeAndBinaryTest {
    private static final UUID ID = new UUID(1, 2);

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

    private static String state(Connection conn, String sql, Object... params) {
        return assertThrows(SQLException.class, () -> update(conn, sql, params), sql).getSQLState();
    }

    /** @return the type of the first column, then its values as the hex of getBytes */
    private static List<String> bytes(Connection conn, String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                List<String> values = new ArrayList<>(List.of(rs.getMetaData().getColumnTypeName(1)));
                while (rs.next()) {
                    values.add(rs.getBytes(1) == null ? null : HexFormat.of().formatHex(rs.getBytes(1)));
                }
                return values;
            }
        }
    }

    private static List<String> withType(String type, List<String> values) {
        List<String> all = new ArrayList<>(values);
        all.set(0, type);
        return all;
    }

    /** Text as 3.1.0 stored it for bytes: a UUID, Base64, and text that is neither. */
    private void fill() throws SQLException {
        update(conn, "CREATE TABLE t (id INT PRIMARY KEY, data VARCHAR, n INT DEFAULT 7)");
        update(conn, "INSERT INTO t (id, data) VALUES (1, '" + ID + "'), (2, 'AQL9'), (3, 'abc'), (4, NULL), (5, ''), (6, '"
                + "QUJD".repeat(5000) + "')");
    }

    @ParameterizedTest
    @ValueSource(strings = {"BLOB", "VARBINARY(20000)", "BYTEA"})
    @DisplayName("VARCHAR to BINARY keeps what getBytes gave, and the column then works as one made with bytes")
    void textToBytes(String type) throws SQLException {
        // given
        fill();
        List<String> before = bytes(conn, "SELECT data FROM t ORDER BY id");

        // when
        update(conn, "ALTER TABLE IF EXISTS t ALTER COLUMN data SET DATA TYPE " + type);
        update(conn, "ALTER TABLE IF EXISTS t ALTER COLUMN data SET DATA TYPE " + type);

        // then
        assertEquals(withType("VARBINARY", before), bytes(conn, "SELECT data FROM t ORDER BY id"));
        assertEquals(1, update(conn, "UPDATE t SET n = 8 WHERE data = ? AND n = 7", (Object) new byte[] {1, 2, -3}));
        update(conn, "INSERT INTO t (id, data) VALUES (7, ?)", (Object) new byte[] {5});
        assertEquals(List.of("VARBINARY", "05"), bytes(conn, "SELECT data FROM t WHERE id = 7"));
    }

    @Test
    @DisplayName("A DEFAULT that would give new rows other bytes than the old ones got is 0A000 with nothing changed, any other stays")
    void textDefault() throws SQLException {
        for (String text : List.of("AQID", "abcd")) {
            // given
            update(conn, "CREATE TABLE v (id INT PRIMARY KEY, d VARCHAR(40) DEFAULT '" + text + "')");
            update(conn, "INSERT INTO v (id) VALUES (1)");
            List<String> before = bytes(conn, "SELECT d FROM v");

            // when, then
            assertEquals("0A000", state(conn, "ALTER TABLE v ALTER COLUMN d SET DATA TYPE VARBINARY(40)"));
            update(conn, "INSERT INTO v (id) VALUES (2)");
            assertEquals(List.of("VARCHAR", before.get(1), before.get(1)), bytes(conn, "SELECT d FROM v"));
            update(conn, "DROP TABLE v");
        }
        for (String text : List.of("abc", ID.toString(), "")) {
            update(conn, "CREATE TABLE v (id INT PRIMARY KEY, d VARCHAR(40) DEFAULT '" + text + "')");
            update(conn, "INSERT INTO v (id) VALUES (1)");
            update(conn, "ALTER TABLE v ALTER COLUMN d SET DATA TYPE VARBINARY(40)");
            update(conn, "INSERT INTO v (id) VALUES (2)");
            List<String> after = bytes(conn, "SELECT d FROM v ORDER BY id");
            assertEquals(List.of("VARBINARY", after.get(1), after.get(1)), after, text);
            update(conn, "DROP TABLE v");
        }
    }

    @Test
    @DisplayName("A rolled back change leaves the text, an open snapshot reads its own version, and the key index follows")
    void rolledBack() throws SQLException {
        // given
        fill();
        update(conn, "CREATE INDEX t_data ON t (n, id)");
        List<String> before = bytes(conn, "SELECT data FROM t ORDER BY id");

        // when
        conn.setAutoCommit(false);
        update(conn, "UPDATE t SET data = 'AQID' WHERE id = 3");
        update(conn, "ALTER TABLE t ALTER COLUMN data SET DATA TYPE BLOB");
        assertEquals("010203", bytes(conn, "SELECT data FROM t WHERE id = 3").get(1));
        conn.rollback();
        conn.setAutoCommit(true);

        // then
        assertEquals(before, bytes(conn, "SELECT data FROM t ORDER BY id"));
        assertEquals(before.subList(0, 2), bytes(conn, "SELECT data FROM t WHERE data = '" + ID + "'"));
        update(conn, "ALTER TABLE t ALTER COLUMN data SET DATA TYPE BLOB");
        assertEquals(withType("VARBINARY", before), bytes(conn, "SELECT data FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("Keys and indexes on the column find the rows as before, and two texts for the same bytes are 23505 with nothing changed")
    void keys() throws SQLException {
        // given
        update(conn, "CREATE TABLE k (id VARCHAR(36) PRIMARY KEY, code VARCHAR(255) UNIQUE, n INT)");
        update(conn, "CREATE INDEX k_id_n ON k (n, id)");
        for (int i = 0; i < 300; i++) {
            update(conn, "INSERT INTO k VALUES (?, ?, ?)", new UUID(i, 7), "code " + i, i);
        }

        // when
        update(conn, "ALTER TABLE k ALTER COLUMN id SET DATA TYPE BINARY(16)");
        update(conn, "ALTER TABLE k ALTER COLUMN code SET DATA TYPE VARBINARY(255)");

        // then
        SeonDatabase db = conn.unwrap(SeonConnection.class).getDatabase();
        long hits = db.getIndexHitCount();
        String expected = "00000000000000c80000000000000007";
        assertEquals(List.of("VARBINARY", expected), bytes(conn, "SELECT id FROM k WHERE id = ?", new UUID(200, 7)));
        assertEquals(List.of("VARBINARY", expected), bytes(conn, "SELECT id FROM k WHERE code = ?", (Object) "code 200".getBytes()));
        assertEquals(List.of("VARBINARY", expected), bytes(conn, "SELECT id FROM k WHERE n = 200 AND id = ?", new UUID(200, 7)));
        assertTrue(db.getIndexHitCount() >= hits + 3);
        assertEquals("23505", state(conn, "INSERT INTO k VALUES (?, 'x', 0)", new UUID(200, 7)));
        assertEquals("23505", state(conn, "INSERT INTO k VALUES (?, 'code 200', 0)", new UUID(200, 8)));

        // given
        update(conn, "CREATE TABLE d (id VARCHAR(36) PRIMARY KEY)");
        update(conn, "INSERT INTO d VALUES ('" + new UUID(10, 11) + "'), ('" + new UUID(10, 11).toString().toUpperCase() + "')");

        // when, then
        assertEquals("23505", state(conn, "ALTER TABLE d ALTER COLUMN id SET DATA TYPE BINARY(16)"));
        assertEquals(List.of("VARCHAR", "000000000000000a000000000000000b"),
                bytes(conn, "SELECT id FROM d WHERE id = '" + new UUID(10, 11) + "'"));
        assertEquals(3, bytes(conn, "SELECT id FROM d").size());
        update(conn, "DELETE FROM d WHERE id <> '" + new UUID(10, 11) + "'");
        update(conn, "ALTER TABLE d ALTER COLUMN id SET DATA TYPE BINARY(16)");
    }

    @Test
    @DisplayName("Both sides of a foreign key change one after the other and hold between; text that is no bytes is 0A000")
    void foreignKeys() throws SQLException {
        // given
        update(conn, "CREATE TABLE p (id VARCHAR(255) PRIMARY KEY)");
        update(conn, "CREATE TABLE c (n INT PRIMARY KEY, pid VARCHAR(255), FOREIGN KEY (pid) REFERENCES p (id))");
        update(conn, "INSERT INTO p VALUES ('" + ID + "'), ('" + new UUID(3, 4) + "')");
        update(conn, "INSERT INTO c VALUES (1, '" + ID + "')");

        for (String table : List.of("p ALTER COLUMN id", "c ALTER COLUMN pid")) {
            // when
            update(conn, "ALTER TABLE " + table + " SET DATA TYPE BINARY(16)");

            // then
            assertEquals("23503", state(conn, "INSERT INTO c VALUES (2, ?)", new UUID(9, 9)));
            assertEquals("23503", state(conn, "DELETE FROM p WHERE id = ?", ID));
            assertEquals(2, bytes(conn, "SELECT c.pid FROM c JOIN p ON p.id = c.pid").size());
        }
        update(conn, "INSERT INTO c VALUES (2, ?)", new UUID(3, 4));

        update(conn, "CREATE TABLE q (id VARCHAR(255) PRIMARY KEY)");
        update(conn, "CREATE TABLE r (n INT PRIMARY KEY, qid VARCHAR(255), FOREIGN KEY (qid) REFERENCES q (id))");
        update(conn, "INSERT INTO q VALUES ('plain text')");
        assertEquals("0A000", state(conn, "ALTER TABLE q ALTER COLUMN id SET DATA TYPE VARBINARY(255)"));
        update(conn, "INSERT INTO r VALUES (1, 'plain text')");
        assertEquals("0A000", state(conn, "ALTER TABLE r ALTER COLUMN qid SET DATA TYPE VARBINARY(255)"));

        update(conn, "CREATE TABLE v (at TIME(3) PRIMARY KEY)");
        update(conn, "CREATE TABLE w (n INT PRIMARY KEY, at TIME(3) REFERENCES v)");
        update(conn, "INSERT INTO v VALUES ('09:30')");
        update(conn, "ALTER TABLE v ALTER COLUMN at SET DATA TYPE TIME(2)");
        update(conn, "INSERT INTO v VALUES ('09:30:15.25')");
        assertEquals("0A000", state(conn, "ALTER TABLE v ALTER COLUMN at SET DATA TYPE TIME"));
    }

    @Test
    @DisplayName("A length counts bytes, also for a shorter BINARY, and a refused change leaves the column")
    void lengths() throws SQLException {
        update(conn, "CREATE TABLE l (a VARCHAR(10), b VARBINARY(10))");
        update(conn, "INSERT INTO l VALUES ('\uD55C\uAE00', ?)", (Object) new byte[] {1, 2, 3, 4});

        assertEquals("22001", state(conn, "ALTER TABLE l ALTER COLUMN a SET DATA TYPE VARBINARY(5)"));
        assertEquals("22001", state(conn, "ALTER TABLE l ALTER COLUMN b SET DATA TYPE VARBINARY(3)"));
        assertEquals("VARCHAR", bytes(conn, "SELECT a FROM l").get(0));
        update(conn, "ALTER TABLE l ALTER COLUMN a SET DATA TYPE VARBINARY(6)");
        update(conn, "ALTER TABLE l ALTER COLUMN b SET DATA TYPE BINARY(4)");
        assertEquals("22001", state(conn, "UPDATE l SET b = ?", (Object) new byte[5]));
        assertEquals(List.of("VARBINARY", "01020304"), bytes(conn, "SELECT b FROM l"));
        assertEquals("0A000", state(conn, "ALTER TABLE l ALTER COLUMN b SET DATA TYPE VARCHAR(100)"));
        assertEquals("0A000", state(conn, "ALTER TABLE l ALTER COLUMN b SET DATA TYPE TIME"));
    }

    @Test
    @DisplayName("Fewer digits of a TIME round the stored values and their index, more digits keep them")
    void digits() throws SQLException {
        // given
        update(conn, "CREATE TABLE s (id INT PRIMARY KEY, at TIME(3))");
        update(conn, "CREATE INDEX s_at ON s (at)");
        update(conn, "INSERT INTO s VALUES (1, '09:30:15.5'), (2, '09:30:15.499'), (3, NULL), (4, '23:59:59.9')");

        // when
        update(conn, "ALTER TABLE s ALTER COLUMN at SET DATA TYPE TIME(6)");
        assertEquals(1, update(conn, "UPDATE s SET id = 1 WHERE at = '09:30:15.5'"));
        update(conn, "ALTER TABLE s ALTER COLUMN at SET DATA TYPE TIME");

        // then
        assertEquals(1, update(conn, "UPDATE s SET id = 1 WHERE at = '09:30:16'"));
        assertEquals(1, update(conn, "UPDATE s SET id = 2 WHERE at = '09:30:15'"));
        assertEquals(0, update(conn, "UPDATE s SET id = 9 WHERE at = '09:30:15.5'"));
        assertEquals(3, update(conn, "UPDATE s SET id = id WHERE EXTRACT(NANOSECOND FROM at) = 0 OR HOUR(at) = 23"));
    }

    @Test
    @DisplayName("The change survives a killed process, and opening the file again")
    void killed(@TempDir Path dir) throws Exception {
        // given
        try (ChildDatabase child = ChildDatabase.open(dir.resolve("db"),
                "CREATE TABLE t (id VARCHAR(36) PRIMARY KEY, data VARCHAR)",
                "INSERT INTO t VALUES ('" + ID + "', 'AQL9'), ('" + new UUID(3, 4) + "', '" + "QUJD".repeat(5000) + "')",
                "ALTER TABLE t ALTER COLUMN data SET DATA TYPE BLOB",
                "ALTER TABLE t ALTER COLUMN id SET DATA TYPE BINARY(16)",
                "INSERT INTO t VALUES ('" + new UUID(5, 6) + "', X'0A')")) {
            assertEquals("OPENED", child.outcome());

            // when
            child.kill();
        }

        // then
        String files = TestDb.fileUrl(dir, "db");
        for (int opening = 0; opening < 2; opening++) {
            try (Connection file = TestDb.connect(files)) {
                assertEquals(List.of("VARBINARY", "0102fd"), bytes(file, "SELECT data FROM t WHERE id = ?", ID));
                assertEquals(List.of("VARBINARY", "0102fd", "414243".repeat(5000), "0a"), bytes(file, "SELECT data FROM t ORDER BY id"));
            }
            TestDb.closeDatabase(files);
        }
    }
}
