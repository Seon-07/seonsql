package com.seon.seonsql.jdbc;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcSmokeTest {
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

    @Test
    @DisplayName("DriverManager 로 연결하면 SeonConnection 이 열린다")
    void connect() throws SQLException {
        assertInstanceOf(SeonConnection.class, conn);
        assertFalse(conn.isClosed());
        assertTrue(conn.getAutoCommit());
    }

    @Test
    @DisplayName("CREATE, INSERT, SELECT, UPDATE, DELETE 기본 흐름")
    void crud() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INT PRIMARY KEY, name VARCHAR(50), age INT)");
            assertEquals(1, st.executeUpdate("INSERT INTO users (id, name, age) VALUES (1, 'kim', 30)"));
            assertEquals(2, st.executeUpdate("INSERT INTO users (id, name, age) VALUES (2, 'lee', 25), (3, 'park', 40)"));

            assertEquals(List.of("1:kim:30", "2:lee:25", "3:park:40"), rows(st, "SELECT id, name, age FROM users ORDER BY id"));

            assertEquals(2, st.executeUpdate("UPDATE users SET age = age + 1 WHERE age >= 30"));
            assertEquals(List.of("1:kim:31", "2:lee:25", "3:park:41"), rows(st, "SELECT id, name, age FROM users ORDER BY id"));

            assertEquals(1, st.executeUpdate("DELETE FROM users WHERE name = 'lee'"));
            assertEquals(List.of("1:kim:31", "3:park:41"), rows(st, "SELECT id, name, age FROM users ORDER BY id"));

            assertEquals(0, st.executeUpdate("DELETE FROM users WHERE id = 999"));
        }
    }

    @Test
    @DisplayName("PreparedStatement 바인딩: 작은따옴표와 물음표가 든 문자열, setNull")
    void preparedStatementBinding() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE notes (id INT PRIMARY KEY, body VARCHAR(200), memo VARCHAR(50))");
        }
        String tricky = "It's a 'quoted' value? or not?";
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO notes (id, body, memo) VALUES (?, ?, ?)")) {
            ps.setInt(1, 1);
            ps.setString(2, tricky);
            ps.setNull(3, Types.VARCHAR);
            assertEquals(1, ps.executeUpdate());

            ps.setInt(1, 2);
            ps.setString(2, "plain");
            ps.setString(3, "m");
            assertEquals(1, ps.executeUpdate());
        }

        try (PreparedStatement ps = conn.prepareStatement("SELECT id, body, memo FROM notes WHERE body = ?")) {
            ps.setString(1, tricky);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("id"));
                assertEquals(tricky, rs.getString("body"));
                assertNull(rs.getString("memo"));
                assertTrue(rs.wasNull());
                assertFalse(rs.next());
            }
        }

        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM notes WHERE memo IS NULL")) {
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertFalse(rs.next());
            }
        }
    }

    @Test
    @DisplayName("문자열 리터럴 안의 물음표는 파라미터로 세지 않는다")
    void questionMarkInsideLiteralIsNotParameter() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE notes (id INT PRIMARY KEY, body VARCHAR(200), memo VARCHAR(50))");
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO notes (id, body, memo) VALUES (?, 'what?', ?)")) {
            assertEquals(2, ps.getParameterMetaData().getParameterCount());
            ps.setInt(1, 10);
            ps.setString(2, "it''s");
            assertEquals(1, ps.executeUpdate());
        }
        try (Statement st = conn.createStatement()) {
            assertEquals(List.of("10:what?:it''s"), rows(st, "SELECT id, body, memo FROM notes"));
            assertEquals(List.of("10:what?:it''s"), rows(st, "SELECT id, body, memo FROM notes WHERE body = 'what?'"));
        }
    }

    @Test
    @DisplayName("IDENTITY 컬럼은 getGeneratedKeys 로 1부터 증가하는 키를 돌려준다")
    void generatedKeys() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE items (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, name VARCHAR(100))");
        }
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO items (name) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, "first");
            assertEquals(1, ps.executeUpdate());
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertTrue(keys.next());
                assertEquals(1L, keys.getLong(1));
                assertFalse(keys.next());
            }

            ps.setString(1, "second");
            assertEquals(1, ps.executeUpdate());
            try (ResultSet keys = ps.getGeneratedKeys()) {
                assertTrue(keys.next());
                assertEquals(2L, keys.getLong(1));
            }
        }
        try (Statement st = conn.createStatement()) {
            assertEquals(1, st.executeUpdate("INSERT INTO items (name) VALUES ('third')", Statement.RETURN_GENERATED_KEYS));
            try (ResultSet keys = st.getGeneratedKeys()) {
                assertTrue(keys.next());
                assertEquals(3L, keys.getLong(1));
            }
            assertEquals(List.of("1:first", "2:second", "3:third"), rows(st, "SELECT id, name FROM items ORDER BY id"));
        }
    }

    @Test
    @DisplayName("autoCommit=false 에서 rollback 하면 변경이 사라진다")
    void rollbackDiscardsChanges() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE acct (id INT PRIMARY KEY, balance INT)");
            st.executeUpdate("INSERT INTO acct (id, balance) VALUES (1, 100)");
        }

        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO acct (id, balance) VALUES (2, 200)");
            st.executeUpdate("UPDATE acct SET balance = 0 WHERE id = 1");
            assertEquals(List.of("1:0", "2:200"), rows(st, "SELECT id, balance FROM acct ORDER BY id"));
        }
        conn.rollback();
        conn.setAutoCommit(true);

        try (Connection other = TestDb.connect(url); Statement st = other.createStatement()) {
            assertEquals(List.of("1:100"), rows(st, "SELECT id, balance FROM acct ORDER BY id"));
        }
    }

    @Test
    @DisplayName("autoCommit=false 에서 commit 하면 다른 연결에서도 보인다")
    void commitPublishesChanges() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE acct (id INT PRIMARY KEY, balance INT)");
        }

        conn.setAutoCommit(false);
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO acct (id, balance) VALUES (1, 100)");
            st.executeUpdate("INSERT INTO acct (id, balance) VALUES (2, 200)");
        }
        conn.commit();
        conn.setAutoCommit(true);

        try (Connection other = TestDb.connect(url); Statement st = other.createStatement()) {
            assertEquals(List.of("1:100", "2:200"), rows(st, "SELECT id, balance FROM acct ORDER BY id"));
        }
    }

    @Test
    @DisplayName("CR3-3: integer getters truncate toward zero and report errors as SQLException (22003 out of range)")
    void numericGetterConversion() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE n (id INT PRIMARY KEY, v INT, big BIGINT, d DOUBLE, s VARCHAR(10))");
            st.executeUpdate("INSERT INTO n (id, v, big, d, s) VALUES (1, 2, 5000000000, -2.7, 'abc'), (2, 3, 40000, 200.9, '12'), (3, 3, 1, 0.5, 'x')");
            try (ResultSet rs = st.executeQuery("SELECT AVG(v) FROM n")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertEquals(2L, rs.getLong(1));
            }
            try (ResultSet rs = st.executeQuery("SELECT big, d, s FROM n ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(5000000000L, rs.getLong(1));
                assertSqlState("22003", () -> rs.getInt(1));
                assertSqlState("22003", () -> rs.getObject(1, Integer.class));
                assertEquals(-2, rs.getInt(2));
                assertEquals(-2L, rs.getLong(2));
                assertThrows(SQLException.class, () -> rs.getInt(3));
                assertThrows(SQLException.class, () -> rs.getDouble(3));
                assertTrue(rs.next());
                assertSqlState("22003", () -> rs.getShort(1));
                assertEquals(40000, rs.getInt(1));
                assertSqlState("22003", () -> rs.getByte(2));
                assertEquals(200, rs.getShort(2));
                assertEquals(12, rs.getInt(3));
            }
        }
    }

    private static void assertSqlState(String expected, Executable call) {
        SQLException e = assertThrows(SQLException.class, call);
        assertEquals(expected, e.getSQLState(), e.getMessage());
    }

    private static List<String> rows(Statement st, String sql) throws SQLException {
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
