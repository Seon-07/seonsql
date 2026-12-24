package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubqueryMemoTest {
    private String url;
    private Connection conn;
    private Statement st;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        db = conn.unwrap(SeonConnection.class).getDatabase();
        st.execute("CREATE TABLE o (id INT PRIMARY KEY, k INT, d DECIMAL)");
        st.execute("CREATE TABLE i (k INT, v INT)");
        StringBuilder sb = new StringBuilder("INSERT INTO o (id, k, d) VALUES ");
        for (int n = 0; n < 120; n++) {
            sb.append(n == 0 ? "" : ", ").append('(').append(n).append(", ").append(n % 4 == 3 ? "NULL" : String.valueOf(n % 4))
                    .append(", ").append(n % 2 == 0 ? "1.0" : "1.00").append(')');
        }
        st.executeUpdate(sb.toString());
        st.executeUpdate("INSERT INTO i (k, v) VALUES (0, 10), (1, 11), (1, 12)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("PH-2: a correlated subquery runs once per distinct outer value tuple, NULL included")
    void correlatedRunsOncePerOuterTuple() throws SQLException {
        long before = db.getFullScanCount();
        assertEquals(List.of("60"), column("SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k)"));
        long scans = db.getFullScanCount() - before;
        assertTrue(scans <= 1 + 4, "inner scans should follow the 4 distinct k values, got " + scans);

        assertEquals(List.of("0:10", "1:23", "2:null", "3:null", "4:10"),
                rows("SELECT id, (SELECT SUM(v) FROM i WHERE i.k = o.k) FROM o WHERE id < 5 ORDER BY id"));
        assertEquals(List.of("90"), column("SELECT COUNT(*) FROM o WHERE o.k NOT IN (SELECT k FROM i WHERE i.v > o.k + 10)"));
    }

    @Test
    @DisplayName("PH-2: memo keys keep DECIMAL scale apart and add columns read on later runs")
    void memoKeyIsExact() throws SQLException {
        assertEquals(List.of("0:1.0", "1:1.00", "2:1.0"), rows("SELECT id, (SELECT o.d FROM i WHERE i.v = 10) FROM o WHERE id < 3 ORDER BY id"));
        assertEquals(List.of("0:x", "1:y", "2:z", "3:z", "5:z"),
                rows("SELECT id, (SELECT CASE WHEN o.k = 0 THEN 'x' WHEN o.id = 1 THEN 'y' ELSE 'z' END FROM i WHERE i.v = 10) "
                        + "FROM o WHERE id IN (0, 1, 2, 3, 5) ORDER BY id"));
    }

    @Test
    @DisplayName("PH-2: subqueries calling NEXT VALUE FOR are never memoized")
    void nextValueIsNotMemoized() throws SQLException {
        st.execute("CREATE SEQUENCE s START WITH 1");
        assertEquals(List.of("1", "2", "3", "4"),
                column("SELECT (SELECT NEXT VALUE FOR s FROM i WHERE i.v = 10 AND o.k = o.k + 0) FROM o WHERE id IN (0, 4, 8, 12) ORDER BY id"));
    }

    @Test
    @DisplayName("PH-2: EXISTS stops at the first match; aggregates, LIMIT and OFFSET keep full semantics")
    void existsShortCircuit() throws SQLException {
        st.execute("CREATE TABLE z (x INT)");
        st.executeUpdate("INSERT INTO z (x) VALUES (3), (2)");
        assertEquals(List.of("1"), column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT 1 FROM z WHERE 10 / (z.x - 2) > 0)"));
        assertThrows(SQLException.class,
                () -> column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT 1 FROM z WHERE 10 / (z.x - 2) > 0 OFFSET 1)"));
        assertEquals(List.of("1"), column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT COUNT(*) FROM z WHERE z.x > 100)"));
        assertEquals(List.of("0"), column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT 1 FROM z WHERE z.x > o.k LIMIT 0)"));
        assertEquals(List.of("0"), column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT x FROM z OFFSET 2)"));
        assertEquals(List.of("1"), column("SELECT COUNT(*) FROM o WHERE id = 0 AND EXISTS (SELECT DISTINCT x FROM z ORDER BY x)"));
    }

    @Test
    @DisplayName("test gap: an OR branch that never reaches the outer column shares one result; mixed runs stay exact")
    void orBranchIndependentOfOuter() throws SQLException {
        long before = db.getFullScanCount();
        assertEquals(List.of("120"), column("SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.v >= 10 OR i.k = o.k)"));
        long scans = db.getFullScanCount() - before;
        assertTrue(scans <= 2, "the inner query should run once, got " + scans + " scans");
        assertEquals(List.of("60"), column("SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM i WHERE i.v > 12 OR i.k = o.k)"));
    }

    @Test
    @DisplayName("test gap: a two-level subquery that reads only the outermost column is memoized on that column")
    void twoLevelReadsOuterOuterOnly() throws SQLException {
        st.execute("CREATE TABLE z (x INT)");
        st.executeUpdate("INSERT INTO z (x) VALUES (1), (2)");
        long before = db.getFullScanCount();
        assertEquals(List.of("60"),
                column("SELECT COUNT(*) FROM o WHERE EXISTS (SELECT 1 FROM z WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k))"));
        long scans = db.getFullScanCount() - before;
        assertTrue(scans <= 1 + 4 * 3, "runs should follow the 4 distinct k values, got " + scans);
        assertEquals(List.of("0:2", "1:2", "2:0", "3:0", "4:2"),
                rows("SELECT id, (SELECT COUNT(*) FROM z WHERE EXISTS (SELECT 1 FROM i WHERE i.k = o.k)) FROM o WHERE id < 5 ORDER BY id"));
    }

    @Test
    @DisplayName("SM-5: a result past the statement memo row budget is recomputed instead of kept")
    void memoRowBudget() throws SQLException {
        st.execute("CREATE TABLE b (x INT)");
        st.execute("CREATE TABLE b2 (y INT)");
        st.execute("CREATE TABLE q (id INT PRIMARY KEY, k INT)");
        st.executeUpdate(series("b", "x", 400));
        st.executeUpdate(series("b2", "y", 300));
        st.executeUpdate("INSERT INTO q (id, k) VALUES (1, 0), (2, 0), (3, 0)");

        long before = db.getFullScanCount();
        assertEquals(List.of("3"), column("SELECT COUNT(*) FROM q WHERE q.k IN (SELECT b.x FROM b JOIN b2 ON b2.y < 1 WHERE b.x >= q.k)"));
        long small = db.getFullScanCount() - before;
        before = db.getFullScanCount();
        assertEquals(List.of("3"), column("SELECT COUNT(*) FROM q WHERE q.k IN (SELECT b.x FROM b JOIN b2 ON b2.y >= 0 WHERE b.x >= q.k)"));
        long large = db.getFullScanCount() - before;

        assertTrue(400 * 300 > ExprEvaluator.MAX_MEMO_ROWS);
        assertTrue(large >= small + 2, "120000-row results should run per outer row: small " + small + ", large " + large);
    }

    private static String series(String table, String column, int count) {
        StringBuilder sb = new StringBuilder("INSERT INTO " + table + " (" + column + ") VALUES ");
        for (int n = 0; n < count; n++) {
            sb.append(n == 0 ? "" : ", ").append('(').append(n).append(')');
        }
        return sb.toString();
    }

    private List<String> column(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1) + ":" + rs.getString(2));
            }
        }
        return out;
    }
}
