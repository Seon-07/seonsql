package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PersistenceTest {
    @TempDir
    Path dir;

    private String url;

    @AfterEach
    void tearDown() throws SQLException {
        if (url != null) {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("파일 모드: 연결과 DB 를 닫고 다시 열어도 행이 남아 있다")
    void rowsSurviveReopen() throws SQLException {
        url = TestDb.fileUrl(dir, "basic");
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INT PRIMARY KEY, name VARCHAR(50))");
            st.executeUpdate("INSERT INTO users (id, name) VALUES (1, 'kim'), (2, 'lee'), (3, 'park')");
        }
        TestDb.closeDatabase(url);
        assertTrue(Files.exists(dir.resolve("basic.db")));
        assertTrue(Files.exists(dir.resolve("basic.cat")));

        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id, name FROM users ORDER BY id")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
            assertEquals("kim", rs.getString(2));
            assertTrue(rs.next());
            assertEquals("lee", rs.getString(2));
            assertTrue(rs.next());
            assertEquals("park", rs.getString(2));
            assertFalse(rs.next());
        }
    }

    @Test
    @DisplayName("파일 모드: 여러 페이지에 걸친 INSERT/UPDATE/DELETE 결과가 재오픈 후에도 같다")
    void multiPageChangesSurviveReopen() throws SQLException {
        url = TestDb.fileUrl(dir, "multi");
        String filler = "x".repeat(100);
        try (Connection conn = TestDb.connect(url)) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE big (id INT PRIMARY KEY, grp INT, payload VARCHAR(200))");
            }
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO big (id, grp, payload) VALUES (?, ?, ?)")) {
                for (int i = 1; i <= 300; i++) {
                    ps.setInt(1, i);
                    ps.setInt(2, i % 3);
                    ps.setString(3, filler + i);
                    ps.executeUpdate();
                }
            }
            try (Statement st = conn.createStatement()) {
                assertEquals(100, st.executeUpdate("UPDATE big SET payload = 'updated' WHERE grp = 1"));
                assertEquals(100, st.executeUpdate("DELETE FROM big WHERE grp = 2"));
            }
        }
        TestDb.closeDatabase(url);

        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*), SUM(id) FROM big")) {
                assertTrue(rs.next());
                assertEquals(200L, rs.getLong(1));
                // grp 0 (3,6,...,300) + grp 1 (1,4,...,298)
                assertEquals(15150L + 14950L, rs.getLong(2));
            }
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM big WHERE payload = 'updated'")) {
                assertTrue(rs.next());
                assertEquals(100L, rs.getLong(1));
            }
            try (ResultSet rs = st.executeQuery("SELECT payload FROM big WHERE id = 300")) {
                assertTrue(rs.next());
                assertEquals(filler + 300, rs.getString(1));
            }
        }
    }

    @Test
    @DisplayName("파일 모드: 재오픈 후 PK 인덱스가 다시 만들어져 중복 키를 거부한다")
    void primaryKeyIndexRebuiltOnReopen() throws SQLException {
        url = TestDb.fileUrl(dir, "pk");
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id INT PRIMARY KEY, name VARCHAR(50))");
            st.executeUpdate("INSERT INTO users (id, name) VALUES (1, 'kim'), (2, 'lee')");
        }
        TestDb.closeDatabase(url);

        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
            SQLException ex = assertThrows(SQLException.class,
                    () -> st.executeUpdate("INSERT INTO users (id, name) VALUES (1, 'dup')"));
            assertEquals("23505", ex.getSQLState());
            try (ResultSet rs = st.executeQuery("SELECT name FROM users WHERE id = 2")) {
                assertTrue(rs.next());
                assertEquals("lee", rs.getString(1));
            }
        }
    }
}
