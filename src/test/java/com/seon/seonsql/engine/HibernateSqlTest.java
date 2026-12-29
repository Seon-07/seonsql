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

/** SQL that Hibernate 7 or a database tool sends and earlier versions refused. */
class HibernateSqlTest {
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
    @DisplayName("ALTER COLUMN SET DATA TYPE to a type with the same storage keeps rows, keys, NOT NULL and the default")
    void alterColumnToSameStorage() throws SQLException {
        // given
        st.execute("CREATE TABLE t (id uuid NOT NULL, status enum ('A','B') DEFAULT 'A' NOT NULL, code varchar(9) UNIQUE, PRIMARY KEY (id))");
        st.executeUpdate("INSERT INTO t (id, code) VALUES ('k1', 'c1')");

        // when
        st.execute("alter table if exists t alter column id set data type uuid");
        st.execute("alter table if exists t alter column status set data type enum ('A','B','C')");
        st.execute("ALTER TABLE PUBLIC.t ALTER code SET DATA TYPE varchar(9)");
        st.execute("alter table if exists missing alter column id set data type uuid");

        // then
        st.executeUpdate("INSERT INTO t (id) VALUES ('k2')");
        assertEquals(List.of("k1:A:c1", "k2:A:null"), rows(st, "SELECT id, status, code FROM t ORDER BY id"));
        assertState("23505", "INSERT INTO t (id) VALUES ('k1')");
        assertState("23505", "INSERT INTO t (id, code) VALUES ('k3', 'c1')");
        assertState("23502", "INSERT INTO t (id, status) VALUES ('k3', NULL)");
        assertState("23502", "INSERT INTO t (code) VALUES ('c3')");
    }

    @Test
    @DisplayName("ALTER COLUMN SET DATA TYPE applies a new VARCHAR length and refuses one that existing rows exceed")
    void alterColumnLength() throws SQLException {
        // given
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(3))");
        st.executeUpdate("INSERT INTO t VALUES (1, 'abc'), (2, NULL)");
        assertState("22001", "INSERT INTO t VALUES (3, 'abcde')");

        // when
        st.execute("ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(5)");
        st.executeUpdate("INSERT INTO t VALUES (3, 'abcde')");

