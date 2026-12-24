package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ForeignKeyIntegrityTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("CREATE TABLE parent (id INT PRIMARY KEY, name VARCHAR(10))");
        st.execute("CREATE TABLE child (id INT PRIMARY KEY, pid INT REFERENCES parent(id))");
        st.executeUpdate("INSERT INTO parent (id, name) VALUES (1, 'a'), (2, 'b')");
        st.executeUpdate("INSERT INTO child (id, pid) VALUES (10, 1), (11, NULL)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("updating a referenced parent key is 23503; unreferenced keys and other columns may change")
    void parentKeyUpdateRestrict() throws SQLException {
        assertState("23503", "UPDATE parent SET id = 5 WHERE id = 1");
        st.executeUpdate("UPDATE parent SET id = 1, name = 'z' WHERE id = 1");
        st.executeUpdate("UPDATE parent SET id = 3 WHERE id = 2");
        assertEquals("z", single("SELECT name FROM parent WHERE id = 1"));
        assertEquals("1", single("SELECT COUNT(*) FROM parent WHERE id = 3"));
    }

    @Test
    @DisplayName("DROP TABLE of a referenced parent is 2BP01; CASCADE drops it and removes the child's foreign key")
    void dropReferencedTable() throws SQLException {
        assertState("2BP01", "DROP TABLE parent");
        st.execute("DROP TABLE parent CASCADE");
        st.executeUpdate("INSERT INTO child (id, pid) VALUES (12, 99)");
        assertEquals("3", single("SELECT COUNT(*) FROM child"));
    }

    @Test
    @DisplayName("a rolled-back DROP TABLE CASCADE restores the child's foreign key")
    void dropCascadeRollback() throws SQLException {
        conn.setAutoCommit(false);
        st.execute("DROP TABLE parent CASCADE");
        conn.rollback();
        conn.setAutoCommit(true);
        assertState("23503", "INSERT INTO child (id, pid) VALUES (12, 99)");
    }

    @Test
    @DisplayName("ADD FOREIGN KEY checks the parent table (42P01), column (42703) and orphan rows (23503)")
    void addForeignKey() throws SQLException {
        st.execute("CREATE TABLE late (id INT PRIMARY KEY, pid INT)");
        st.executeUpdate("INSERT INTO late (id, pid) VALUES (1, 1), (2, 42), (3, NULL)");
        assertState("42P01", "ALTER TABLE late ADD FOREIGN KEY (pid) REFERENCES nope(id)");
        assertState("42703", "ALTER TABLE late ADD FOREIGN KEY (pid) REFERENCES parent(nope)");
        assertState("23503", "ALTER TABLE late ADD CONSTRAINT fk_late FOREIGN KEY (pid) REFERENCES parent(id)");
        st.executeUpdate("DELETE FROM late WHERE id = 2");
        st.execute("ALTER TABLE late ADD CONSTRAINT fk_late FOREIGN KEY (pid) REFERENCES parent(id)");
        assertState("23503", "INSERT INTO late (id, pid) VALUES (4, 42)");
        st.execute("ALTER TABLE late DROP CONSTRAINT fk_late");
        st.executeUpdate("INSERT INTO late (id, pid) VALUES (4, 42)");
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.execute(sql));
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    private String single(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }
}
