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
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A constant on one side of "a.x = b.y" narrows the table on the other side. */
@Timeout(120)
class ImpliedConditionsTest {
    private final String url = TestDb.uniqueMemUrl();
    private Connection connection;
    private Statement statement;
    private SeonDatabase db;

    @BeforeEach
    void setUp() throws SQLException {
        connection = TestDb.connect(url);
        statement = connection.createStatement();
        db = connection.unwrap(SeonConnection.class).getDatabase();
        statement.execute("CREATE TABLE team (id BIGINT PRIMARY KEY, name VARCHAR(20))");
        statement.execute("CREATE TABLE mem (id BIGINT PRIMARY KEY, team_id INT, team_text VARCHAR(20), age INT)");
        statement.execute("CREATE TABLE item (id BIGINT PRIMARY KEY, team_id DECIMAL(10, 2), qty INT)");
        statement.execute("CREATE INDEX mem_team ON mem (team_id)");
        statement.execute("CREATE INDEX mem_text ON mem (team_text)");
        statement.execute("CREATE INDEX item_team ON item (team_id)");
        statement.execute("INSERT INTO team VALUES " + values(20, i -> i + ", 'team" + i + "'"));
        statement.execute("INSERT INTO mem VALUES " + values(1_000, i -> i + ", " + (i % 90 == 0 ? "NULL" : i % 25) + ", '" + i % 25 + "', " + i % 10));
        statement.execute("INSERT INTO item VALUES " + values(1_000, i -> i + ", " + i % 25 + ", " + i % 10));
    }