        // then
        assertState("22001", "INSERT INTO t VALUES (4, 'abcdef')");
        assertState("22001", "ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(4)");
        st.executeUpdate("INSERT INTO t VALUES (5, 'vwxyz')");
        st.execute("ALTER TABLE t ALTER COLUMN v SET DATA TYPE TEXT");
        st.executeUpdate("INSERT INTO t VALUES (6, 'longer than five')");
        assertState("22001", "ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(5)");
        st.executeUpdate("DELETE FROM t WHERE id = 6");
        st.execute("ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(5)");
        assertState("22001", "INSERT INTO t VALUES (7, 'abcdef')");
        assertEquals(List.of("1:abc", "2:null", "3:abcde", "5:vwxyz"), rows(st, "SELECT id, v FROM t ORDER BY id"));
    }

    @Test
    @DisplayName("ALTER COLUMN refuses every change it cannot carry out")
    void alterColumnRefusals() throws SQLException {
        // given
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(3), d DECIMAL(10,2))");

        // when, then
        assertState("0A000", "ALTER TABLE t ALTER COLUMN id SET DATA TYPE BIGINT");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN id SET DATA TYPE SERIAL");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN v SET DATA TYPE INT");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN d SET DATA TYPE DECIMAL(10,4)");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN v SET NOT NULL");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN v SET DEFAULT 'x'");
        assertState("0A000", "ALTER TABLE t ALTER COLUMN v DROP NOT NULL");
        assertState("42000", "ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(3) USING v");
        assertState("42703", "ALTER TABLE t ALTER COLUMN nope SET DATA TYPE VARCHAR(3)");
        assertState("42P01", "ALTER TABLE nope ALTER COLUMN v SET DATA TYPE VARCHAR(3)");
    }

    @Test
    @DisplayName("ALTER COLUMN SET DATA TYPE rolls back with its transaction and survives a reopen once committed")
    void alterColumnIsTransactionalAndDurable(@TempDir Path dir) throws SQLException {
        // given
        String fileUrl = TestDb.fileUrl(dir, "alter");
        try (Connection file = TestDb.connect(fileUrl); Statement fst = file.createStatement()) {
            fst.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(3))");
            file.setAutoCommit(false);

            // when
            fst.execute("ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(5)");
            file.rollback();

            // then
            SQLException rolledBack = assertThrows(SQLException.class, () -> fst.executeUpdate("INSERT INTO t VALUES (1, 'abcde')"));
            assertEquals("22001", rolledBack.getSQLState());
            fst.execute("ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(5)");
            file.commit();
        }
        TestDb.closeDatabase(fileUrl);
        try (Connection file = TestDb.connect(fileUrl); Statement fst = file.createStatement()) {
            fst.executeUpdate("INSERT INTO t VALUES (1, 'abcde')");
            assertEquals(List.of("1:abcde"), rows(fst, "SELECT id, v FROM t"));
            SQLException tooLong = assertThrows(SQLException.class, () -> fst.executeUpdate("INSERT INTO t VALUES (2, 'abcdef')"));
            assertEquals("22001", tooLong.getSQLState());
        } finally {
            TestDb.closeDatabase(fileUrl);
        }
    }

    @Test
    @DisplayName("catalog.schema.table names work in every statement and a fourth part is a syntax error")
    void threePartNames() throws SQLException {
        // given
        st.execute("CREATE TABLE PUBLIC.PUBLIC.p (id INT PRIMARY KEY, v VARCHAR(5))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, pid INT REFERENCES PUBLIC.PUBLIC.p (id))");
        st.execute("CREATE INDEX ix_p_v ON PUBLIC.PUBLIC.p (v)");

        // when
        st.executeUpdate("INSERT INTO PUBLIC.PUBLIC.p (id, v) VALUES (1, 'a'), (2, 'b'), (3, 'c')");
        st.executeUpdate("INSERT INTO \"PUBLIC\".\"PUBLIC\".\"c\" VALUES (10, 1)");
        st.executeUpdate("UPDATE PUBLIC.PUBLIC.p SET v = 'z' WHERE id = 2");
        st.executeUpdate("DELETE FROM PUBLIC.PUBLIC.p WHERE id = 3");

        // then
        assertEquals(List.of("1:a", "2:z"), rows(st, "SELECT t.id, t.v FROM PUBLIC.PUBLIC.p t ORDER BY t.id"));
        assertEquals(List.of("10:a"), rows(st, "SELECT c.id, p.v FROM PUBLIC.PUBLIC.c JOIN PUBLIC.PUBLIC.p ON p.id = c.pid"));
        assertState("23503", "DELETE FROM p WHERE id = 1");
        assertState("42000", "DELETE FROM x.PUBLIC.PUBLIC.p");
        st.execute("DROP TABLE PUBLIC.PUBLIC.c");
        assertState("42P01", "DELETE FROM c");
    }

    @Test
    @DisplayName("COMMENT ON TABLE and COLUMN is accepted without an effect, other COMMENT statements are not")
    void commentOn() throws SQLException {
        // given
        st.execute("CREATE TABLE t (id INT PRIMARY KEY, comment VARCHAR(5))");

        // when
        st.execute("comment on table t is 'it''s a table'");
        st.execute("comment on column PUBLIC.t.id is 'key'");
        st.execute("COMMENT ON COLUMN \"t\".\"comment\" IS NULL;");
        st.execute("comment on table missing is ''");

        // then
        st.executeUpdate("INSERT INTO t (id, comment) VALUES (1, 'a')");
        assertEquals(List.of("1:a"), rows(st, "SELECT id, comment FROM t"));
        assertState("42000", "comment on table t");
        assertState("42000", "comment on table t is 5");
        assertState("42000", "comment on view t is 'x'");
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.executeUpdate(sql), sql);
        assertEquals(expected, e.getSQLState(), sql + " -> " + e.getMessage());
    }

    private static List<String> rows(Statement target, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = target.executeQuery(sql)) {
            int columns = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= columns; i++) {
                    row.add(rs.getString(i));
                }
                out.add(String.join(":", row.stream().map(String::valueOf).toList()));
            }
        }
        return out;
    }
}
