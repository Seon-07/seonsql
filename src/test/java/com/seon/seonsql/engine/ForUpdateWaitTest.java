package com.seon.seonsql.engine;

import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class ForUpdateWaitTest {
    private final String url = TestDb.uniqueMemUrl();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final List<Connection> connections = new ArrayList<>();
    private Statement holder;
    private Statement worker;
    private Statement probe;

    @BeforeEach
    void setUp() throws SQLException {
        System.setProperty("seonsql.lockTimeoutMs", "20000");
        holder = open();
        worker = open();
        probe = open();
        holder.execute("CREATE TABLE q (id INT PRIMARY KEY, prio INT, state VARCHAR(10))");
        holder.execute("CREATE TABLE d (q_id INT, note VARCHAR(10))");
        holder.executeUpdate("INSERT INTO q VALUES (1, 10, 'new'), (2, 50, 'new'), (3, 30, 'new'), (4, 40, 'done'), (5, 20, 'new')");
        holder.executeUpdate("INSERT INTO d VALUES (1, 'a'), (2, 'b')");
        holder.getConnection().commit();
    }

    @AfterEach
    void tearDown() throws SQLException {
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        for (Connection connection : connections) {
            connection.close();
        }
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("NOWAIT fails with 55P03 at once on a locked row, also in a join, and locks a free one")
    void noWait() throws SQLException {
        // given
        holder.executeUpdate("UPDATE q SET prio = 0 WHERE id = 2");
        long start = System.nanoTime();

        // when
        SQLException locked = assertThrows(SQLException.class, () -> ids(worker, "SELECT id FROM q WHERE id = 2 FOR UPDATE NOWAIT"));
        SQLException joined = assertThrows(SQLException.class,
                () -> ids(worker, "SELECT q.id FROM q JOIN d ON d.q_id = q.id FOR UPDATE NOWAIT"));
        List<Integer> free = ids(worker, "SELECT id FROM q WHERE id = 3 FOR UPDATE NOWAIT");

        // then
        assertEquals("55P03", locked.getSQLState());
        assertEquals("55P03", joined.getSQLState());
        assertEquals(List.of(3), free);
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) < 10, "waited for the lock");
        assertTrue(isLocked(3));
    }

    @Test
    @DisplayName("WAIT n gives up with 55P03 after n seconds, fractions included")
    void waitExpires() throws SQLException {
        // given
        holder.executeUpdate("UPDATE q SET prio = 0 WHERE id = 2");
        long start = System.nanoTime();

        // when
        SQLException locked = assertThrows(SQLException.class, () -> ids(worker, "SELECT id FROM q WHERE id = 2 FOR UPDATE WAIT 0.3"));

        // then
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals("55P03", locked.getSQLState());
        assertTrue(waitedMs >= 300 && waitedMs < 10_000, "waited " + waitedMs + " ms");
    }

    @Test
    @DisplayName("WAIT n checks WHERE again on the row the holder committed meanwhile")
    void waitSeesLatestVersion() throws Exception {
        // given
        holder.executeUpdate("UPDATE q SET state = 'done' WHERE id = 2");
        holder.executeUpdate("UPDATE q SET prio = 31 WHERE id = 3");
        Future<List<String>> waiting = startAndAwaitWaiting(
                "SELECT id || ':' || prio FROM q WHERE state = 'new' AND id IN (2, 3) ORDER BY id FOR UPDATE WAIT 15");

        // when
        holder.getConnection().commit();

        // then
        assertEquals(List.of("3:31"), waiting.get());
    }

    @Test
    @DisplayName("SKIP LOCKED leaves out rows that others hold and locks only the rows it returns")
    void skipLocked() throws SQLException {
        // given
        holder.executeUpdate("UPDATE q SET prio = 99 WHERE id = 2");

        // when
        List<Integer> first = ids(worker, "SELECT id FROM q WHERE state = 'new' ORDER BY prio DESC LIMIT 2 FOR UPDATE SKIP LOCKED");
        List<Integer> rest = ids(probe, "SELECT id FROM q ORDER BY id FOR UPDATE SKIP LOCKED");

        // then
        assertEquals(List.of(3, 5), first);
        assertEquals(List.of(1, 4), rest);
    }

    @Test
    @DisplayName("Workers that take the next row with SKIP LOCKED get every row exactly once")
    void skipLockedQueue() throws Exception {
        // given
        holder.executeUpdate("DELETE FROM q");
        holder.executeUpdate("INSERT INTO q VALUES " + IntStream.range(0, 200)
                .mapToObj(id -> "(" + id + ", " + id % 7 + ", 'new')").collect(Collectors.joining(", ")));
        holder.getConnection().commit();
        List<Future<List<Integer>>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            Statement own = open();
            workers.add(pool.submit(() -> {
                List<Integer> taken = new ArrayList<>();
                while (true) {
                    List<Integer> next = ids(own, "SELECT id FROM q WHERE state = 'new' ORDER BY prio, id LIMIT 1 FOR UPDATE SKIP LOCKED");
                    if (next.isEmpty()) {
                        return taken;
                    }
                    own.executeUpdate("UPDATE q SET state = 'done' WHERE id = " + next.get(0));
                    own.getConnection().commit();
                    taken.addAll(next);
                }
            }));
        }

        // when
        List<Integer> taken = new ArrayList<>();
        for (Future<List<Integer>> one : workers) {
            taken.addAll(one.get());
        }

        // then
        assertEquals(IntStream.range(0, 200).boxed().toList(), taken.stream().sorted().toList());
    }

    @Test
    @DisplayName("ORDER BY with LIMIT locks OFFSET + LIMIT rows in sort order and leaves the others free")
    void limitLocksOnlyItsRows() throws SQLException {
        // when
        List<Integer> page = ids(worker, "SELECT id FROM q ORDER BY prio DESC LIMIT 1 OFFSET 1 FOR UPDATE");
        List<Integer> none = ids(worker, "SELECT id FROM q ORDER BY prio LIMIT 0 FOR UPDATE");

        // then
        assertEquals(List.of(4), page);
        assertEquals(List.of(), none);
        assertTrue(isLocked(2));
        assertTrue(isLocked(4));
        for (int id : List.of(1, 3, 5)) {
            assertEquals(List.of(id), ids(probe, "SELECT id FROM q WHERE id = " + id + " FOR UPDATE NOWAIT"));
        }
    }

    @Test
    @DisplayName("LIMIT goes on to the next row when a waited-for row no longer matches")
    void limitRefillsAfterRecheck() throws Exception {
        // given
        holder.executeUpdate("UPDATE q SET state = 'done' WHERE id = 2");
        Future<List<String>> waiting = startAndAwaitWaiting(
                "SELECT id FROM q WHERE state = 'new' ORDER BY prio DESC LIMIT 1 FOR UPDATE");

        // when
        holder.getConnection().commit();

        // then
        assertEquals(List.of("3"), waiting.get());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "UPDATE q SET prio = 5 WHERE id = 2  | prio DESC LIMIT 1          | 4:40",
            "UPDATE q SET prio = 5 WHERE id = 2  | prio DESC LIMIT 2          | 4:40 3:30",
            "UPDATE q SET prio = 5 WHERE id = 2  | prio DESC LIMIT 1 OFFSET 1 | 3:30",
            "UPDATE q SET prio = 5 WHERE id = 2  | prio DESC LIMIT 9          | 4:40 3:30 5:20 1:10 2:5",
            "UPDATE q SET prio = 60 WHERE id = 2 | prio DESC LIMIT 2          | 2:60 4:40",
            "UPDATE q SET prio = 5 WHERE id = 2  | p DESC LIMIT 2             | 4:40 3:30",
            "UPDATE q SET prio = 5 WHERE id = 2  | 2 DESC LIMIT 2             | 4:40 3:30",
            "UPDATE q SET prio = 5 WHERE id = 2  | 100 - prio LIMIT 2         | 4:40 3:30",
            "UPDATE q SET prio = NULL WHERE id = 2 | prio DESC NULLS LAST LIMIT 2 | 4:40 3:30",
            "UPDATE q SET prio = 40 WHERE id = 2 | prio DESC LIMIT 1          | 2:40",
            "UPDATE q SET prio = 40 WHERE id = 2 | prio DESC LIMIT 3          | 2:40 4:40 3:30",
            "UPDATE q SET prio = 30 WHERE id = 2 | prio DESC LIMIT 2          | 4:40 2:30",
            "UPDATE q SET prio = 5 WHERE id IN (2, 4) | prio DESC LIMIT 1 OFFSET 1 | 5:20",
            "UPDATE q SET state = 'gone' WHERE id = 2 | prio DESC LIMIT 2     | 4:40 3:30",
            "DELETE FROM q WHERE id = 2          | prio DESC LIMIT 2          | 4:40 3:30"
    })
    @DisplayName("LIMIT returns the first rows by the values they have under the lock")
    void limitFollowsLatestValues(String change, String orderBy, String expected) throws Exception {
        // given
        holder.executeUpdate(change);
        Future<List<String>> waiting = startAndAwaitWaiting(
                "SELECT id || ':' || COALESCE(prio, 0), prio AS p FROM q WHERE state <> 'gone' ORDER BY " + orderBy + " FOR UPDATE");
        boolean isWaiting = !waiting.isDone();

        // when
        holder.getConnection().commit();

        // then
        assertEquals(List.of(expected.split(" ")), waiting.get());
        assertTrue(isWaiting);
    }

    @Test
    @DisplayName("Whichever rows change during the wait, a page holds the first rows by locked values, the others as read")
    void pagesUnderRandomChanges() throws Exception {
        // given
        Random random = new Random(14);
        int waited = 0;
        for (int round = 0; round < 150; round++) {
            holder.executeUpdate("DELETE FROM q");
            Map<Integer, Integer> read = new HashMap<>();
            Map<Integer, Integer> changed = new HashMap<>();
            for (int id = 0; id < 12; id++) {
                read.put(id, random.nextInt(8));
                holder.executeUpdate("INSERT INTO q VALUES (" + id + ", " + read.get(id) + ", 'new')");
            }
            holder.getConnection().commit();
            for (int i = 0; i < 4; i++) {
                int id = random.nextInt(12);
                changed.put(id, random.nextInt(8));
                holder.executeUpdate("UPDATE q SET prio = " + changed.get(id) + " WHERE id = " + id);
            }
            int offset = random.nextInt(4);
            int limit = 1 + random.nextInt(4);
            Comparator<Integer> order = Comparator.<Integer>comparingInt(id -> read.get(id)).thenComparingInt(id -> id);
            List<Integer> page = read.keySet().stream().sorted(order).limit(offset + limit).toList();
            while (page.stream().anyMatch(changed::containsKey)) {
                int next = page.stream().filter(changed::containsKey).findFirst().orElseThrow();
                read.put(next, changed.remove(next));
                page = read.keySet().stream().sorted(order).limit(offset + limit).toList();
            }

            // when
            Future<List<String>> waiting = startAndAwaitWaiting(
                    "SELECT id FROM q ORDER BY prio, id LIMIT " + limit + " OFFSET " + offset + " FOR UPDATE");
            waited += waiting.isDone() ? 0 : 1;
            holder.getConnection().commit();

            // then
            assertEquals(page.stream().skip(offset).map(String::valueOf).toList(), waiting.get(), "round " + round);
            worker.getConnection().commit();
        }
        assertTrue(waited > 75, waited + " rounds waited");
    }

    @Test
    @DisplayName("SKIP LOCKED sorts by an alias or a computed value and goes on past the locked rows")
    void skipLockedOrder() throws SQLException {
        // given
        holder.executeUpdate("UPDATE q SET prio = 5 WHERE id = 2");
        holder.executeUpdate("DELETE FROM q WHERE id = 3");
        for (String orderBy : List.of("prio DESC", "p DESC", "100 - prio")) {
            // when
            List<Integer> page = ids(worker, "SELECT id, prio AS p FROM q ORDER BY " + orderBy + " LIMIT 1 OFFSET 1 FOR UPDATE SKIP LOCKED");

            // then
            assertEquals(List.of(5), page, orderBy);
        }
        holder.getConnection().commit();
        worker.getConnection().commit();
        assertEquals(List.of(4, 5, 1, 2), ids(worker, "SELECT id FROM q ORDER BY prio DESC LIMIT 9 FOR UPDATE SKIP LOCKED"));
    }

    @Test
    @DisplayName("Without LIMIT every matching row is locked")
    void withoutLimitLocksAll() throws SQLException {
        // when
        ids(worker, "SELECT id FROM q WHERE state = 'new' ORDER BY prio FOR UPDATE");

        // then
        for (int id : List.of(1, 2, 3, 5)) {
            assertTrue(isLocked(id));
        }
        assertEquals(List.of(4), ids(probe, "SELECT id FROM q WHERE id = 4 FOR UPDATE NOWAIT"));
    }

    @Test
    @DisplayName("SKIP LOCKED with a join, an aggregate, GROUP BY or DISTINCT is refused with 0A000")
    void skipLockedUnsupported() {
        for (String sql : List.of(
                "SELECT q.id FROM q JOIN d ON d.q_id = q.id",
                "SELECT COUNT(*) FROM q",
                "SELECT prio FROM q GROUP BY prio",
                "SELECT DISTINCT prio FROM q")) {
            // when
            SQLException refused = assertThrows(SQLException.class, () -> worker.executeQuery(sql + " FOR UPDATE SKIP LOCKED"), sql);

            // then
            assertEquals("0A000", refused.getSQLState(), sql);
            assertInstanceOf(SQLFeatureNotSupportedException.class, refused);
        }
    }

    @Test
    @DisplayName("WAIT takes any number a literal may have and refuses others with 22003")
    void waitNumberRange() throws SQLException {
        // when
        SQLException refused = assertThrows(SQLException.class,
                () -> worker.executeQuery("SELECT id FROM q WHERE id = 1 FOR UPDATE WAIT 1e9999999999"));

        // then
        assertEquals("22003", refused.getSQLState());
        for (String seconds : List.of("0", "1e2147483647", "1e-2147483647", "99999999999999999999")) {
            assertEquals(List.of(1), ids(worker, "SELECT id FROM q WHERE id = 1 FOR UPDATE WAIT " + seconds), seconds);
        }
    }

    @Test
    @DisplayName("SKIP without LOCKED and WAIT without a number are syntax errors")
    void malformedWait() {
        for (String tail : List.of("SKIP", "WAIT", "WAIT soon")) {
            // when
            SQLException refused = assertThrows(SQLException.class, () -> worker.executeQuery("SELECT id FROM q FOR UPDATE " + tail), tail);

            // then
            assertEquals("42000", refused.getSQLState(), tail);
        }
    }

    private Statement open() throws SQLException {
        Connection connection = TestDb.connect(url);
        connection.setAutoCommit(false);
        connections.add(connection);
        return connection.createStatement();
    }

    private boolean isLocked(int id) throws SQLException {
        try {
            ids(probe, "SELECT id FROM q WHERE id = " + id + " FOR UPDATE NOWAIT");
            return false;
        } catch (SQLException e) {
            assertEquals("55P03", e.getSQLState());
            return true;
        } finally {
            probe.getConnection().rollback();
        }
    }

    /** Runs the query on another thread and returns once it waits for a row lock. */
    private Future<List<String>> startAndAwaitWaiting(String sql) throws InterruptedException {
        AtomicReference<Thread> runner = new AtomicReference<>();
        Future<List<String>> result = pool.submit(() -> {
            runner.set(Thread.currentThread());
            return strings(worker, sql);
        });
        while (!result.isDone() && (runner.get() == null || runner.get().getState() != Thread.State.TIMED_WAITING)) {
            Thread.sleep(2);
        }
        return result;
    }

    private static List<Integer> ids(Statement statement, String sql) throws SQLException {
        return strings(statement, sql).stream().map(Integer::valueOf).toList();
    }

    private static List<String> strings(Statement statement, String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                values.add(rs.getString(1));
            }
        }
        return values;
    }
}
