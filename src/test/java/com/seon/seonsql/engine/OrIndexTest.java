package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Conditions joined by OR, as a lookup of several composite keys is, compared with the same rows in a table without indexes. */
@Timeout(120)
class OrIndexTest {
    private static final int ROWS = 2_000;

    private final String url = TestDb.uniqueMemUrl();
    private Connection connection;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        connection = TestDb.connect(url);
        db = connection.unwrap(SeonConnection.class).getDatabase();
        String rows = IntStream.range(0, ROWS)
                .mapToObj(i -> "(" + i / 4 + ", " + i % 4 + ", " + (i % 50 == 0 ? "NULL" : i % 100) + ", 'm" + i % 7 + "', " + i % 2 + ")")
                .collect(Collectors.joining(", "));
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE ck (no BIGINT NOT NULL, shop INT NOT NULL, grp INT, memo VARCHAR(10), half INT, PRIMARY KEY (no, shop))");
            st.execute("CREATE TABLE plain (no BIGINT, shop INT, grp INT, memo VARCHAR(10), half INT)");
            st.execute("CREATE INDEX ck_shop_grp ON ck (shop, grp)");
            st.execute("CREATE INDEX ck_half ON ck (half)");
            st.execute("INSERT INTO ck VALUES " + rows);
            st.execute("INSERT INTO plain VALUES " + rows);
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        connection.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("Every side of OR that fixes leading columns of one index is looked up in it")
    void readsIndex() throws SQLException {
        assertReads(3, true, "(no, shop) IN ((?, ?), (?, ?), (?, ?))", 7L, 1, 499L, 3, 0L, 0);
        assertReads(2, true, "(no = ? AND shop = ?) OR (? = shop AND no = ?)", 7L, 1, 3, 499L);
        assertReads(1, true, "(no = ? AND shop = ?) OR (no = ? AND shop = ?)", 7L, 1, 7L, 1);
        assertReads(8, true, "no = ? OR no = ?", 3L, 5L);
        assertReads(12, true, "no IN (?, ?) OR no = ?", 3L, 5L, 9L);
        assertReads(5, true, "no = ? OR (no = ? AND shop = ?)", 3L, 5L, 2);
        assertReads(40, true, "(shop, grp) IN ((?, ?), (?, ?))", 1, 5, 3, 7);
    }

    @Test
    @DisplayName("Other AND conditions still decide, and an index of theirs is left for one that finds fewer rows")
    void combinesWithAnd() throws SQLException {
        assertReads(1, true, "(no, shop) IN ((?, ?), (?, ?)) AND memo = ?", 0L, 0, 0L, 1, "m1");
        assertReads(1, true, "half = ? AND (no, shop) IN ((?, ?), (?, ?))", 1, 7L, 1, 9L, 2);
        assertReads(2, true, "half IN (?, ?) AND (no, shop) IN ((?, ?), (?, ?))", 1, 0, 7L, 1, 9L, 2);
        assertReads(1, true, "(no = ? OR no = ?) AND (shop = ? OR shop = ?) AND grp = ?", 3L, 5L, 2, 0, 14);
    }

    @Test
    @DisplayName("NULL and constants of other types find what a scan finds")
    void constantsOfOtherTypes() throws SQLException {
        assertReads(1, true, "(no, shop) IN ((?, ?), (?, ?), (?, ?))", 7L, 1, null, null, null, 2);
        assertReads(0, true, "(no, shop) IN ((?, ?), (?, ?))", null, null, 5L, null);
        assertReads(2, true, "(no, shop) IN ((?, ?), (?, ?), (?, ?))", 7, 1L, new BigDecimal("9.00"), 2.0, 7.5, 1);
        assertReads(1, true, "(no, shop) IN ((?, ?), (?, ?))", 7L, 1, Long.MAX_VALUE, 3_000_000_000L);
        assertReads(1, false, "(no = ? AND shop = ?) OR (memo = ? AND no = ?)", "7", 1, "none", 1L);
    }

