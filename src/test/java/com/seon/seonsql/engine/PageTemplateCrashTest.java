package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.storage.BufferFrame;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.storage.SlottedPage;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Full pages whose rows are packed with a template, cut off at every point where the engine can be stopped. */
class PageTemplateCrashTest {
    private static final int IDS = 500;
    private static final int TRANSACTIONS = 6;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private Map<Integer, String> committed;

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {3, 17})
    @DisplayName("Full pages changed in every way open with exactly the committed rows wherever the engine and its recovery stop")
    void everyCrashPoint(long seed) {
        int stops = 0;
        for (int stopAt = 1; ; stopAt++) {
            Path files = dir.resolve(seed + "-" + stopAt);
            boolean isStopped = runUntil(files, new Random(seed), stopAt);

            // recovery itself stops after its first, second, ... page
            SeonDatabase reopened = null;
            for (int writes = 1; reopened == null; writes++) {
                stopAtPoint(writes, "recovery.afterPageWrite");
                try {
                    reopened = open(files);
                } catch (IllegalStateException e) {
                    assertEquals("stopped", e.getMessage());
                }
            }
            SeonDatabase.crashHookForTest(null);
            assertEquals(committed, scan(reopened), "stopped at point " + stopAt);
            autocommit(reopened, insertSql(9999, "after"));
            reopened.simulateCrashForTest();
            Map<Integer, String> expected = new TreeMap<>(committed);
            expected.put(9999, "after");
            SeonDatabase last = open(files);
            assertEquals(expected, scan(last), "stopped at point " + stopAt);
            last.close();
            if (!isStopped) {
                break;
            }
            stops++;
        }
        assertTrue(stops > 2 * TRANSACTIONS, "stopped only at " + stops + " points");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ALTER TABLE t ADD COLUMN c VARCHAR(20) DEFAULT 'added'",
            "ALTER TABLE t DROP COLUMN n",
            "ALTER TABLE t ALTER COLUMN v SET DATA TYPE VARCHAR(300)",
    })
    @DisplayName("Rows written into old pages after ALTER TABLE survive a crash, and an ALTER cut off by it leaves the old rows")
    void alterOnFullPages(String alter) {
        // given
        Path files = dir.resolve("alter");
        SeonDatabase db = open(files);
        createTable(db);
        List<String> before = rows(db, "SELECT * FROM t ORDER BY id");
        List<Integer> pages = db.getCatalog().getTable("t").getPageIds();
        Transaction undone = db.beginTransaction();
        exec(db, undone, alter);
        exec(db, undone, "UPDATE t SET v = 'undone' WHERE id % 3 = 0");
        db.getBufferPool().flushAll();
        db.simulateCrashForTest();

        // when
        SeonDatabase again = open(files);
        List<String> afterUndone = rows(again, "SELECT * FROM t ORDER BY id");
        Transaction tx = again.beginTransaction();
        exec(again, tx, "DELETE FROM t WHERE id % 5 = 0");
        exec(again, tx, alter);
        exec(again, tx, "UPDATE t SET v = 'ORD-2027-changed' WHERE id % 3 = 0");
        again.commit(tx);
        autocommit(again, "UPDATE t SET v = 'ORD-2028-changed' WHERE id % 4 = 0");
        assertThrows(SeonSqlException.class, () -> autocommit(again, "UPDATE t SET id = 1 WHERE id > 200"));
        autocommit(again, insertSql(5, "ORD-2026-back"));
        List<String> expected = rows(again, "SELECT * FROM t ORDER BY id");
        again.simulateCrashForTest();

        // then
        SeonDatabase last = open(files);
        assertEquals(before, afterUndone);
        assertEquals(IDS - IDS / 5 + 1, expected.size());
        assertEquals(expected, rows(last, "SELECT * FROM t ORDER BY id"));
        assertTrue(last.getCatalog().getTable("t").getPageIds().containsAll(pages), "precondition: the old pages are still used");
        last.close();
        assertEquals(expected, rows(open(files), "SELECT * FROM t ORDER BY id"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"only first half", "only second half", "only head", "zeros", "random", "random template"})
    @DisplayName("Pages whose first write was cut off open with exactly the committed rows, whatever became of their bytes")
    void tornFirstWrite(String damage) throws IOException {
        // given
        Path files = dir.resolve("torn");
        SeonDatabase db = open(files);
        createTable(db);
        List<Integer> oldPages = List.copyOf(db.getCatalog().getTable("t").getPageIds());
        StringJoiner values = new StringJoiner(", ");
        for (int id = 1001; id <= 1800; id++) {
            values.add("(" + id + ", 'ORD-2026-" + RandomRows.text(id, 40) + "')");
        }
        autocommit(db, "INSERT INTO t (id, v) VALUES " + values);
        autocommit(db, "DELETE FROM t WHERE id > 1000 AND id % 3 = 0");
        db.runMvccGc();
        autocommit(db, "UPDATE t SET v = 'ORD-2027-changed' WHERE id % 7 = 0");
        Transaction undone = db.beginTransaction();
        exec(db, undone, "DELETE FROM t WHERE id % 5 = 0");
        exec(db, undone, insertSql(5001, "undone"));
        db.rollback(undone);
        assertThrows(SeonSqlException.class, () -> autocommit(db, "INSERT INTO t (id, v) VALUES (5002, 'x'), (1, 'dup')"));
        Transaction open = db.beginTransaction();
        exec(db, open, "UPDATE t SET v = 'open' WHERE id % 11 = 0");
        Map<Integer, String> expected = scan(db);
        List<Integer> newPages = new ArrayList<>(db.getCatalog().getTable("t").getPageIds());
        newPages.removeAll(oldPages);
        assertTrue(newPages.size() > 3, "precondition: the log starts several pages");
        db.getBufferPool().flushAll();
        db.simulateCrashForTest();

        // when
        Random random = new Random(5);
        try (RandomAccessFile file = new RandomAccessFile(files + ".db", "rw")) {
            for (int pageId : newPages) {
                byte[] page = new byte[DiskManager.PAGE_SIZE];
                file.seek((long) pageId * page.length);
                file.readFully(page);
                assertEquals(SlottedPage.TYPE_DATA, page[0], "precondition: the page was written");
                byte[] noise = new byte[page.length];
                random.nextBytes(noise);
                switch (damage) {
                    case "only first half" -> Arrays.fill(page, page.length / 2, page.length, (byte) 0);
                    case "only second half" -> Arrays.fill(page, 0, page.length / 2, (byte) 0);
                    case "only head" -> Arrays.fill(page, SlottedPage.HEADER_SIZE, page.length, (byte) 0);
                    case "zeros" -> Arrays.fill(page, (byte) 0);
                    case "random" -> page = noise;
                    default -> System.arraycopy(noise, 0, page, SlottedPage.HEADER_SIZE, 20);
                }
                file.seek((long) pageId * page.length);
                file.write(page);
            }
        }
        SeonDatabase reopened = open(files);

        // then
        assertEquals(expected, scan(reopened));
        for (int id : List.of(1001, 1006, 1015, 1100, 1799)) {
            List<String> found = expected.containsKey(id) ? List.of(expected.get(id)) : List.of();
            assertEquals(found, rows(reopened, "SELECT v FROM t WHERE id = " + id));
        }
        reopened.simulateCrashForTest();
        assertEquals(expected, scan(open(files)));
    }

    @Test
    @DisplayName("The template of a page is the same before a crash, after it and after its rows changed")
    void templateOfPageNeverChanges() {
        // given
        Path files = dir.resolve("template");
        SeonDatabase db = open(files);
        createTable(db);
        Map<Integer, List<Byte>> before = templates(db);
        assertTrue(before.values().stream().noneMatch(List::isEmpty), "precondition: every page has a template");

        // when
        autocommit(db, "DELETE FROM t WHERE id % 2 = 0");
        autocommit(db, "UPDATE t SET v = 'something else' WHERE id % 3 = 0");
        db.simulateCrashForTest();

        // then
        Map<Integer, List<Byte>> after = templates(open(files));
        before.forEach((pageId, template) -> assertEquals(template, after.get(pageId), "page " + pageId));
    }

    /** @return whether the engine was stopped; committed then holds the rows that have to be there after recovery */
    private boolean runUntil(Path files, Random random, int stopAt) {
        SeonDatabase db = open(files);
        committed = new TreeMap<>();
        createTable(db);
        scan(db).forEach(committed::put);
        String[] last = new String[1];
        AtomicInteger left = new AtomicInteger(stopAt);
        SeonDatabase.crashHookForTest(point -> {
            last[0] = point;
            if (left.decrementAndGet() == 0) {
                throw new IllegalStateException("stopped");
            }
        });
        Map<Integer, String> work = committed;
        try {
            for (int t = 0; t < TRANSACTIONS; t++) {
                Transaction reader = random.nextInt(3) == 0 ? db.beginTransaction() : null;
                Transaction tx = db.beginTransaction();
                work = new TreeMap<>(committed);
                for (int s = 0; s < 12; s++) {
                    changeRandomRow(db, tx, random, work, t);
                }
                if (random.nextInt(4) == 0) {
                    db.rollback(tx);
                } else {
                    db.commit(tx);
                    committed = work;
                }
                if (reader != null) {
                    db.commit(reader);
                }
                if (random.nextInt(4) == 0) {
                    work = committed;
                    db.checkpoint();
                }
            }
        } catch (RuntimeException e) {
            if (left.get() > 0) {
                throw e;
            }
            if ("commit.afterCommitRecord".equals(last[0])) {
                committed = work;
            }
        }
        SeonDatabase.crashHookForTest(null);
        db.simulateCrashForTest();
        return left.get() <= 0;
    }

    private static void changeRandomRow(SeonDatabase db, Transaction tx, Random random, Map<Integer, String> work, int round) {
        int id = random.nextInt(IDS);
        String value = random.nextInt(3) == 0 ? "ORD-2026-" + "z".repeat(random.nextInt(60)) + round : "ORD-2026-" + random.nextInt(100_000);
        if (!work.containsKey(id)) {
            exec(db, tx, insertSql(id, value));
            work.put(id, value);
        } else if (random.nextInt(4) == 0) {
            int other = work.keySet().iterator().next();
            SeonSqlException duplicate = null;
            try {
                exec(db, tx, "INSERT INTO t (id, v) VALUES (" + (IDS + id) + ", '" + value + "'), (" + other + ", 'dup')");
            } catch (SeonSqlException e) {
                duplicate = e;
            }
            assertNotNull(duplicate);
        } else if (random.nextBoolean()) {
            exec(db, tx, "UPDATE t SET v = '" + value + "' WHERE id = " + id);
            work.put(id, value);
        } else {
            exec(db, tx, "DELETE FROM t WHERE id = " + id);
            work.remove(id);
        }
    }

    private static void createTable(SeonDatabase db) {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, v VARCHAR(200))");
        StringJoiner values = new StringJoiner(", ");
        for (int id = 1; id <= IDS; id++) {
            values.add("(" + id + ", " + id * 7 + ", 'ORD-2026-" + (10_000 + id) + "')");
        }
        autocommit(db, "INSERT INTO t (id, n, v) VALUES " + values);
        assertTrue(db.getCatalog().getTable("t").pageCount() > 1, "precondition: the first page is full");
        db.checkpoint();
    }

    private static String insertSql(int id, String value) {
        return "INSERT INTO t (id, v) VALUES (" + id + ", '" + value + "')";
    }

    private static Map<Integer, String> scan(SeonDatabase db) {
        Map<Integer, String> found = new TreeMap<>();
        for (Value[] row : autocommit(db, "SELECT id, v FROM t").getRows()) {
            assertNull(found.put(row[0].asInt(), row[1].asString()), "id is there twice");
        }
        return found;
    }

    private static Map<Integer, List<Byte>> templates(SeonDatabase db) {
        Map<Integer, List<Byte>> templates = new TreeMap<>();
        for (int pageId : db.getCatalog().getTable("t").getPageIds()) {
            BufferFrame frame = db.getBufferPool().fetchPage(pageId);
            List<Byte> bytes = new ArrayList<>();
            for (byte b : new SlottedPage(frame.getData()).readTemplate().bytes()) {
                bytes.add(b);
            }
            db.getBufferPool().unpinPage(pageId, false);
            templates.put(pageId, bytes);
        }
        return templates;
    }

    /** Throws at the n-th time the engine passes the point. */
    private static void stopAtPoint(int n, String expected) {
        AtomicInteger left = new AtomicInteger(n);
        SeonDatabase.crashHookForTest(point -> {
            if (expected.equals(point) && left.decrementAndGet() == 0) {
                throw new IllegalStateException("stopped");
            }
        });
    }

    private SeonDatabase open(Path files) {
        SeonDatabase db = new SeonDatabase("template", files, 8);
        opened.add(db);
        return db;
    }
}
