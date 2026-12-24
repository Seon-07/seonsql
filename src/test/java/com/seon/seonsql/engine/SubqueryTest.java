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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * a: (1,'x',100,1) (2,'y',0,5) (3,'z',7,0) (5,'w',7,1)  columns id, name, v, n
 * b: (10,1,0,'x') (11,2,100,'q') (12,1,7,'x') (13,5,7,'w')  columns id, a_id, v, tag
 */
class SubqueryTest {
    private String url;
    private Connection conn;
    private Statement st;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        st = conn.createStatement();
        st.execute("CREATE TABLE a (id INT PRIMARY KEY, name VARCHAR(10), v INT, n INT)");
        st.execute("CREATE TABLE b (id INT PRIMARY KEY, a_id INT, v INT, tag VARCHAR(10))");
        st.executeUpdate("INSERT INTO a (id, name, v, n) VALUES (1, 'x', 100, 1), (2, 'y', 0, 5), (3, 'z', 7, 0), (5, 'w', 7, 1)");
        st.executeUpdate("INSERT INTO b (id, a_id, v, tag) VALUES (10, 1, 0, 'x'), (11, 2, 100, 'q'), (12, 1, 7, 'x'), (13, 5, 7, 'w')");
    }

    @AfterEach
    void tearDown() throws SQLException {
        st.close();
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("Hibernate-style correlated EXISTS / NOT EXISTS with table aliases")
    void correlatedExists() throws SQLException {
        assertEquals(List.of("1", "2", "5"),
                column("select a1_0.id from a a1_0 where exists(select 1 from b b1_0 where b1_0.a_id=a1_0.id) order by a1_0.id"));
        assertEquals(List.of("3"),
                column("select a1_0.id from a a1_0 where not exists(select 1 from b b1_0 where b1_0.a_id=a1_0.id) order by a1_0.id"));
    }

    @Test
    @DisplayName("correlated scalar COUNT in the select list and in ORDER BY")
    void correlatedScalarCount() throws SQLException {
        assertEquals(List.of("1:2", "2:1", "3:0", "5:1"),
                rows("select a1_0.id, (select count(1) from b b1_0 where b1_0.a_id=a1_0.id) from a a1_0 order by a1_0.id"));
        assertEquals(List.of("1", "2", "5", "3"),
                column("SELECT a.id FROM a ORDER BY (SELECT COUNT(*) FROM b WHERE b.a_id = a.id) DESC, a.id"));
    }

    @Test
    @DisplayName("correlated IN compares against the rows of the current outer row only")
    void correlatedIn() throws SQLException {
        assertEquals(List.of("5"), column("SELECT a.id FROM a WHERE a.v IN (SELECT b.v FROM b WHERE b.a_id = a.id) ORDER BY a.id"));
        assertEquals(List.of("1", "2", "3"),
                column("SELECT a.id FROM a WHERE a.v NOT IN (SELECT b.v FROM b WHERE b.a_id = a.id) ORDER BY a.id"));
    }

    @Test
    @DisplayName("two-level nesting: the innermost query reads both the middle and the outermost row")
    void twoLevelCorrelation() throws SQLException {
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, b_id INT, tag VARCHAR(10))");
        st.executeUpdate("INSERT INTO c (id, b_id, tag) VALUES (100, 10, 'x'), (101, 11, 'nope'), (102, 13, 'w')");
        assertEquals(List.of("1", "5"), column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.a_id = a.id"
                + " AND EXISTS (SELECT 1 FROM c WHERE c.b_id = b.id AND c.tag = a.name)) ORDER BY a.id"));
    }

    @Test
    @DisplayName("an unqualified name resolves to the inner table first, then to the outer one")
    void innerScopeShadowsOuter() throws SQLException {
        assertEquals(List.of("2"), column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.a_id = a.id AND v = 100) ORDER BY a.id"));
        assertEquals(List.of("1:2", "2:0", "3:0", "5:1"),
                rows("SELECT a.id, (SELECT COUNT(*) FROM b WHERE b.tag = name) FROM a ORDER BY a.id"));
    }

    @Test
    @DisplayName("an outer predicate on a column named like the inner index column does not probe the inner index")
    void outerQualifierDoesNotProbeInnerIndex() throws SQLException {
        assertEquals(List.of("5"), column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b WHERE a.id = 5) ORDER BY a.id"));
        assertEquals(List.of("5"), column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.id = 12 AND a.id = 5)"));
    }

    @Test
    @DisplayName("an outer column is a probe constant for the inner primary key")
    void outerColumnProbesInnerIndex() throws SQLException {
        st.execute("CREATE TABLE r (id INT PRIMARY KEY, bid INT)");
        st.executeUpdate("INSERT INTO r (id, bid) VALUES (1, 10), (2, 99), (3, NULL), (4, 13)");
        assertEquals(List.of("1:1", "2:null", "3:null", "4:5"),
                rows("SELECT r.id, (SELECT MAX(b.a_id) FROM b WHERE b.id = r.bid) FROM r ORDER BY r.id"));
        assertEquals(List.of("1", "4"), column("SELECT r.id FROM r WHERE EXISTS (SELECT 1 FROM b WHERE b.id IN (r.bid, 0)) ORDER BY r.id"));
        assertEquals(List.of("1", "4"),
                column("SELECT r.id FROM r WHERE EXISTS (SELECT 1 FROM b WHERE b.id BETWEEN r.bid AND r.bid) ORDER BY r.id"));
    }

    @Test
    @DisplayName("outer columns inside an inner JOIN condition, the inner select list and an empty-group HAVING")
    void outerColumnsInJoinProjectionAndHaving() throws SQLException {
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, b_id INT, tag VARCHAR(10))");
        st.executeUpdate("INSERT INTO c (id, b_id, tag) VALUES (100, 10, 'x'), (101, 11, 'nope'), (102, 13, 'w')");
        assertEquals(List.of("1", "5"), column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b JOIN c ON c.tag = a.name AND c.b_id = b.id"
                + " WHERE b.a_id = a.id) ORDER BY a.id"));
        assertEquals(List.of("1:x:x", "2:y:y", "3:z:null", "5:w:w"),
                rows("SELECT a.id, (SELECT a.name), (SELECT a.name FROM b WHERE b.a_id = a.id FETCH FIRST ROW ONLY) FROM a ORDER BY a.id"));
        assertEquals(List.of("1", "2", "5"),
                column("SELECT a.id FROM a WHERE EXISTS (SELECT 1 FROM b WHERE b.a_id = a.id AND b.v > 50 HAVING COUNT(*) < a.n) ORDER BY a.id"));
    }

    @Test
    @DisplayName("an uncorrelated subquery in UPDATE SET is evaluated once against the statement-start state")
    void uncorrelatedSubqueryInUpdateIsEvaluatedOnce() throws SQLException {
        st.execute("CREATE TABLE u (id INT PRIMARY KEY, x INT)");
        st.executeUpdate("INSERT INTO u (id, x) VALUES (1, 1), (2, 2), (3, 3)");
        assertEquals(3, st.executeUpdate("UPDATE u SET x = (SELECT MAX(x) FROM u) + 1"));
        assertEquals(List.of("1:4", "2:4", "3:4"), rows("SELECT id, x FROM u ORDER BY id"));
    }

    @Test
    @DisplayName("an uncorrelated subquery in DELETE WHERE does not move as rows are deleted")
    void uncorrelatedSubqueryInDeleteIsEvaluatedOnce() throws SQLException {
        st.execute("CREATE TABLE d (id INT PRIMARY KEY, x INT)");
        st.executeUpdate("INSERT INTO d (id, x) VALUES (1, 5), (2, 5), (3, 4), (4, 3)");
        assertEquals(2, st.executeUpdate("DELETE FROM d WHERE x = (SELECT MAX(x) FROM d)"));
        assertEquals(List.of("3:4", "4:3"), rows("SELECT id, x FROM d ORDER BY id"));
    }

    @Test
    @DisplayName("a correlated UPDATE subquery is re-evaluated for every row")
    void correlatedSubqueryInUpdate() throws SQLException {
        assertEquals(4, st.executeUpdate("UPDATE a SET n = (SELECT COUNT(*) FROM b WHERE b.a_id = a.id)"));
        assertEquals(List.of("1:2", "2:1", "3:0", "5:1"), rows("SELECT id, n FROM a ORDER BY id"));
    }

    @Test
    @DisplayName("a subquery calling NEXT VALUE FOR, directly or in a nested subquery, is never reused")
    void nextValueSubqueryIsNotCached() throws SQLException {
        st.execute("CREATE SEQUENCE s");
        List<String> direct = rows("SELECT a.id, (SELECT NEXT VALUE FOR s) FROM a");
        List<String> nested = rows("SELECT a.id, (SELECT (SELECT NEXT VALUE FOR s) + 0) FROM a");
        assertEquals(4, secondColumnDistinct(direct), direct.toString());
        assertEquals(4, secondColumnDistinct(nested), nested.toString());
    }

    private static int secondColumnDistinct(List<String> rows) {
        HashSet<String> values = new HashSet<>();
        for (String row : rows) {
            values.add(row.split(":")[1]);
        }
        return values.size();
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