    @Test
    @DisplayName("The table is scanned when one side of OR needs every row or most rows are wanted")
    void scans() throws SQLException {
        assertReads(290, false, "no = ? OR memo = ?", 3L, "m3");
        assertReads(4, false, "no = ? OR shop = ?", 3L, 9);
        assertReads(ROWS, false, "half = ? OR half = ?", 0, 1);
    }

    @Test
    @DisplayName("A condition that divides by zero on a row another index would read is not evaluated there")
    void keepsIndexWhenConditionMightFail() throws SQLException {
        String where = " WHERE 10 / (grp - 4) > 0 AND shop = ? AND grp = ? AND (no = ? OR no = ?)";
        assertEquals(List.of(), rows("SELECT no FROM ck" + where, 0, 8, 1L, 26L));
        assertThrows(SQLException.class, () -> rows("SELECT no FROM plain" + where, 0, 8, 1L, 26L));
    }

    @Test
    @DisplayName("Rows come in the order of the index that the other conditions use, with OR or without it")
    void keepsOrder() throws SQLException {
        for (String other : List.of("half = 1", "half IN (1, 0)", "half > 0")) {
            // when
            List<String> all = rows("SELECT no, shop FROM ck WHERE " + other);
            List<String> found = rows("SELECT no, shop FROM ck WHERE " + other + " AND (no, shop) IN ((7, 1), (300, 3), (9, 1), (9, 0))");

            // then
            assertEquals(all.stream().filter(List.of("7|1", "300|3", "9|1", "9|0")::contains).toList(), found, other);
        }
    }

    @Test
    @DisplayName("UPDATE, DELETE and FOR UPDATE look the keys up too")
    void writes() throws SQLException {
        String where = " WHERE (no, shop) IN ((?, ?), (?, ?))";
        long scans = db.getFullScanCount();
        connection.setAutoCommit(false);
        assertEquals(List.of("7|1", "9|2"), rows("SELECT no, shop FROM ck" + where + " FOR UPDATE", 7L, 1, 9L, 2));
        assertEquals(2, update("UPDATE ck SET memo = 'new'" + where, 7L, 1, 9L, 2));
        assertEquals(2, update("DELETE FROM ck" + where, 7L, 1, 9L, 2));
        assertEquals(List.of(), rows("SELECT no, shop FROM ck" + where, 7L, 1, 9L, 2));
        connection.rollback();
        assertEquals(List.of("7|1|m1", "9|2|m3"), rows("SELECT no, shop, memo FROM ck" + where, 7L, 1, 9L, 2));
        connection.commit();
        assertEquals(scans, db.getFullScanCount());
    }

    @Test
    @DisplayName("The first table of a join is read by the keys, and EXPLAIN names the index")
    void joinsAndExplain() throws SQLException {
        // given
        long scans = db.getFullScanCount();
        String from = " FROM ck LEFT JOIN plain p ON p.no = ck.no AND p.shop = ck.shop WHERE (ck.no, ck.shop) IN ((7, 1), (9, 2), (NULL, NULL))";

        // when
        List<String> rows = rows("SELECT ck.no, p.memo" + from);

        // then
        assertEquals(List.of("7|m1", "9|m3"), rows);
        assertEquals(scans, db.getFullScanCount());
        for (String sql : List.of("SELECT *" + from, "SELECT * FROM ck WHERE (no = 7 AND shop = 1) OR (no = 9 AND shop = 2)",
                "DELETE FROM ck WHERE (no, shop) IN ((7, 1), (9, 2))")) {
            assertEquals("INDEX_SCAN __pk", explain(sql), sql);
        }
    }

    @Test
    @DisplayName("A long chain of OR written by hand is looked up as well")
    void longChain() throws SQLException {
        String where = IntStream.range(0, 500).mapToObj(i -> "no = " + i * 400).collect(Collectors.joining(" OR "));
        assertReads(8, true, where);
    }

