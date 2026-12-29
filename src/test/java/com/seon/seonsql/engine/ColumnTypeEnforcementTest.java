package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ColumnTypeEnforcementTest {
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
    @DisplayName("INT column rejects fractions and out-of-range values with 22003 and accepts 2.0")
    void integerColumn() throws SQLException {
        st.execute("CREATE TABLE n (id INT PRIMARY KEY, v INT, b BIGINT)");
        assertState("22003", "INSERT INTO n (id, v) VALUES (1, 1.5)");
        assertState("22003", "INSERT INTO n (id, v) VALUES (1, 3000000000)");
        assertState("22003", "INSERT INTO n (id, v) VALUES (1, '2.5')");
        assertState("22003", "INSERT INTO n (id, b) VALUES (1, 1e30)");
        st.executeUpdate("INSERT INTO n (id, v, b) VALUES (1, 2.0, 3000000000)");
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO n (id, v) VALUES (?, ?)")) {
            ps.setInt(1, 2);
            ps.setDouble(2, 7.25);
            SQLException e = assertThrows(SQLException.class, ps::executeUpdate);
            assertEquals("22003", e.getSQLState());
        }
        assertEquals("2:3000000000", single("SELECT v, b FROM n WHERE id = 1"));
        assertEquals("1", single("SELECT COUNT(*) FROM n"));
    }

    @Test
    @DisplayName("VARCHAR(n) rejects overflow with 22001 but trims trailing blanks; VARBINARY(n) counts bytes; unbounded types are not length-checked")
    void varcharLength() throws SQLException {
        st.execute("CREATE TABLE s (id INT PRIMARY KEY, c VARCHAR(3), u VARCHAR, t TEXT, bin VARBINARY(4))");
        assertState("22001", "INSERT INTO s (id, c) VALUES (1, 'abcd')");
        st.executeUpdate("INSERT INTO s (id, c) VALUES (1, 'abc  ')");
        assertEquals("abc", single("SELECT c FROM s WHERE id = 1"));
        String big = "x".repeat(300);
        assertState("22001", "INSERT INTO s (id, bin) VALUES (2, 'abcde')");
        assertState("22001", "INSERT INTO s (id, bin) VALUES (2, 'abcd ')");
        st.executeUpdate("INSERT INTO s (id, u, t, bin) VALUES (2, '" + big + "', '" + big + "', 'abcd')");
        assertEquals("300:300", single("SELECT LENGTH(u), LENGTH(t) FROM s WHERE id = 2"));
    }

    @Test
    @DisplayName("DECIMAL(5,2) rounds the scale HALF_UP and rejects precision overflow with 22003")
    void decimalPrecision() throws SQLException {
        st.execute("CREATE TABLE d (id INT PRIMARY KEY, amt DECIMAL(5, 2), free DECIMAL)");
        st.executeUpdate("INSERT INTO d (id, amt, free) VALUES (1, 1.005, 1.23456)");
        try (ResultSet rs = st.executeQuery("SELECT amt, free FROM d WHERE id = 1")) {
            rs.next();
            assertEquals(new BigDecimal("1.01"), rs.getBigDecimal(1));
            assertEquals(new BigDecimal("1.23456"), rs.getBigDecimal(2));
        }
        assertState("22003", "INSERT INTO d (id, amt) VALUES (2, 1234.5)");
        st.executeUpdate("INSERT INTO d (id, amt) VALUES (3, 999.994)");
        assertState("22003", "INSERT INTO d (id, amt) VALUES (4, 999.995)");
    }

    @Test
    @DisplayName("UPDATE SET follows the same assignment rules and only checks the assigned columns")
    void updateAssignment() throws SQLException {
        st.execute("CREATE TABLE u (id INT PRIMARY KEY, v INT, c VARCHAR(2), amt DECIMAL(4, 1))");
        st.executeUpdate("INSERT INTO u (id, v, c, amt) VALUES (1, 1, 'ab', 1.0)");
        assertState("22003", "UPDATE u SET v = 2.5 WHERE id = 1");
        assertState("22001", "UPDATE u SET c = 'abc' WHERE id = 1");
        assertState("22003", "UPDATE u SET amt = 1000 WHERE id = 1");
        st.executeUpdate("UPDATE u SET v = v * 2, amt = 12.34 WHERE id = 1");
        assertEquals("2:ab:12.3", single("SELECT v, c, amt FROM u WHERE id = 1"));
    }

    @Test
    @DisplayName("an invalid DEFAULT is rejected when the table is created")
    void invalidDefault() throws SQLException {
        assertState("22001", "CREATE TABLE bad (id INT, c VARCHAR(2) DEFAULT 'abc')");
        assertState("22003", "CREATE TABLE bad (id INT, v INT DEFAULT 1.5)");
        st.execute("CREATE TABLE good (id INT, v INT DEFAULT 7)");
        st.executeUpdate("INSERT INTO good (id) VALUES (1)");
        assertEquals("7", single("SELECT v FROM good"));
    }

    @Test
    @DisplayName("SUM over BIGINT overflows with 22003")
    void sumOverflow() throws SQLException {
        st.execute("CREATE TABLE big (v BIGINT)");
        st.executeUpdate("INSERT INTO big (v) VALUES (9223372036854775807), (1)");
        assertState("22003", "SELECT SUM(v) FROM big");
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> {
            if (st.execute(sql)) {
                try (ResultSet rs = st.getResultSet()) {
                    while (rs.next()) {
                        rs.getObject(1);
                    }
                }
            }
        });
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    private String single(String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            StringBuilder sb = new StringBuilder();
            for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                if (i > 1) {
                    sb.append(':');
                }
                sb.append(rs.getString(i));
            }
            return sb.toString();
        }
    }
}
