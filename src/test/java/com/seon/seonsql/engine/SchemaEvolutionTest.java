package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SchemaEvolutionTest {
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

    @Test
    @DisplayName("table and column CHECK reject FALSE with 23514 and let NULL (UNKNOWN) through")
    void checkConstraints() throws SQLException {
        st.execute("""
                CREATE TABLE ck (
                    id INT PRIMARY KEY,
                    s VARCHAR(255) CHECK (s IN ('A', 'B')),
                    lo INT,
                    hi INT,
                    CONSTRAINT ck_range CHECK (lo <= hi)
                )""");
        st.executeUpdate("INSERT INTO ck (id, s, lo, hi) VALUES (1, 'A', 1, 2)");
        st.executeUpdate("INSERT INTO ck (id, s, lo, hi) VALUES (2, NULL, NULL, 5)");
        assertState("23514", "INSERT INTO ck (id, s) VALUES (3, 'C')");
        assertState("23514", "INSERT INTO ck (id, lo, hi) VALUES (3, 5, 1)");
        assertState("23514", "UPDATE ck SET hi = 0 WHERE id = 1");
        assertEquals(List.of("1:A:1:2", "2:null:null:5"), rows("SELECT id, s, lo, hi FROM ck ORDER BY id"));

        st.execute("ALTER TABLE ck DROP CONSTRAINT ck_range");
        st.executeUpdate("INSERT INTO ck (id, lo, hi) VALUES (3, 5, 1)");
        assertState("23514", "INSERT INTO ck (id, s) VALUES (4, 'C')");
        st.execute("ALTER TABLE ck DROP CONSTRAINT __ck_1");
        st.executeUpdate("INSERT INTO ck (id, s) VALUES (4, 'C')");
    }

    @Test
    @DisplayName("ADD CHECK validates existing rows (23514), rejects duplicate names (42710) and forbidden forms (0A000)")
    void addCheck() throws SQLException {
        st.execute("CREATE TABLE ac (id INT PRIMARY KEY, v INT)");
        st.executeUpdate("INSERT INTO ac (id, v) VALUES (1, 5), (2, -1), (3, NULL)");
        assertState("23514", "ALTER TABLE ac ADD CONSTRAINT ck_pos CHECK (v >= 0)");
        st.executeUpdate("DELETE FROM ac WHERE id = 2");
        st.execute("ALTER TABLE ac ADD CONSTRAINT ck_pos CHECK (v >= 0)");
        assertState("42710", "ALTER TABLE ac ADD CONSTRAINT ck_pos CHECK (v < 100)");
        assertState("23514", "INSERT INTO ac (id, v) VALUES (4, -3)");
        assertState("0A000", "ALTER TABLE ac ADD CHECK (v < (SELECT MAX(v) FROM ac))");
        assertState("0A000", "ALTER TABLE ac ADD CHECK (COUNT(v) > 0)");
        assertState("42703", "ALTER TABLE ac ADD CHECK (nope > 0)");
    }

    @Test
    @DisplayName("CHECK survives closing and reopening a file database")
    void checkPersists(@TempDir Path dir) throws SQLException {
        String fileUrl = TestDb.fileUrl(dir, "ckdb");
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE p (id INT PRIMARY KEY, qty INT CONSTRAINT ck_qty CHECK (qty > 0))");
            s.executeUpdate("INSERT INTO p (id, qty) VALUES (1, 3)");
        }
        TestDb.closeDatabase(fileUrl);
        try (Connection c = TestDb.connect(fileUrl); Statement s = c.createStatement()) {
            SQLException e = assertThrows(SQLException.class, () -> s.executeUpdate("INSERT INTO p (id, qty) VALUES (2, 0)"));
            assertEquals("23514", e.getSQLState());
            s.executeUpdate("INSERT INTO p (id, qty) VALUES (2, 4)");
        } finally {
            TestDb.closeDatabase(fileUrl);
        }
    }

    @Test
    @DisplayName("guard: a failed CREATE UNIQUE INDEX over duplicates leaves no index behind")
    void failedUniqueIndexLeavesNothing() throws SQLException {
        st.execute("CREATE TABLE dup (id INT PRIMARY KEY, e VARCHAR(20))");
        st.executeUpdate("INSERT INTO dup (id, e) VALUES (1, 'x'), (2, 'x')");
        assertState("23505", "CREATE UNIQUE INDEX uq_e ON dup (e)");
        st.executeUpdate("INSERT INTO dup (id, e) VALUES (3, 'x')");
        st.executeUpdate("DELETE FROM dup WHERE id > 1");
        st.execute("CREATE UNIQUE INDEX uq_e ON dup (e)");
        assertState("23505", "INSERT INTO dup (id, e) VALUES (4, 'x')");
    }

    @Test
    @DisplayName("DROP COLUMN rewrites rows, keeps other indexes usable and refuses dependent or last columns")
    void dropColumn() throws SQLException {
        st.execute("CREATE TABLE dc (id INT PRIMARY KEY, a VARCHAR(10), b INT, c INT, CHECK (c > 0))");
        st.execute("CREATE INDEX idx_b ON dc (b)");
        st.executeUpdate("INSERT INTO dc (id, a, b, c) VALUES (1, 'x', 10, 1), (2, 'y', 20, 2)");
        assertState("2BP01", "ALTER TABLE dc DROP COLUMN id");
        assertState("2BP01", "ALTER TABLE dc DROP COLUMN b");
        assertState("2BP01", "ALTER TABLE dc DROP COLUMN c");
        assertState("42703", "ALTER TABLE dc DROP COLUMN nope");
        st.execute("ALTER TABLE dc DROP COLUMN IF EXISTS nope");
        st.execute("ALTER TABLE dc DROP COLUMN a");
        assertEquals(List.of("1:10:1", "2:20:2"), rows("SELECT * FROM dc ORDER BY id"));
        assertEquals(List.of("2:20:2"), rows("SELECT * FROM dc WHERE b = 20"));
        st.executeUpdate("INSERT INTO dc (id, b, c) VALUES (3, 30, 3)");
        assertState("23505", "INSERT INTO dc (id, b, c) VALUES (3, 31, 3)");

        st.execute("CREATE TABLE one (only_col INT)");
        assertState("42P16", "ALTER TABLE one DROP COLUMN only_col");
    }

    @Test
    @DisplayName("ADD COLUMN fills existing rows with the DEFAULT, rejects NOT NULL without one and validates inline CHECK/UNIQUE")
    void addColumn() throws SQLException {
        st.execute("CREATE TABLE ad (id INT PRIMARY KEY)");
        st.executeUpdate("INSERT INTO ad (id) VALUES (1), (2)");
        assertState("23502", "ALTER TABLE ad ADD COLUMN n INT NOT NULL");
        st.execute("ALTER TABLE ad ADD COLUMN n INT NOT NULL DEFAULT 5");
        assertEquals(List.of("1:5", "2:5"), rows("SELECT id, n FROM ad ORDER BY id"));
        assertEquals(List.of("1", "2"), rows("SELECT id FROM ad WHERE n = 5 ORDER BY id"));
        assertState("42701", "ALTER TABLE ad ADD COLUMN n INT");
        st.execute("ALTER TABLE ad ADD COLUMN IF NOT EXISTS n INT");
        assertState("23514", "ALTER TABLE ad ADD COLUMN m INT DEFAULT -1 CHECK (m >= 0)");
        assertState("23505", "ALTER TABLE ad ADD COLUMN u INT UNIQUE DEFAULT 9");
        assertState("0A000", "ALTER TABLE ad ADD COLUMN p INT PRIMARY KEY");
        st.execute("ALTER TABLE ad ADD COLUMN u INT UNIQUE");
        st.executeUpdate("UPDATE ad SET u = id");
        assertState("23505", "UPDATE ad SET u = 1 WHERE id = 2");
    }

    @Test
    @DisplayName("ADD PRIMARY KEY checks NULL (23502), duplicates (23505) and an existing key (42P16)")
    void addPrimaryKey() throws SQLException {
        st.execute("CREATE TABLE pk (k INT, v VARCHAR(5))");
        st.executeUpdate("INSERT INTO pk (k, v) VALUES (1, 'a'), (NULL, 'b')");
        assertState("23502", "ALTER TABLE pk ADD PRIMARY KEY (k)");
        st.executeUpdate("UPDATE pk SET k = 1 WHERE v = 'b'");
        assertState("23505", "ALTER TABLE pk ADD PRIMARY KEY (k)");
        st.executeUpdate("UPDATE pk SET k = 2 WHERE v = 'b'");
        st.execute("ALTER TABLE pk ADD CONSTRAINT pk_k PRIMARY KEY (k)");
        assertState("23505", "INSERT INTO pk (k, v) VALUES (2, 'c')");
        assertState("42P16", "ALTER TABLE pk ADD PRIMARY KEY (v)");
    }

    @Test
    @DisplayName("a rolled-back DROP COLUMN restores the column, the rows and the index")
    void dropColumnRollback() throws SQLException {
        st.execute("CREATE TABLE rb (id INT PRIMARY KEY, a VARCHAR(5), b INT)");
        st.executeUpdate("INSERT INTO rb (id, a, b) VALUES (1, 'x', 7)");
        conn.setAutoCommit(false);
        st.execute("ALTER TABLE rb DROP COLUMN a");
        assertEquals(List.of("1:7"), rows("SELECT * FROM rb"));
        conn.rollback();
        conn.setAutoCommit(true);
        assertEquals(List.of("1:x:7"), rows("SELECT * FROM rb"));
        assertState("23505", "INSERT INTO rb (id) VALUES (1)");
    }

    void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.execute(sql));
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    List<String> rows(String sql) throws SQLException {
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
