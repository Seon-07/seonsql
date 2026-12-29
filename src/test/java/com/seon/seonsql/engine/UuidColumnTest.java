package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A column declared as UUID, CHAR or CLOB is stored and read as VARCHAR, but DatabaseMetaData gives the declared name. */
class UuidColumnTest {
    @TempDir
    Path dir;
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.fileUrl(dir, "db");
        connect();
    }

    @AfterEach
    void close() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    private void connect() throws SQLException {
        conn = TestDb.connect(url);
        st = conn.createStatement();
    }

    /** @return name, type, size and digits of every column of t */
    private List<String> columns() throws SQLException {
        List<String> found = new ArrayList<>();
        try (ResultSet rs = conn.getMetaData().getColumns(null, null, "t", "%")) {
            while (rs.next()) {
                found.add(rs.getString("COLUMN_NAME") + " " + rs.getString("TYPE_NAME") + " " + rs.getInt("DATA_TYPE") + " "
                        + rs.getInt("COLUMN_SIZE") + " " + rs.getInt("DECIMAL_DIGITS"));
            }
        }
        return found;
    }

    @Test
    @DisplayName("The name survives ADD COLUMN, a rollback, reopening and the restore of a snapshot")
    void keepsName() throws SQLException {
        // given
        st.execute("CREATE TABLE t (id uuid PRIMARY KEY, a VARCHAR(36), b VARCHAR(10, 1), c TEXT, "
                + "e CHAR(3), f CHARACTER(1), g CLOB, h ENUM('x','y'))");
        List<String> created = List.of("id UUID 12 36 0", "a VARCHAR 12 36 0", "b VARCHAR 12 65535 0", "c VARCHAR 12 65535 0",
                "e CHAR 12 3 0", "f CHAR 12 1 0", "g CLOB 12 65535 0", "h VARCHAR 12 65535 0");
        assertEquals(created, columns());
        conn.unwrap(SeonConnection.class).getDatabase().createSnapshot("before");

        // when, then
        st.execute("ALTER TABLE t ADD COLUMN d UUID UNIQUE");
        List<String> added = new ArrayList<>(created);
        st.execute("ALTER TABLE t ADD COLUMN i CHAR(2)");
        st.execute("ALTER TABLE t ADD COLUMN j CLOB");
        st.execute("ALTER TABLE t ADD COLUMN k ENUM('x')");
        added.addAll(List.of("d UUID 12 36 0", "i CHAR 12 2 0", "j CLOB 12 65535 0", "k VARCHAR 12 65535 0"));
        assertEquals(added, columns());
        conn.setAutoCommit(false);
        st.execute("ALTER TABLE t ALTER COLUMN d SET DATA TYPE VARCHAR(36)");
        assertEquals("d VARCHAR 12 36 0", columns().get(created.size()));
        conn.rollback();
        close();
        connect();
        assertEquals(added, columns());
        conn.unwrap(SeonConnection.class).getDatabase().restoreSnapshot("before");
        assertEquals(created, columns());
        try (ResultSet rs = conn.getMetaData().getBestRowIdentifier(null, null, "t", DatabaseMetaData.bestRowSession, true)) {
            rs.next();
            assertEquals("UUID 12 36 0", rs.getString("TYPE_NAME") + " " + rs.getInt("DATA_TYPE") + " " + rs.getInt("COLUMN_SIZE") + " "
                    + rs.getInt("DECIMAL_DIGITS"));
        }
    }

    @Test
    @DisplayName("ALTER between UUID and VARCHAR changes the catalog and no page of rows, and the key goes on working")
    void alterWritesNoRow() throws Exception {
        // given
        st.execute("CREATE TABLE t (id VARCHAR(36) PRIMARY KEY, n INT)");
        for (int i = 0; i < 300; i++) {
            st.execute("INSERT INTO t VALUES ('" + new UUID(i, 7) + "', " + i + ")");
        }
        close();
        byte[] rows = Files.readAllBytes(dir.resolve("db.db"));
        long catalogSize = Files.size(dir.resolve("db.cat"));

        // when, then
        for (String type : List.of("UUID", "VARCHAR(36)")) {
            connect();
            st.execute("ALTER TABLE t ALTER COLUMN id SET DATA TYPE " + type);
            assertEquals("id " + type.replace("(36)", "") + " 12 36 0", columns().get(0));
            try (ResultSet rs = st.executeQuery("SELECT n FROM t WHERE id = '" + new UUID(200, 7) + "'")) {
                rs.next();
                assertEquals(200, rs.getInt(1));
            }
            close();
            assertArrayEquals(rows, Files.readAllBytes(dir.resolve("db.db")));
        }
        assertEquals(catalogSize, Files.size(dir.resolve("db.cat")));
    }

    @Test
    @DisplayName("ALTER from VARCHAR to CHAR or CLOB adds one byte per column to the catalog, to ENUM none, and changes no page of rows")
    void alterTextWritesNoRow() throws Exception {
        // given
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, a VARCHAR(3), b VARCHAR, c VARCHAR)");
        for (int i = 0; i < 300; i++) {
            st.execute("INSERT INTO t VALUES (" + i + ", 'a', '" + "b".repeat(i) + "', 'x')");
        }
        close();
        byte[] rows = Files.readAllBytes(dir.resolve("db.db"));
        long catalogSize = Files.size(dir.resolve("db.cat"));

        // when
        connect();
        st.execute("ALTER TABLE t ALTER COLUMN a SET DATA TYPE char(3)");
        st.execute("ALTER TABLE t ALTER COLUMN b SET DATA TYPE clob");
        st.execute("ALTER TABLE t ALTER COLUMN c SET DATA TYPE enum ('x','y')");
        SQLException tooLong = assertThrows(SQLException.class, () -> st.execute("ALTER TABLE t ALTER COLUMN b SET DATA TYPE char(9)"));
        close();

        // then
        assertEquals("22001", tooLong.getSQLState());
        assertArrayEquals(rows, Files.readAllBytes(dir.resolve("db.db")));
        assertEquals(catalogSize + 2, Files.size(dir.resolve("db.cat")));
        connect();
        assertEquals(List.of("a CHAR 12 3 0", "b CLOB 12 65535 0", "c VARCHAR 12 65535 0"), columns().subList(1, 4));
        try (ResultSet rs = st.executeQuery("SELECT COUNT(*), MAX(LENGTH(a)), MAX(LENGTH(b)) FROM t WHERE a = 'a' AND c = 'x'")) {
            rs.next();
            assertEquals("300 1 299", rs.getInt(1) + " " + rs.getInt(2) + " " + rs.getInt(3));
        }
    }

    @Test
    @DisplayName("A query still gives VARCHAR and String")
    void queryTypes() throws SQLException {
        UUID id = new UUID(1, 2);
        st.execute("CREATE TABLE t (id uuid, a CHAR(3), b CLOB, c ENUM('x','y'))");
        st.execute("INSERT INTO t VALUES ('" + id + "', 'a', 'b', 'x')");
        try (ResultSet rs = st.executeQuery("SELECT * FROM t")) {
            rs.next();
            List<String> values = List.of(id.toString(), "a", "b", "x");
            for (int i = 1; i <= values.size(); i++) {
                assertEquals("VARCHAR " + Types.VARCHAR + " java.lang.String", rs.getMetaData().getColumnTypeName(i) + " "
                        + rs.getMetaData().getColumnType(i) + " " + rs.getMetaData().getColumnClassName(i));
                assertEquals(values.get(i - 1), rs.getObject(i));
            }
            assertEquals(id, rs.getObject(1, UUID.class));
        }
    }
}
