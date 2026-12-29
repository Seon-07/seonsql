package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class CompositeForeignKeyTest {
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
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("a key matches as a pair in the declared order of columns, and one NULL switches the check off")
    void matchSimple() throws SQLException {
        // given
        st.execute("CREATE TABLE p (a INT, b VARCHAR(10), PRIMARY KEY (a, b))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, y VARCHAR(20), x BIGINT, FOREIGN KEY (y, x) REFERENCES p (b, a))");
        st.execute("INSERT INTO p VALUES (1, 'one'), (2, 'two')");

        // when
        st.execute("INSERT INTO c VALUES (1, 'one', 1), (2, NULL, 9), (3, 'nine', NULL), (4, NULL, NULL)");

        // then
        assertState("23503", "INSERT INTO c VALUES (5, 'one', 2)");
        assertState("23503", "INSERT INTO c VALUES (5, 'two', 1)");
        assertState("23503", "UPDATE c SET x = 2 WHERE id = 1");
        assertState("23503", "UPDATE c SET y = 'one' WHERE id = 2");
        assertEquals(1, st.executeUpdate("UPDATE c SET x = 2, y = 'two' WHERE id = 1"));
        assertEquals(1, st.executeUpdate("UPDATE c SET x = 7, y = NULL WHERE id = 1"));
        assertEquals(1, st.executeUpdate("UPDATE c SET x = 1 WHERE id = 1"));
        assertEquals(2, st.executeUpdate("DELETE FROM p"));
        assertEquals(List.of("1|null|1", "2|null|9", "3|nine|null", "4|null|null"), rows("SELECT id, y, x FROM c ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "x", "y", "x, y", "y, x", "y, x, id", "x, id, y"})
    @DisplayName("every action finds exactly the children of the pair, with any index or none")
    void actions(String indexColumns) throws SQLException {
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
        st.execute("INSERT INTO p VALUES (0, 0), (1, 1), (1, 2), (2, 1), (2, 2)");
        String[] actions = {"CASCADE", "SET NULL", "SET DEFAULT", "RESTRICT", "NO ACTION"};
        String[] afterDelete = {"2|1|2 3|2|1 4|null|1", "1|null|null 2|1|2 3|2|1 4|null|1", "1|0|0 2|1|2 3|2|1 4|null|1"};
        String[] afterUpdate = {"1|5|1 2|1|2 3|2|1 4|null|1", afterDelete[1], afterDelete[2]};
        for (int i = 0; i < actions.length; i++) {
            for (String event : List.of("DELETE", "UPDATE")) {
                // given
                st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT DEFAULT 0, y INT DEFAULT 0, "
                        + "FOREIGN KEY (x, y) REFERENCES p ON " + event + " " + actions[i] + ")");
                if (!indexColumns.isEmpty()) {
                    st.execute("CREATE INDEX ix_c ON c (" + indexColumns + ")");
                }
                st.execute("INSERT INTO c VALUES (1, 1, 1), (2, 1, 2), (3, 2, 1), (4, NULL, 1)");
                String change = event.equals("DELETE") ? "DELETE FROM p WHERE a = 1 AND b = 1" : "UPDATE p SET a = 5 WHERE a = 1 AND b = 1";

                // when
                conn.setAutoCommit(false);
                if (i < 3) {
                    assertEquals(1, st.executeUpdate(change));
                } else {
                    assertState("23503", change);
                    assertEquals(1, st.executeUpdate("DELETE FROM p WHERE a = 2 AND b = 2"));
                }

                // then
                String expected = i >= 3 ? "1|1|1 2|1|2 3|2|1 4|null|1" : event.equals("DELETE") ? afterDelete[i] : afterUpdate[i];
                assertEquals(expected, String.join(" ", rows("SELECT id, x, y FROM c ORDER BY id")), actions[i] + " " + event);
                conn.rollback();
                conn.setAutoCommit(true);
                st.execute("DROP TABLE c");
            }
        }
    }

    @Test
    @DisplayName("the same random statements have the same effect on children with and without an index and leave no orphan")
    void sameWithAnyIndex() throws SQLException {
        // given
        String[] indexes = {null, "x, y", "y, x", "y, x, id"};
        for (int i = 0; i < indexes.length; i++) {
            st.execute("CREATE TABLE p" + i + " (a INT, b INT, v INT, PRIMARY KEY (a, b))");
            st.execute("CREATE TABLE c" + i + " (id INT PRIMARY KEY, x INT, y INT, "
                    + "FOREIGN KEY (y, x) REFERENCES p" + i + " (b, a) ON DELETE CASCADE ON UPDATE CASCADE)");
            st.execute("CREATE TABLE s" + i + " (id INT PRIMARY KEY, x INT, y INT, "
                    + "FOREIGN KEY (x, y) REFERENCES p" + i + " ON DELETE SET NULL)");
            if (indexes[i] != null) {
                st.execute("CREATE INDEX ixc" + i + " ON c" + i + " (" + indexes[i] + ")");
                st.execute("CREATE INDEX ixs" + i + " ON s" + i + " (" + indexes[i] + ")");
            }
        }
        Random random = new Random(5);
        for (int step = 0; step < 1_500; step++) {
            int a = random.nextInt(6);
            int b = random.nextInt(6);
            String x = random.nextInt(8) == 0 ? "NULL" : String.valueOf(random.nextInt(6));
            String child = random.nextBoolean() ? "c" : "s";
            String sql = switch (random.nextInt(9)) {
                case 0, 1 -> "INSERT INTO p# VALUES (" + a + ", " + b + ", 0)";
                case 2, 3, 4 -> "INSERT INTO " + child + "# VALUES (" + step + ", " + x + ", " + b + ")";
                case 5 -> "UPDATE " + child + "# SET x = " + x + " WHERE y = " + b;
                case 6 -> "UPDATE p# SET a = " + random.nextInt(6) + " WHERE a = " + a + " AND b = " + b;
                case 7 -> "DELETE FROM p# WHERE a = " + a + " AND b = " + b;
                default -> "UPDATE p# SET v = v + 1, a = a WHERE b = " + b;
            };

            // when
            List<String> results = new ArrayList<>();
            for (int i = 0; i < indexes.length; i++) {
                String outcome;
                try {
                    outcome = String.valueOf(st.executeUpdate(sql.replace("#", String.valueOf(i))));
                } catch (SQLException e) {
                    outcome = e.getSQLState();
                }
                results.add(outcome + rows("SELECT a, b, v FROM p" + i + " ORDER BY a, b") + rows("SELECT id, x, y FROM c" + i + " ORDER BY id")
                        + rows("SELECT id, x, y FROM s" + i + " ORDER BY id"));
            }

            // then
            assertEquals(1, Set.copyOf(results).size(), () -> sql + "\n" + String.join("\n", results));
            for (String table : List.of("c0", "s0")) {
                assertEquals(List.of(), rows("SELECT t.id FROM " + table + " t LEFT JOIN p0 ON t.x = p0.a AND t.y = p0.b "
                        + "WHERE t.x IS NOT NULL AND t.y IS NOT NULL AND p0.a IS NULL"), sql);
            }
        }
        assertTrue(rows("SELECT id FROM c0").size() + rows("SELECT id FROM s0").size() > 0);
    }

    @Test
    @DisplayName("a composite key to the table itself takes parents of the same statement and cascades through the tree")
    void selfReference() throws SQLException {
        // given
        st.execute("CREATE TABLE node (shop INT, no INT, up INT, PRIMARY KEY (shop, no), "
                + "CONSTRAINT fk_up FOREIGN KEY (shop, up) REFERENCES node ON DELETE CASCADE)");

        // when
        st.execute("INSERT INTO node VALUES (1, 3, 2), (1, 2, 1), (1, 1, NULL), (2, 1, 1), (2, 2, 1)");

        // then
        assertState("23503", "INSERT INTO node VALUES (2, 5, 3)");
        assertState("23503", "UPDATE node SET up = 3 WHERE shop = 2 AND no = 2");
        assertEquals(1, st.executeUpdate("DELETE FROM node WHERE shop = 1 AND no = 1"));
        assertEquals(List.of("2|1|1", "2|2|1"), rows("SELECT shop, no, up FROM node ORDER BY shop, no"));
        assertEquals(1, st.executeUpdate("UPDATE node SET no = 9, up = 9 WHERE shop = 2 AND no = 2"));
        assertEquals(1, st.executeUpdate("DELETE FROM node WHERE no = 1"));
        assertEquals(List.of("2|9|9"), rows("SELECT shop, no, up FROM node"));
    }

    @Test
    @DisplayName("ON UPDATE CASCADE reaches a row over two paths that share a column, and over several levels")
    void diamond() throws SQLException {
        // given
        st.execute("CREATE TABLE shop (id INT PRIMARY KEY)");
        for (String table : List.of("customer", "product")) {
            st.execute("CREATE TABLE " + table + " (shop INT, no INT, PRIMARY KEY (shop, no), "
                    + "FOREIGN KEY (shop) REFERENCES shop ON UPDATE CASCADE ON DELETE CASCADE)");
        }
        st.execute("CREATE TABLE ord (shop INT, no INT, cust INT, prod INT, PRIMARY KEY (no, shop), "
                + "FOREIGN KEY (shop, cust) REFERENCES customer ON UPDATE CASCADE ON DELETE CASCADE, "
                + "FOREIGN KEY (prod, shop) REFERENCES product (no, shop) ON UPDATE CASCADE ON DELETE CASCADE)");
        st.execute("CREATE TABLE line (id INT PRIMARY KEY, shop INT, ord INT, "
                + "FOREIGN KEY (ord, shop) REFERENCES ord ON UPDATE CASCADE ON DELETE CASCADE)");
        st.execute("INSERT INTO shop VALUES (1), (2)");
        st.execute("INSERT INTO customer VALUES (1, 10), (2, 10)");
        st.execute("INSERT INTO product VALUES (1, 20), (2, 20)");
        st.execute("INSERT INTO ord VALUES (1, 100, 10, 20), (2, 100, 10, 20)");
        st.execute("INSERT INTO line VALUES (1, 1, 100), (2, 1, 100), (3, 2, 100)");

        // when
        assertEquals(1, st.executeUpdate("UPDATE shop SET id = 7 WHERE id = 1"));

        // then
        assertEquals(List.of("2|100|10|20", "7|100|10|20"), rows("SELECT shop, no, cust, prod FROM ord ORDER BY shop"));
        assertEquals(List.of("1|7|100", "2|7|100", "3|2|100"), rows("SELECT id, shop, ord FROM line ORDER BY id"));
        assertState("23503", "UPDATE ord SET cust = 11 WHERE shop = 7");
        assertEquals(1, st.executeUpdate("DELETE FROM shop WHERE id = 7"));
        assertEquals(List.of("3|2|100"), rows("SELECT id, shop, ord FROM line"));
    }

    @Test
    @DisplayName("ADD CONSTRAINT checks the rows that exist, and columns and keys in use cannot be dropped")
    void alterTable() throws SQLException {
        // given
        st.execute("CREATE TABLE p (id INT PRIMARY KEY, a INT, b INT, CONSTRAINT uq_ab UNIQUE (a, b))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT, y INT, z INT)");
        st.execute("INSERT INTO p VALUES (1, 1, 2)");
        st.execute("INSERT INTO c VALUES (1, 2, 1, 0), (2, NULL, 5, 0), (3, 1, 2, 0)");
        String add = "ALTER TABLE c ADD CONSTRAINT fk_c FOREIGN KEY (x, y) REFERENCES p (b, a)";

        // when
        assertState("23503", add);
        st.execute("DELETE FROM c WHERE id = 3");
        st.execute(add);

        // then
        assertState("23503", "INSERT INTO c VALUES (3, 1, 2, 0)");
        assertState("2BP01", "ALTER TABLE c DROP COLUMN y");
        assertState("2BP01", "ALTER TABLE p DROP COLUMN b");
        assertState("2BP01", "ALTER TABLE p DROP CONSTRAINT uq_ab");
        st.execute("CREATE UNIQUE INDEX ux_ba ON p (b, a)");
        st.execute("ALTER TABLE p DROP CONSTRAINT uq_ab");
        assertState("2BP01", "DROP INDEX ux_ba");
        assertState("23503", "DELETE FROM p");
        st.execute("ALTER TABLE c DROP COLUMN z");
        assertState("23503", "INSERT INTO c VALUES (3, 1, 2)");
        st.execute("ALTER TABLE c DROP CONSTRAINT fk_c");
        st.execute("ALTER TABLE c DROP COLUMN y");
        st.execute("DROP INDEX ux_ba");
        assertEquals(1, st.executeUpdate("DELETE FROM p"));
    }

    @Test
    @DisplayName("checks follow every schema change, also one that is rolled back")
    void schemaChanges() throws SQLException {
        // given
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (x, y) REFERENCES p ON DELETE CASCADE)");
        st.execute("INSERT INTO c VALUES (1, 1, 1)");
        st.execute("DELETE FROM c");
        conn.setAutoCommit(false);
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (b, a))");
        assertState("23503", "INSERT INTO c VALUES (2, 1, 2)");
        st.execute("INSERT INTO p VALUES (2, 1)");
        st.execute("INSERT INTO c VALUES (2, 1, 2)");

        // when
        conn.rollback();

        // then
        st.execute("INSERT INTO c VALUES (3, 1, 1)");
        st.execute("DELETE FROM c");
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
        conn.commit();
        st.execute("INSERT INTO p VALUES (1, 2), (3, 4)");
        st.execute("INSERT INTO c VALUES (4, 1, 2), (5, 3, 4)");
        for (String change : List.of("CREATE INDEX ix ON c (y, x)", "DROP INDEX ix", "ALTER TABLE c ADD COLUMN z INT",
                "ALTER TABLE c DROP COLUMN z", "CREATE TABLE c2 (x INT, y INT, FOREIGN KEY (y, x) REFERENCES p (b, a))")) {
            st.execute(change);
            assertState("23503", "INSERT INTO c (id, x, y) VALUES (6, 1, 4)");
            assertEquals(1, st.executeUpdate("DELETE FROM p WHERE a = 1"), change);
            assertEquals(List.of("5"), rows("SELECT id FROM c"), change);
            st.execute("INSERT INTO p VALUES (1, 2)");
            st.execute("INSERT INTO c (id, x, y) VALUES (4, 1, 2)");
            conn.commit();
        }
        st.execute("INSERT INTO c2 VALUES (3, 4)");
        assertState("23503", "DELETE FROM p WHERE a = 3");
        st.execute("DROP TABLE c2");
        assertEquals(2, st.executeUpdate("DELETE FROM p"));
        assertEquals(List.of(), rows("SELECT id FROM c"));
        conn.commit();
        conn.setAutoCommit(true);
    }

    @Test
    @DisplayName("deleting a parent waits for an uncommitted child and fails, and a child waits for a deleted parent")
    void waitsForOtherTransaction() throws Exception {
        // given
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (y, x) REFERENCES p (b, a))");
        st.execute("INSERT INTO p VALUES (1, 1), (1, 2), (1, 3)");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection other = TestDb.connect(url); Statement otherSt = other.createStatement()) {
            conn.setAutoCommit(false);

            // when / then
            st.execute("INSERT INTO c VALUES (1, 1, 1)");
            Future<String> delete = pool.submit(state(otherSt, "DELETE FROM p WHERE a = 1 AND b = 1"));
            assertThrows(TimeoutException.class, () -> delete.get(200, TimeUnit.MILLISECONDS));
            conn.commit();
            assertEquals("23503", delete.get(10, TimeUnit.SECONDS));

            st.execute("DELETE FROM p WHERE a = 1 AND b = 2");
            Future<String> insert = pool.submit(state(otherSt, "INSERT INTO c VALUES (2, 1, 2)"));
            assertThrows(TimeoutException.class, () -> insert.get(200, TimeUnit.MILLISECONDS));
            conn.commit();
            assertEquals("23503", insert.get(10, TimeUnit.SECONDS));

            st.execute("DELETE FROM p WHERE a = 1 AND b = 3");
            Future<String> kept = pool.submit(state(otherSt, "INSERT INTO c VALUES (3, 1, 3)"));
            assertThrows(TimeoutException.class, () -> kept.get(200, TimeUnit.MILLISECONDS));
            conn.rollback();
            assertEquals("ok", kept.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
        assertEquals(List.of("1|1|1", "3|1|3"), rows("SELECT id, x, y FROM c ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "ON DELETE CASCADE", "ON DELETE SET NULL"})
    @DisplayName("parents deleted while other threads insert children leave no orphan")
    void noOrphansUnderLoad(String action) throws Exception {
        // given
        st.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
        st.execute("CREATE TABLE c (id INT PRIMARY KEY, x INT, y INT, FOREIGN KEY (x, y) REFERENCES p " + action + ")");
        st.execute("CREATE INDEX ix ON c (x, y)");
        ExecutorService pool = Executors.newFixedThreadPool(6);
        List<Future<Integer>> workers = new ArrayList<>();
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1_200);

        // when
        for (int worker = 0; worker < 6; worker++) {
            int seed = worker;
            workers.add(pool.submit(() -> {
                Random random = new Random(seed);
                int done = 0;
                try (Connection own = TestDb.connect(url); Statement statement = own.createStatement()) {
                    for (int i = 0; System.nanoTime() < end; i++) {
                        String key = random.nextInt(3) + ", " + random.nextInt(3);
                        String sql = switch (seed % 3) {
                            case 0 -> "INSERT INTO p VALUES (" + key + ")";
                            case 1 -> "DELETE FROM p WHERE (a, b) = (" + key + ")";
                            default -> "INSERT INTO c VALUES (" + (i * 6 + seed) + ", " + key + ")";
                        };
                        String result = state(statement, sql).call();
                        assertTrue(Set.of("ok", "23503", "23505", "40001", "40P01").contains(result), sql + ": " + result);
                        done += result.equals("ok") ? 1 : 0;
                    }
                }
                return done;
            }));
        }
        for (Future<Integer> worker : workers) {
            assertTrue(worker.get(60, TimeUnit.SECONDS) > 0);
        }
        pool.shutdown();

        // then
        assertEquals(List.of(), rows("SELECT c.id FROM c LEFT JOIN p ON c.x = p.a AND c.y = p.b WHERE c.x IS NOT NULL AND p.a IS NULL"));
    }

    @Test
    @DisplayName("a composite key works the same after the database is closed and opened again")
    void reopen(@TempDir Path dir) throws SQLException {
        // given
        String fileUrl = TestDb.fileUrl(dir, "fk");
        try (Connection first = TestDb.connect(fileUrl); Statement statement = first.createStatement()) {
            statement.execute("CREATE TABLE c (X INT, Y INT, FOREIGN KEY (y, x) REFERENCES p (B, A) ON DELETE CASCADE)");
            statement.execute("CREATE TABLE p (a INT, b INT, PRIMARY KEY (a, b))");
            statement.execute("INSERT INTO p VALUES (1, 2), (2, 1)");
            statement.execute("INSERT INTO c VALUES (1, 2), (2, 1)");
        }
        TestDb.closeDatabase(fileUrl);

        // when
        try (Connection second = TestDb.connect(fileUrl); Statement statement = second.createStatement()) {
            // then
            assertEquals("23503", assertThrows(SQLException.class, () -> statement.execute("INSERT INTO c VALUES (1, 1)")).getSQLState());
            assertEquals(1, statement.executeUpdate("DELETE FROM p WHERE a = 1"));
            try (ResultSet rs = statement.executeQuery("SELECT x, y FROM c")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
                assertTrue(!rs.next());
            }
        } finally {
            TestDb.closeDatabase(fileUrl);
        }
    }

    private static Callable<String> state(Statement statement, String sql) {
        return () -> {
            try {
                statement.executeUpdate(sql);
                return "ok";
            } catch (SQLException e) {
                return e.getSQLState();
            }
        };
    }

    private void assertState(String expected, String sql) {
        SQLException e = assertThrows(SQLException.class, () -> st.executeUpdate(sql), sql);
        assertEquals(expected, e.getSQLState(), sql + " -> " + e.getMessage());
    }

    private List<String> rows(String sql) throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement query = conn.createStatement(); ResultSet rs = query.executeQuery(sql)) {
            while (rs.next()) {
                List<String> row = new ArrayList<>();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++) {
                    row.add(rs.getString(i));
                }
                result.add(String.join("|", row));
            }
        }
        return result;
    }
}
