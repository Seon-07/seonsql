package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Conditions that compare a TIMESTAMP or DATE column with text or with the other of the two types. */
class DateConditionIndexTest {
    private static final List<Object> VALUES = List.of(
            "2026-02-03", "2026-02-03 00:00:00", "2026-02-03 09:30:00", "2026-02-03T09:30:00", "2026-02-02 23:59:59.999999999",
            "2026-02-03 00:00:00.000000001", "2026-2-3 9:30:00", "1969-12-31 12:00:00", "0001-01-01", "9999-12-31 23:59:59",
            Timestamp.valueOf("2026-02-03 00:00:00"), Timestamp.valueOf("2026-02-03 09:30:00"),
            LocalDateTime.of(2026, 2, 3, 9, 30, 0, 1), LocalDate.of(2026, 2, 3), Date.valueOf("1969-12-31"));

    private String url;
    private Connection conn;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        db = conn.unwrap(SeonConnection.class).getDatabase();
        try (Statement st = conn.createStatement()) {
            for (String table : List.of("plain", "indexed", "composite")) {
                st.execute("CREATE TABLE " + table + " (id INT, g INT, at TIMESTAMP, d DATE)");
            }
            st.execute("CREATE INDEX indexed_at ON indexed (at)");
            st.execute("CREATE INDEX indexed_d ON indexed (d)");
            st.execute("CREATE INDEX composite_at ON composite (g, at)");
            st.execute("CREATE INDEX composite_d ON composite (g, d)");
        }
        LocalDateTime start = LocalDateTime.of(2026, 1, 30, 0, 0);
        for (String table : List.of("plain", "indexed", "composite")) {
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO " + table + " VALUES (?, 1, ?, ?)")) {
                for (int i = 0; i < 40; i++) {
                    // every 9.5 hours of ten days around the values, some rows long before and one NULL
                    LocalDateTime at = i < 4 ? LocalDateTime.of(1969, 12, 30 + i % 2, 12 * (i / 2), 0) : start.plusMinutes(570L * i);
                    ps.setInt(1, i);
                    ps.setObject(2, i == 39 ? null : at);
                    ps.setObject(3, i == 39 ? null : at.toLocalDate());
                    ps.executeUpdate();
                }
            }
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    /** @return the ids in order, or the SQLSTATE of the failure */
    private String ids(String table, String condition, Object... params) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM " + table + " WHERE g = 1 AND " + condition + " ORDER BY id")) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            List<Integer> ids = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getInt(1));
                }
            }
            return ids.toString();
        } catch (SQLException e) {
            return e.getSQLState();
        }
    }

    private void assertSameThroughIndexes(String condition, Object... params) {
        String expected = ids("plain", condition, params);
        for (String table : List.of("indexed", "composite")) {
            long hits = db.getIndexHitCount();
            long scans = db.getFullScanCount();
            assertEquals(expected, ids(table, condition, params), table + ": " + condition + " " + List.of(params));
            assertEquals("1 hits, 0 scans", (db.getIndexHitCount() - hits) + " hits, " + (db.getFullScanCount() - scans) + " scans",
                    table + ": " + condition + " " + List.of(params));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"at", "d"})
    @DisplayName("every comparison with text, TIMESTAMP or DATE finds the rows a full read finds, through the index")
    void comparisonsUseTheIndex(String column) {
        for (Object value : VALUES) {
            for (String op : List.of("=", "<", "<=", ">", ">=")) {
                assertSameThroughIndexes(column + " " + op + " ?", value);
            }
            assertSameThroughIndexes("? >= " + column, value);
            assertSameThroughIndexes(column + " IN (?, '2026-02-04', '2026-02-05 09:30:00')", value);
            assertSameThroughIndexes(column + " BETWEEN ? AND '2026-02-05 09:30:00'", value);
            assertSameThroughIndexes(column + " BETWEEN '1969-12-31 00:00:00.000001' AND ?", value);
        }
    }

    @Test
    @DisplayName("a DATE column and a time of day: = finds nothing, > and >= start the next day, < and <= include the day")
    void dateColumnWithTimeOfDay() {
        String onTheDay = ids("plain", "d = '2026-02-03'");
        String before = ids("plain", "d < '2026-02-03'");
        String upToTheDay = ids("plain", "d <= '2026-02-03'");
        String after = ids("plain", "d > '2026-02-03'");

        assertEquals("[]", ids("indexed", "d = '2026-02-03 09:30:00'"));
        assertEquals(after, ids("indexed", "d > '2026-02-03 09:30:00'"));
        assertEquals(after, ids("indexed", "d >= '2026-02-03 09:30:00'"));
        assertEquals(upToTheDay, ids("indexed", "d < '2026-02-03 09:30:00'"));
        assertEquals(upToTheDay, ids("indexed", "d <= '2026-02-03 09:30:00'"));
        assertEquals(onTheDay, ids("indexed", "d = '2026-02-03 00:00:00'"));
        assertEquals(before, ids("indexed", "d < '2026-02-03 00:00:00'"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"at", "d"})
    @DisplayName("text that is no time fails like a full read does, also next to a usable bound")
    void unreadableText(String column) {
        for (String condition : List.of("@ = 'soon'", "@ > '2026-02-03 09:30'", "@ IN ('2026-02-03', 'soon')", "@ BETWEEN '9999-01-01' AND 'soon'",
                "@ BETWEEN 'soon' AND '0001-01-01'", "@ < 'soon' AND @ > '9999-01-01'")) {
            String sql = condition.replace("@", column);
            assertEquals("22P02", ids("plain", sql), sql);
            assertEquals("22P02", ids("indexed", sql), sql);
        }
    }

    @Test
    @DisplayName("a number or a BOOLEAN next to a TIMESTAMP or DATE is compared as before, without the index")
    void otherTypes() {
        for (String column : List.of("at", "d")) {
            for (Object value : List.of(5, 2026.5, true)) {
                for (String op : List.of("=", "<", ">")) {
                    assertEquals(ids("plain", column + " " + op + " ?", value), ids("indexed", column + " " + op + " ?", value));
                }
            }
        }
    }
}
