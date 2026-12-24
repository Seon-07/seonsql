package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class JoinConditionTest {
    private final String url = TestDb.uniqueMemUrl();
    private Connection connection;
    private Statement statement;

    @BeforeEach
    void setUp() throws SQLException {
        connection = TestDb.connect(url);
        statement = connection.createStatement();
    }

    @AfterEach
    void tearDown() throws SQLException {
        System.clearProperty("seonsql.maxJoinMb");
        connection.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("An = condition that is only in WHERE reads the joined table through its index")
    void whereEqualityUsesIndex() throws SQLException {
        // given
        createParentAndChild();
        statement.execute("CREATE INDEX child_p ON child (p_id)");
        SeonDatabase db = connection.unwrap(SeonConnection.class).getDatabase();
        for (String from : List.of("parent p, child c", "parent p CROSS JOIN child c", "parent p JOIN child c ON c.v >= 0")) {
            long hits = db.getIndexHitCount();

            // when
            List<String> rows = rows("SELECT p.id, c.id FROM " + from + " WHERE p.id = c.p_id AND c.id < 3");

            // then
            assertEquals(List.of("0|0", "1|1", "2|2"), rows, from);
            assertTrue(db.getIndexHitCount() > hits, from);
        }
    }

    @Test
    @DisplayName("Conditions in WHERE do not lead a join away from the index that finds the fewest rows")
    void whereKeepsSelectiveIndex() throws SQLException {
        // given
        statement.execute("CREATE TABLE a (id INT PRIMARY KEY, kind INT, flag INT)");
        statement.execute("CREATE TABLE b (id INT PRIMARY KEY, a_id INT, kind INT, flag INT)");
        statement.execute("INSERT INTO a VALUES (1, 1, 1), (2, 0, 0), (3, 1, 1)");
        statement.execute("INSERT INTO b VALUES " + IntStream.range(0, 1_000)
                .mapToObj(id -> "(" + id + ", " + id + ", " + id % 2 + ", " + id % 2 + ")").collect(Collectors.joining(", ")));
        SeonDatabase db = connection.unwrap(SeonConnection.class).getDatabase();
        for (String columns : List.of("kind", "kind, flag")) {
            statement.execute("CREATE INDEX b_wide ON b (" + columns + ")");
            statement.execute("CREATE INDEX b_a ON b (a_id)");
            for (String from : List.of("a JOIN b ON b.a_id = a.id WHERE ", "a, b WHERE b.a_id = a.id AND ")) {
                long hits = db.getIndexHitCount();

                // when
                List<String> rows = rows("SELECT a.id, b.id FROM " + from + "b.kind = a.kind AND b.flag = a.flag");

                // then
                assertEquals(List.of("1|1", "2|2", "3|3"), rows, columns + ": " + from);
                assertEquals(hits + 1, db.getIndexHitCount(), columns + ": " + from);
            }
            statement.execute("DROP INDEX b_wide");
            statement.execute("DROP INDEX b_a");
        }
    }

    @Test
    @DisplayName("Past the join limit only that statement fails with 53200, and the message names the setting")
    void joinLimit() throws SQLException {
        // given
        createParentAndChild();
        statement.execute("CREATE TABLE seen (id INT)");
        connection.setAutoCommit(false);
        statement.executeUpdate("INSERT INTO seen VALUES (1)");
        System.setProperty("seonsql.maxJoinMb", "1");
        for (String sql : List.of(
                "SELECT COUNT(*) FROM child a, child b",
                "SELECT COUNT(*) FROM child a JOIN child b ON a.v = b.v",
                "SELECT COUNT(*) FROM child a LEFT JOIN child b ON a.v + b.v >= 0",
                "SELECT COUNT(*) FROM child a RIGHT JOIN child b ON a.v + b.v >= 0 WHERE a.id = 1")) {
            // when
            SQLException refused = assertThrows(SQLException.class, () -> statement.executeQuery(sql), sql);

            // then
            assertEquals("53200", refused.getSQLState(), sql);
            assertTrue(refused.getMessage().contains("1 MB") && refused.getMessage().contains("seonsql.maxJoinMb"), refused.getMessage());
        }
        assertEquals(List.of("1"), rows("SELECT id FROM seen"));
    }

    @Test
    @DisplayName("A join keeps only rows WHERE lets through, and EXISTS stops at the first of them")
    void onlyMatchesAreKept() throws SQLException {
        // given
        createParentAndChild();
        System.setProperty("seonsql.maxJoinMb", "1");

        // when
        List<String> equal = rows("SELECT COUNT(*) FROM child a, child b WHERE a.id = b.id");
        List<String> computed = rows("SELECT COUNT(*) FROM child a, child b WHERE a.id + b.id = 5");
        List<String> chained = rows("SELECT COUNT(*) FROM child a, child b, child c WHERE a.id = c.id AND a.id + b.id = 10 AND a.id = b.id");
        List<String> unmatched = rows("SELECT COUNT(*) FROM child a LEFT JOIN child b ON a.id + b.id >= 0 WHERE b.id IS NULL");
        List<String> exists = rows("SELECT p.id FROM parent p WHERE EXISTS (SELECT 1 FROM child a, child b) ORDER BY p.id LIMIT 1");

        // then
        assertEquals(List.of("1000"), equal);
        assertEquals(List.of("6"), computed);
        assertEquals(List.of("1"), chained);
        assertEquals(List.of("0"), unmatched);
        assertEquals(List.of("0"), exists);
    }

    @Test
    @DisplayName("WHERE on the joined side of a LEFT JOIN is applied after the NULL row is filled in")
    void leftJoinFiltersAfterNullRow() throws SQLException {
        // given
        statement.execute("CREATE TABLE l (id INT)");
        statement.execute("CREATE TABLE r (l_id INT, v INT)");
        statement.execute("INSERT INTO l VALUES (1), (2), (3)");
        statement.execute("INSERT INTO r VALUES (1, 5), (2, 6), (2, 7)");

        // when
        List<String> missing = rows("SELECT l.id FROM l LEFT JOIN r ON r.l_id = l.id WHERE r.v IS NULL");
        List<String> filtered = rows("SELECT l.id, r.v FROM l LEFT JOIN r ON r.l_id = l.id WHERE r.v = 6");
        List<String> either = rows("SELECT l.id, r.v FROM l LEFT JOIN r ON r.l_id = l.id WHERE r.v = 6 OR r.v IS NULL");

        // then
        assertEquals(List.of("3"), missing);
        assertEquals(List.of("2|6"), filtered);
        assertEquals(List.of("2|6", "3|null"), either);
    }

    @Test
    @DisplayName("Random joins return the same rows in the same order as with FOR UPDATE, which applies WHERE last")
    void sameRowsAsWhereAppliedLast() throws SQLException {
        // given
        Random random = new Random(20261224);
        for (String table : List.of("x", "y", "z")) {
            statement.execute("CREATE TABLE " + table + " (id INT PRIMARY KEY, k INT, s VARCHAR(5))");
            statement.execute("INSERT INTO " + table + " VALUES " + IntStream.range(0, table.equals("y") ? 60 : 15)
                    .mapToObj(id -> "(" + id + ", " + (random.nextInt(5) == 0 ? "NULL" : random.nextInt(6)) + ", '"
                            + (char) ('a' + random.nextInt(3)) + "')").collect(Collectors.joining(", ")));
        }
        statement.execute("CREATE INDEX y_k ON y (k)");
        int found = 0;
        for (int i = 0; i < 600; i++) {
            String from = "x" + join(random, "y", "x") + join(random, "z", random.nextBoolean() ? "x" : "y");
            String where = IntStream.range(0, 1 + random.nextInt(4)).mapToObj(n -> {
                String left = List.of("x", "y", "z").get(random.nextInt(3));
                return condition(random, left, List.of("x", "y", "z").get(random.nextInt(3)));
            }).collect(Collectors.joining(" AND "));
            String sql = "SELECT x.id, y.id, z.id FROM " + from + " WHERE " + where;
            String exists = "SELECT o.id FROM x o WHERE EXISTS (SELECT 1 FROM " + from + " WHERE " + where + " AND y.k = o.k";

            // when
            List<String> rows = rows(sql);

            // then
            assertEquals(rows(sql + " FOR UPDATE"), rows, sql);
            assertEquals(rows(exists + " FOR UPDATE)"), rows(exists + ")"), exists);
            found += rows.isEmpty() ? 0 : 1;
        }
        assertTrue(found > 200, found + " queries returned rows");
    }

    private void createParentAndChild() throws SQLException {
        statement.execute("CREATE TABLE parent (id INT PRIMARY KEY)");
        statement.execute("CREATE TABLE child (id INT PRIMARY KEY, p_id INT, v INT)");
        statement.execute("INSERT INTO parent VALUES " + IntStream.range(0, 10)
                .mapToObj(id -> "(" + id + ")").collect(Collectors.joining(", ")));
        statement.execute("INSERT INTO child VALUES " + IntStream.range(0, 1_000)
                .mapToObj(id -> "(" + id + ", " + id + ", 0)").collect(Collectors.joining(", ")));
    }

    private static String join(Random random, String table, String earlier) {
        return switch (random.nextInt(5)) {
            case 0 -> ", " + table;
            case 1 -> " CROSS JOIN " + table;
            case 2, 3 -> " LEFT JOIN " + table + " ON " + condition(random, table, earlier);
            default -> " JOIN " + table + " ON " + condition(random, table, earlier);
        };
    }

    private static String condition(Random random, String a, String b) {
        return switch (random.nextInt(12)) {
            case 0, 1, 2 -> a + ".k = " + b + ".k";
            case 3 -> a + ".s = " + b + ".s";
            case 4 -> a + ".k < " + b + ".k";
            case 5 -> a + ".k IS NULL";
            case 6 -> a + ".id = " + random.nextInt(15);
            case 7 -> a + ".k + " + b + ".k = 4";
            case 8 -> "(" + a + ".k = 1 OR " + b + ".k IS NULL)";
            case 9 -> "NOT (" + a + ".k = " + b + ".k)";
            case 10 -> "EXISTS (SELECT 1 FROM x i WHERE i.k = " + a + ".k)";
            default -> "k IN (1, 2, 3)";
        };
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int c = 1; c <= rs.getMetaData().getColumnCount(); c++) {
                    row.add(rs.getString(c));
                }
                rows.add(String.join("|", row.stream().map(String::valueOf).toList()));
            }
        }
        return rows;
    }
}