    @AfterEach
    void tearDown() throws SQLException {
        connection.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("A constant on the joined table is used for the first one, through ON, WHERE and a chain of joins")
    void narrowsFirstTable() throws SQLException {
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id WHERE t.id = 3");
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id WHERE t.id IN (3, 5, NULL)");
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id AND t.id = 3");
        assertIndexed("mem_team", "mem m, team t WHERE m.team_id = t.id AND 3 = t.id");
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id JOIN item i ON i.team_id = t.id WHERE i.team_id = 3 AND i.qty < 5");
        assertIndexed("mem_team", "mem m LEFT JOIN item i ON i.id = m.id JOIN team t ON t.id = m.team_id WHERE t.id = 3");
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id WHERE t.id = NULL");
        assertIndexed("mem_team", "mem m JOIN team t ON t.id = m.team_id WHERE m.age <> 4 AND t.id = 3 AND 10 / (m.age - 4) > 0");
    }

    @Test
    @DisplayName("Rows keep the order of the index that WHERE on the first table uses")
    void keepsOrder() throws SQLException {
        String from = "mem m JOIN team t ON t.id = m.team_id WHERE t.id = 3";
        for (String own : List.of("", " AND m.id > 400", " AND m.id IN (978, 28, 3)", " AND m.team_text = '3'")) {
            assertEquals(rows("SELECT m.id, t.name FROM " + from.replace("t.id = 3", "t.name = 'team3'") + own),
                    rows("SELECT m.id, t.name FROM " + from + own), own);
        }
    }

    @Test
    @DisplayName("A joined table that would be read as a whole is read by its constant")
    void narrowsJoinedTable() throws SQLException {
        // given
        String sql = "SELECT t.name, m.id FROM team t JOIN mem m ON m.team_id = t.id WHERE m.id = 28";
        String left = "SELECT t.id, m.id FROM team t LEFT JOIN mem m ON m.team_id = t.id AND m.id = 28 WHERE t.id < 5";

        // when
        long hits = db.getIndexHitCount();
        List<String> rows = rows(sql);

        // then
        assertEquals(List.of("team3|28"), rows);
        assertEquals(1, db.getIndexHitCount() - hits);
        assertEquals(List.of("0|null", "1|null", "2|null", "3|28", "4|null"), rows(left));
    }

    @Test
    @DisplayName("An outer join gives its NULL rows as before")
    void outerJoins() throws SQLException {
        assertEquals(List.of("90|null"), rows("SELECT m.id, t.id FROM mem m LEFT JOIN team t ON t.id = m.team_id AND t.id = 3 WHERE m.id = 90"));
        assertEquals(960L + "", rows("SELECT COUNT(*) FROM mem m LEFT JOIN team t ON t.id = m.team_id AND t.id = 3 WHERE t.id IS NULL").get(0));
        assertEquals(List.of("40"), rows("SELECT COUNT(*) FROM mem m LEFT JOIN team t ON t.id = m.team_id WHERE t.id = 3"));
        assertEquals(List.of("40"), rows("SELECT COUNT(*) FROM team t RIGHT JOIN mem m ON t.id = m.team_id WHERE t.id = 3"));
        assertEquals(List.of("19"), rows("SELECT COUNT(*) FROM team t LEFT JOIN mem m ON m.team_id = t.id AND t.id = 3 WHERE m.id IS NULL"));
        assertEquals("FULL_TABLE_SCAN null", explain("mem m LEFT JOIN team t ON t.id = m.team_id WHERE t.id = 3"));
    }

    @Test
    @DisplayName("Columns of different types are left alone, and an ON that might fail sees every row")
    void leavesOthersAlone() throws SQLException {
        assertEquals("FULL_TABLE_SCAN null", explain("mem m JOIN team t ON t.id = m.team_text WHERE t.id = 3"));
        assertEquals(List.of("40"), rows("SELECT COUNT(*) FROM mem m JOIN team t ON t.id = m.team_text WHERE t.id = 3"));
        for (String from : List.of("mem m JOIN team t ON 10 / (m.age - 4) > 0 AND t.id = m.team_id WHERE t.id = 3",
                "mem m JOIN item i ON i.id = m.id AND 10 / (m.age - 4) > 0 JOIN team t ON t.id = m.team_id WHERE t.id = 3")) {
            assertEquals("FULL_TABLE_SCAN null", explain(from));
            SQLException e = assertThrows(SQLException.class, () -> rows("SELECT m.id FROM " + from));
            assertEquals("22012", e.getSQLState());
        }
    }

    @Test
    @DisplayName("Aliases used for the same table twice and columns of an enclosing query stay apart")
    void names() throws SQLException {
        assertIndexed("mem_team", "mem a JOIN mem b ON b.team_id = a.team_id AND b.id = a.id WHERE b.team_id = 3");
        assertEquals(List.of("3", "4"), rows("SELECT t.id FROM team t WHERE t.id IN (3, 4, 100) AND EXISTS "
                + "(SELECT 1 FROM mem m JOIN item i ON i.team_id = m.team_id WHERE i.team_id = t.id) ORDER BY t.id"));
    }

    @Test
    @DisplayName("A constant is found where only an enclosing query or the ON of a LEFT JOIN has one")
    void constantsOfOtherPlaces() throws SQLException {
        // given
        String outer = "SELECT t.id FROM team t WHERE t.id = 3 AND EXISTS (SELECT 1 FROM mem m JOIN item i ON i.team_id = m.team_id "
                + "WHERE i.team_id = t.id)";
        String left = "SELECT COUNT(m.id) FROM team t LEFT JOIN mem m ON m.age = t.id AND m.team_id = 3";
        long scans = db.getFullScanCount();

        // when, then
        assertEquals(List.of("3"), rows(outer));
        assertEquals(0, db.getFullScanCount() - scans);
        assertEquals(List.of("40"), rows(left));
        assertEquals(1, db.getFullScanCount() - scans, "only team is read as a whole");
    }

    private void assertIndexed(String index, String from) throws SQLException {
        assertEquals("INDEX_SCAN " + index, explain(from), from);
        String first = from.substring(from.indexOf(' ') + 1, from.indexOf(' ') + 2);
        // FOR UPDATE locks rows of every table, so it reads them all and takes none of the new paths
        List<String> expected = rows("SELECT " + first + ".id FROM " + from + " FOR UPDATE");
        List<String> actual = rows("SELECT " + first + ".id FROM " + from);
        if (from.contains("IN (")) {
            assertEquals(expected.stream().sorted().toList(), actual.stream().sorted().toList(), from);
        } else {
            assertEquals(expected, actual, from);
        }
    }

    private String explain(String from) {
        var plan = QueryExplainer.explain(db, "SELECT * FROM " + from, false);
        return plan.get("accessType") + " " + plan.get("indexName");
    }

    private static String values(int count, java.util.function.IntFunction<String> row) {
        return IntStream.range(0, count).mapToObj(i -> "(" + row.apply(i) + ")").collect(Collectors.joining(", "));
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                List<String> cells = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    cells.add(String.valueOf(rs.getString(i)));
                }
                rows.add(String.join("|", cells));
            }
        }
        return rows;
    }
}
