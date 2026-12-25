package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.sql.SqlParser;
import com.seon.seonsql.storage.HeapCursor;
import com.seon.seonsql.storage.PageBounds;
import com.seon.seonsql.storage.PageBounds.Answer;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Connection;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pages that a condition cannot match are left out without a change of any result. */
class PageSkipTest {
    private static final int ROWS = 600;
    private static final String PAD = "p".repeat(100);

    private final SeonDatabase db = new SeonDatabase("page-skip", null, 2000);

    @AfterEach
    void tearDown() {
        db.close();
    }

    private void create() {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, m DECIMAL(10,2), d DATE, w DECIMAL, v VARCHAR(9000))");
        for (int id = 0; id < ROWS; id += 50) {
            List<String> values = new ArrayList<>();
            for (int i = id; i < id + 50; i++) {
                values.add("(" + i + ", " + i + ", " + i + ".25, '" + LocalDate.EPOCH.plusDays(i) + "', " + i + ", '" + PAD + "')");
            }
            autocommit(db, "INSERT INTO t VALUES " + String.join(", ", values));
        }
    }

    private List<Integer> pages() {
        return db.getCatalog().getTable("t").getPageIds();
    }

    private PageBounds.Column box(int column) {
        return db.getTableHeap("t").getBounds().of(column, pages().size());
    }

    private long excluded(int column, long from, long to) {
        PageBounds.Column box = box(column);
        return box == null ? 0 : pages().stream().filter(pageId -> box.look(pageId, from, to, false) == Answer.EXCLUDED).count();
    }

    /** A box that says a page holds only the number 1000000. */
    private void lie(int column, int pageId) {
        PageBounds.Column box = box(column);
        long ticket = db.getTableHeap("t").newCursor(new RowReader(db.getCatalog().getTable("t").getColumns()))
                .loadPage(pageId, box);
        box.fill(pageId, ticket, 1_000_000, 1_000_000, true);
    }

    private MatchReader reader(Transaction tx, String where) {
        TableMetadata meta = db.getCatalog().getTable("t");
        RowContext.SchemaLayout layout = new RowContext.SchemaLayout();
        layout.addTable("t", null, meta.getColumns());
        return new MatchReader(db.openRows(meta, tx.activeSnapshot()), meta, layout, SqlParser.parseStandaloneExpression(where),
                new ExprEvaluator(null, null, List.of()), new BitSet());
    }

    @Test
    @DisplayName("The first query measures the pages, the next ones leave out those that cannot match")
    void skipped() {
        create();
        assertEquals(List.of("10"), rows(db, "SELECT COUNT(*) FROM t WHERE n >= 300 AND n < 310"));
        assertEquals(List.of("1"), rows(db, "SELECT COUNT(*) FROM t WHERE m = 300.25"));
        assertEquals(List.of("1"), rows(db, "SELECT COUNT(*) FROM t WHERE d = '" + LocalDate.EPOCH.plusDays(300) + "'"));
        for (int column = 1; column <= 3; column++) {
            assertTrue(excluded(column, -5, -5) >= pages().size() - 1, "column " + column);
        }
        assertTrue(excluded(1, 300, 309) >= pages().size() - 3);

        // a box that lies shows who looks at it
        int page = pkRid(db, "t", 300).pageId();
        lie(1, page);
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE n = 300"));
        assertEquals(List.of("300"), rows(db, "SELECT id FROM t WHERE NOT (NOT (n = 300))"));
        assertEquals(List.of("300"), rows(db, "SELECT id FROM t WHERE m = 300.25"));
        assertEquals(List.of("300"), rows(db, "SELECT id FROM t WHERE id = 300 AND n = 300"));
        assertEquals(List.of("300"), rows(db, "SELECT id FROM t WHERE n = 300 OR n = 300"));
        assertEquals(List.of("300"), rows(db, "SELECT id FROM t WHERE n = 300 AND 1 / (id - id + 1) = 1"));
    }

    @Test
    @DisplayName("An error of WHERE is raised although the pages could be left out")
    void errorsStay() {
        create();
        autocommit(db, "UPDATE t SET m = NULL");
        db.runMvccGc();
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE m > 5"));
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE n < 0"));
        assertTrue(excluded(2, Long.MIN_VALUE, Long.MAX_VALUE) >= pages().size() / 3);
        for (String where : List.of("m > 5 AND 1 / 0 = 1", "1 / 0 = 1 AND n < 0", "1 / (id - id) = 1 AND n < 0", "m > 5 AND 1 / (n - n) = 1")) {
            assertThrows(SeonSqlException.class, () -> rows(db, "SELECT id FROM t WHERE " + where), where);
            assertThrows(SeonSqlException.class, () -> rows(db, "SELECT COUNT(*), SUM(n) FROM t WHERE " + where), where);
        }
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE n < 0 AND 1 / 0 = 1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSERT INTO t (id, n) VALUES (9999, -5)", "UPDATE t SET n = -5 WHERE id = 599",
            "UPDATE t SET n = -5, v = 'short' WHERE id >= 598"})
    @DisplayName("A box that is being measured while its page is written stays unfilled")
    void writtenWhileMeasured(String write) {
        create();
        int last = pages().get(pages().size() - 1);
        Transaction reading = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reading, "SELECT id FROM t WHERE id = -1");
        MatchReader matches = reader(reading, "n < 0");
        matches.loadPage(pages().get(0));
        assertEquals(false, matches.next());
        matches.loadPage(last);
        assertEquals(Answer.UNKNOWN, box(1).look(last, -5, -5, false));

        Transaction writing = db.beginTransaction();
        exec(db, writing, write);
        assertEquals(false, matches.next());
        int written = pages().get(pages().size() - 1);
        assertEquals(last, written, "the row went to another page");
        assertEquals(Answer.UNKNOWN, box(1).look(last, -5, -5, false));

        // measured again before the commit: the row counts although nobody else sees it
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE n < 0"));
        assertEquals(Answer.MAY_MATCH, box(1).look(last, -5, -5, false));
        assertTrue(!exec(db, writing, "SELECT id FROM t WHERE n = -5").getRows().isEmpty());
        db.commit(writing);
        assertTrue(!rows(db, "SELECT id FROM t WHERE n = -5").isEmpty());
        assertEquals(0, exec(db, reading, "SELECT id FROM t WHERE n = -5").getRows().size());
        db.commit(reading);
    }

    @Test
    @DisplayName("A number that is written while others measure its page again and again is never excluded")
    void measuredInALoop() throws Exception {
        create();
        TableMetadata meta = db.getCatalog().getTable("t");
        TableHeap heap = db.getTableHeap("t");
        RecordId rid = pkRid(db, "t", 300);
        PageBounds.Column box = box(1);
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicInteger filled = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> measuring = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            measuring.add(pool.submit(() -> {
                RowReader row = new RowReader(meta.getColumns());
                HeapCursor cursor = heap.newCursor(row);
                while (!isDone.get()) {
                    long ticket = cursor.loadPage(rid.pageId(), box);
                    long low = Long.MAX_VALUE;
                    long high = Long.MIN_VALUE;
                    for (int k = 0; k < cursor.size(); k++) {
                        cursor.read(k);
                        low = Math.min(low, row.longValue(1));
                        high = Math.max(high, row.longValue(1));
                    }
                    box.fill(rid.pageId(), ticket, low, high, true);
                    filled.addAndGet(box.look(rid.pageId(), -5, -5, false) == Answer.EXCLUDED ? 1 : 0);
                }
            }));
        }

        try {
            Value[] values = RowCodec.decode(heap.read(rid), meta.getColumns());
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            for (int n = 1000; System.nanoTime() < end; n++) {
                values[1] = Value.ofInt(n);
                assertEquals(rid, heap.update(rid, RowCodec.encode(values, meta.getColumns())));
                for (int k = 0; k < 20; k++) {
                    assertTrue(box.look(rid.pageId(), n, n, false) != Answer.EXCLUDED, "number " + n);
                }
            }
        } finally {
            isDone.set(true);
            for (Future<?> task : measuring) {
                task.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
        }
        assertTrue(filled.get() > 100, filled + " boxes filled");
    }

    @Test
    @DisplayName("A deleted row counts as long as an old snapshot sees it, and a reader that stops early fills no box")
    void deletedAndStopped() {
        create();
        Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, old, "SELECT id FROM t WHERE id = -1");
        int page = pkRid(db, "t", 300).pageId();
        autocommit(db, "UPDATE t SET n = 5 WHERE id >= 250");
        db.runMvccGc();
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE n = 300"));
        assertEquals(Answer.MAY_MATCH, box(1).look(page, 300, 300, false));
        assertEquals(1, exec(db, old, "SELECT id FROM t WHERE n = 300").getRows().size());
        db.commit(old);

        db.getTableHeap("t").forgetBounds();
        assertEquals(1, rows(db, "SELECT id FROM t WHERE m > 100 LIMIT 1").size());
        assertEquals(0, excluded(2, -5, -5) - excluded(2, 100_00, Long.MAX_VALUE));
        Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, tx, "SELECT id FROM t WHERE id = -1");
        db.getTableHeap("t").forgetBounds();
        MatchReader matches = reader(tx, "m > 0");
        List<Integer> stopped = new ArrayList<>();
        for (int pageId : pages()) {
            matches.loadPage(pageId);
            if (matches.next()) {
                stopped.add(pageId);
            }
        }
        assertTrue(stopped.size() > 5, stopped + " stopped");
        for (int pageId : stopped) {
            assertEquals(Answer.UNKNOWN, box(2).look(pageId, -5, -5, false));
        }
    }

    @Test
    @DisplayName("Pages with a long row or a DECIMAL of another scale are always read, rows from before ADD COLUMN count as NULL")
    void unusualRows() {
        create();
        autocommit(db, "UPDATE t SET v = '" + "long".repeat(1500) + "' WHERE id = 100");
        autocommit(db, "UPDATE t SET w = 12345678901234567890.5 WHERE id = 200");
        autocommit(db, "UPDATE t SET w = 0.5 WHERE id = 400");
        assertEquals(List.of("100"), rows(db, "SELECT id FROM t WHERE n = 100"));
        assertEquals(List.of("200"), rows(db, "SELECT id FROM t WHERE w > 1000"));
        for (int i = 0; i < 2; i++) {
            assertEquals(List.of("100"), rows(db, "SELECT id FROM t WHERE n = 100"));
            assertEquals(List.of("200"), rows(db, "SELECT id FROM t WHERE w > 1000"));
            assertEquals(List.of("400"), rows(db, "SELECT id FROM t WHERE w = 0.5"));
        }
        assertEquals(Answer.MAY_MATCH, box(1).look(pkRid(db, "t", 100).pageId(), -5, -5, false));
        assertEquals(Answer.MAY_MATCH, box(4).look(pkRid(db, "t", 200).pageId(), -5, -5, false));

        autocommit(db, "ALTER TABLE t ADD COLUMN x INT");
        assertEquals(List.of(), rows(db, "SELECT id FROM t WHERE x <> 3"));
        assertTrue(excluded(6, Long.MIN_VALUE, Long.MAX_VALUE) >= pages().size() - 2);
        autocommit(db, "UPDATE t SET x = 3 WHERE id = 250");
        assertEquals(List.of("250"), rows(db, "SELECT id FROM t WHERE x = 3"));
        assertEquals(List.of("250"), rows(db, "SELECT id FROM t WHERE x = 3"));
    }

    @Test
    @DisplayName("Boxes do not outlive a column that moved, neither through ALTER TABLE nor through its rollback")
    void alterTable() {
        create();
        String byN = "SELECT id FROM t WHERE n = 300";
        String byM = "SELECT id FROM t WHERE m = 300.25";
        for (int i = 0; i < 2; i++) {
            assertEquals(List.of("300"), rows(db, byN));
            assertEquals(List.of("300"), rows(db, byM));
        }
        for (boolean isKept : new boolean[] {false, true}) {
            Transaction tx = db.beginTransaction();
            exec(db, tx, "ALTER TABLE t DROP COLUMN n");
            for (int i = 0; i < 2; i++) {
                assertEquals(1, exec(db, tx, byM).getRows().size());
            }
            exec(db, tx, "ALTER TABLE t ADD COLUMN n INT DEFAULT 300");
            for (int i = 0; i < 2; i++) {
                assertEquals(ROWS, exec(db, tx, byN).getRows().size());
            }
            if (isKept) {
                db.commit(tx);
            } else {
                db.rollback(tx);
            }
            for (int i = 0; i < 2; i++) {
                assertEquals(isKept ? ROWS : 1, rows(db, byN).size());
                assertEquals(List.of("300"), rows(db, byM));
            }
        }
    }

    private static String condition(Random random) {
        String column = List.of("n", "b", "d", "ts", "m", "w", "f").get(random.nextInt(7));
        int number = random.nextInt(12) == 0 ? -3 : random.nextInt(900);
        return switch (random.nextInt(12)) {
            case 0 -> column + " IS " + (random.nextBoolean() ? "NOT " : "") + "NULL";
            case 1, 2 -> column + (random.nextInt(3) == 0 ? " NOT" : "") + " BETWEEN " + constant(random, column, number) + " AND "
                    + constant(random, column, number + random.nextInt(60) - 5);
            case 3 -> "v LIKE 'p%'";
            case 4 -> "(" + column + " = " + constant(random, column, number) + " OR n = " + number + ")";
            case 5 -> random.nextInt(4) == 0 ? "10 / (n - " + number + ") > 0" : column + " = " + constant(random, column, number);
            default -> column + List.of(" = ", " < ", " <= ", " > ", " >= ", " <> ").get(random.nextInt(6)) + constant(random, column, number);
        };
    }

    private static String constant(Random random, String column, int number) {
        return switch (column) {
            case "d" -> "'" + LocalDate.EPOCH.plusDays(number) + "'";
            case "ts" -> "'" + LocalDate.EPOCH.plusDays(number) + " 0" + random.nextInt(3) + ":00:00'";
            default -> random.nextInt(4) == 0 ? number + ".5" : random.nextInt(40) == 0 ? "12345678901234567890.5" : String.valueOf(number);
        };
    }

    private static String row(Random random, int id) {
        int number = random.nextInt(30) == 0 ? random.nextInt(900) - 10 : id % 900;
        List<String> cells = new ArrayList<>(List.of(String.valueOf(number), String.valueOf(number), "'" + LocalDate.EPOCH.plusDays(number) + "'",
                "'" + LocalDate.EPOCH.plusDays(number) + " 01:00:00'", number + ".5", number + (random.nextInt(20) == 0 ? ".125" : ""), number + ".5",
                "'" + "p".repeat(random.nextInt(60) == 0 ? 5000 : random.nextInt(160)) + "'"));
        if (random.nextInt(60) == 0) {
            cells.set(5, "12345678901234567890.5");
        }
        for (int i = 0; i < cells.size(); i++) {
            if (random.nextInt(15) == 0 || id / 40 % 7 == 3) {
                cells.set(i, "NULL");
            }
        }
        return id + ", " + String.join(", ", cells);
    }

    private static String outcome(SeonDatabase db, Transaction tx, String sql) {
        StringBuilder text = new StringBuilder();
        try {
            for (Value[] row : exec(db, tx, sql).getRows()) {
                text.append(Arrays.toString(row)).append(' ');
            }
            return text.toString();
        } catch (SeonSqlException e) {
            return e.getSqlState() + " " + e.getMessage();
        }
    }

    private void assertSameWithoutSkipping(Transaction tx, Random random, String when) {
        String where = condition(random);
        for (int i = random.nextInt(3); i > 0; i--) {
            where += " AND " + condition(random);
        }
        String select = "SELECT " + (random.nextBoolean() ? "id" : "COUNT(*), SUM(n), MIN(m), MAX(ts), SUM(w)") + " FROM t WHERE ";
        assertEquals(outcome(db, tx, select + "NOT (NOT (" + where + "))"), outcome(db, tx, select + where), select + where + " " + when);
    }

    private void createWide(Random random) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, b BIGINT, d DATE, ts TIMESTAMP, m DECIMAL(10,2), w DECIMAL, f DOUBLE, v VARCHAR(9000))");
        for (int id = 0; id < ROWS; id++) {
            autocommit(db, "INSERT INTO t (id, n, b, d, ts, m, w, f, v) VALUES (" + row(random, id) + ")");
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {290, 291, 292, 293})
    @DisplayName("Random writes, rollbacks, ALTER TABLE and GC: every snapshot reads the same with and without skipping")
    void randomChanges(long seed) {
        Random random = new Random(seed);
        createWide(random);
        List<Transaction> readers = new ArrayList<>();
        Transaction writer = null;
        int nextId = ROWS;
        long skipped = 0;
        for (int step = 0; step < 700; step++) {
            if (readers.size() < 3 && random.nextInt(10) == 0) {
                Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
                exec(db, reader, "SELECT id FROM t WHERE id = -1");
                readers.add(reader);
            }
            writer = writer == null ? db.beginTransaction() : writer;
            int from = random.nextInt(nextId);
            try {
                switch (random.nextInt(10)) {
                    case 0, 1, 2 -> {
                        for (int i = random.nextInt(12); i >= 0; i--) {
                            exec(db, writer, "INSERT INTO t (id, n, b, d, ts, m, w, f, v) VALUES (" + row(random, nextId++) + ")");
                        }
                    }
                    case 3 -> exec(db, writer, "UPDATE t SET n = n + 40, m = m + 40, d = NULL WHERE id BETWEEN " + from + " AND " + (from + 9));
                    case 4 -> exec(db, writer, "UPDATE t SET v = '" + "q".repeat(random.nextInt(200)) + "', b = 77 WHERE id BETWEEN " + from + " AND " + (from + 9));
                    case 5, 6 -> exec(db, writer, "DELETE FROM t WHERE id BETWEEN " + from + " AND " + (from + random.nextInt(60)));
                    case 7 -> exec(db, writer, "INSERT INTO t (id, n) VALUES (" + nextId + ", -3), (" + from + ", -3), (" + nextId + ", -3)");
                    default -> db.runMvccGc();
                }
            } catch (SeonSqlException expected) {
                // the statement is undone, the transaction goes on
            }
            String when = "seed " + seed + " step " + step;
            assertSameWithoutSkipping(writer, random, when + " writer");
            assertSameWithoutSkipping(writer, random, when + " writer");
            for (Transaction reader : readers) {
                assertSameWithoutSkipping(reader, random, when + " reader");
            }
            int end = random.nextInt(6);
            if (end < 2) {
                if (end == 0) {
                    db.rollback(writer);
                } else {
                    db.commit(writer);
                }
                writer = null;
                Transaction late = db.beginTransaction();
                assertSameWithoutSkipping(late, random, when + " late");
                assertSameWithoutSkipping(late, random, when + " late");
                db.commit(late);
                if (random.nextInt(8) == 0) {
                    String column = List.of("n INT", "b BIGINT", "m DECIMAL(10,2)", "w DECIMAL").get(random.nextInt(4));
                    Transaction ddl = db.beginTransaction();
                    exec(db, ddl, "ALTER TABLE t DROP COLUMN " + column.split(" ")[0]);
                    exec(db, ddl, "ALTER TABLE t ADD COLUMN " + column + (random.nextBoolean() ? "" : " DEFAULT " + random.nextInt(900)));
                    assertSameWithoutSkipping(ddl, random, when + " ddl");
                    if (random.nextBoolean()) {
                        db.commit(ddl);
                    } else {
                        db.rollback(ddl);
                    }
                }
            }
            if (!readers.isEmpty() && random.nextInt(25) == 0) {
                db.commit(readers.remove(0));
            }
            skipped += excluded(1, 100, 110);
        }
        assertTrue(skipped > 700, skipped + " pages skipped");
        assertTrue(readers.isEmpty() || writer != null || nextId > ROWS);
    }

    @Test
    @DisplayName("While others write, roll back, collect garbage and change the table, a snapshot reads the same with and without skipping")
    void concurrentChanges() throws Exception {
        createWide(new Random(1));
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicInteger commits = new AtomicInteger();
        AtomicInteger alters = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        ExecutorService pool = Executors.newCachedThreadPool();
        List<Future<?>> tasks = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            int number = w;
            tasks.add(pool.submit(() -> {
                Random random = new Random(number);
                int nextId = 10_000 * (number + 1);
                while (!isDone.get()) {
                    Transaction tx = db.beginTransaction();
                    try {
                        for (int i = random.nextInt(8); i >= 0; i--) {
                            int from = random.nextInt(ROWS);
                            switch (random.nextInt(4)) {
                                case 0, 1 -> exec(db, tx, "INSERT INTO t (id, n, b, d, ts, m, w, f, v) VALUES (" + row(random, nextId++) + ")");
                                case 2 -> exec(db, tx, "UPDATE t SET n = " + random.nextInt(900) + ", m = m + 1 WHERE id = " + from);
                                default -> exec(db, tx, "DELETE FROM t WHERE id = " + (10_000 * (number + 1) + random.nextInt(nextId % 10_000 + 1)));
                            }
                        }
                        if (random.nextInt(3) == 0) {
                            db.rollback(tx);
                        } else {
                            db.commit(tx);
                            commits.incrementAndGet();
                        }
                    } catch (SeonSqlException conflict) {
                        db.rollback(tx);
                    }
                    if (random.nextInt(10) == 0) {
                        db.runMvccGc();
                    }
                }
                return null;
            }));
        }
        for (int r = 0; r < 3; r++) {
            int number = r;
            tasks.add(pool.submit(() -> {
                Random random = new Random(100 + number);
                while (!isDone.get()) {
                    Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
                    for (int i = random.nextInt(40); i >= 0; i--) {
                        String column = List.of("n", "b", "m").get(random.nextInt(3));
                        int from = random.nextInt(900);
                        String where = column + " BETWEEN " + from + " AND " + (from + random.nextInt(20));
                        String select = "SELECT COUNT(*), SUM(id), SUM(n) FROM t WHERE ";
                        int altersBefore = alters.get();
                        String skipping = outcome(db, tx, select + where);
                        String reading = outcome(db, tx, select + "NOT (NOT (" + where + "))");
                        // ALTER TABLE may come between the two and is not undone for old snapshots
                        if (altersBefore == alters.get() && altersBefore % 2 == 0) {
                            assertEquals(reading, skipping, where);
                            checks.incrementAndGet();
                        }
                    }
                    db.commit(tx);
                }
                return null;
            }));
        }

        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Random random = new Random(7);
            while (System.nanoTime() < end || commits.get() < 50 || checks.get() < 200) {
                assertTrue(tasks.stream().noneMatch(Future::isDone), "a thread failed");
                Thread.sleep(150);
                alters.incrementAndGet();
                Transaction ddl = db.beginTransaction();
                try {
                    exec(db, ddl, "ALTER TABLE t DROP COLUMN b");
                    exec(db, ddl, "ALTER TABLE t ADD COLUMN b BIGINT DEFAULT " + random.nextInt(900));
                    if (random.nextBoolean()) {
                        db.commit(ddl);
                    } else {
                        db.rollback(ddl);
                    }
                } catch (SeonSqlException timeout) {
                    db.rollback(ddl);
                }
                alters.incrementAndGet();
            }
        } finally {
            isDone.set(true);
            for (Future<?> task : tasks) {
                task.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
        }
    }
}