    @ParameterizedTest
    @CsvSource({"5, 4", "6, 5", "7, 6", "200, 134"})
    @DisplayName("A list of any length finds what a scan finds, as row values, as OR, under NOT and beside other conditions")
    void listLengths(int size, int found) throws SQLException {
        String pairs = IntStream.range(0, size).mapToObj(i -> "(" + i * 3 + ", " + i % 5 + ")").collect(Collectors.joining(", "));
        String or = IntStream.range(0, size).mapToObj(i -> "no = " + i * 3 + " AND " + i % 5 + " = shop").collect(Collectors.joining(" OR "));
        for (String where : List.of("(no, shop) IN (" + pairs + ")", or)) {
            assertReads(found, true, where);
            assertReads(ROWS - found, false, "NOT (" + where + ")");
            assertReads(found, false, "(" + where + ") AND memo LIKE 'm%' OR grp = -1");
        }
    }

    @Test
    @DisplayName("UPDATE and DELETE by a long list leave out a row that another transaction changed meanwhile")
    void changedMeanwhile() throws Exception {
        String where = " WHERE (half, grp) IN ((1, 29), (1, 31), " + IntStream.range(200, 210).mapToObj(i -> "(1, " + i + ")").collect(Collectors.joining(", ")) + ")";
        for (String write : List.of("UPDATE ck SET memo = 'new'" + where, "DELETE FROM ck" + where)) {
            connection.setAutoCommit(false);
            assertEquals(1, update("UPDATE ck SET grp = 77 WHERE grp IN (29, 30) AND no < 10 AND shop = 1"));
            try (Connection other = TestDb.connect(url); Statement st = other.createStatement()) {
                CompletableFuture<Integer> written = CompletableFuture.supplyAsync(() -> {
                    try {
                        return st.executeUpdate(write);
                    } catch (SQLException e) {
                        throw new IllegalStateException(e);
                    }
                });
                assertThrows(TimeoutException.class, () -> written.get(300, TimeUnit.MILLISECONDS), write);
                connection.commit();
                assertEquals(39, written.get(30, TimeUnit.SECONDS), write);
            }
            assertEquals(1, update("UPDATE ck SET grp = 29 WHERE no = 7 AND shop = 1"));
            connection.commit();
        }
    }

    private String explain(String sql) {
        var plan = QueryExplainer.explain(db, sql, false);
        return plan.get("accessType") + " " + plan.get("indexName");
    }

    private void assertReads(int found, boolean isIndexRead, String where, Object... params) throws SQLException {
        long scans = db.getFullScanCount();
        List<String> rows = rows("SELECT no, shop, grp, memo FROM ck WHERE " + where, params);
        assertEquals(isIndexRead ? 0 : 1, db.getFullScanCount() - scans, where);
        assertEquals(found, rows.size(), where);
        List<String> expected = rows("SELECT no, shop, grp, memo FROM plain WHERE " + where, params);
        Collections.sort(rows);
        Collections.sort(expected);
        assertEquals(expected, rows, where + " " + Arrays.toString(params));
    }

    private int update(String sql, Object... params) throws SQLException {
        try (PreparedStatement ps = prepare(sql, params)) {
            return ps.executeUpdate();
        }
    }

    private PreparedStatement prepare(String sql, Object... params) throws SQLException {
        PreparedStatement ps = connection.prepareStatement(sql);
        for (int i = 0; i < params.length; i++) {
            ps.setObject(i + 1, params[i]);
        }
        return ps;
    }

    private List<String> rows(String sql, Object... params) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (PreparedStatement ps = prepare(sql, params); ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                List<String> cells = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    cells.add(rs.getString(i));
                }
                rows.add(String.join("|", cells.stream().map(String::valueOf).toList()));
            }
        }
        return rows;
    }
}
