package com.seon.seonsql.engine;

import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checkpoints beside sequence calls, writers that never pause, and transactions that stay open. */
class CheckpointDefectTest {
    private static final int WRITERS = 4;

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach
    void cleanUp() throws InterruptedException {
        SeonDatabase.crashHookForTest(null);
        System.clearProperty("seonsql.walCheckpointBytes");
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        opened.forEach(SeonDatabase::close);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("A sequence value handed out while a checkpoint runs is not handed out again after a crash")
    void sequenceValueTakenDuringCheckpointStaysConsumed(boolean isWalKept) throws Exception {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE SEQUENCE s START WITH 1 INCREMENT BY 1");
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, insert(1, 1));
        if (isWalKept) {
            Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
            exec(db, reader, "SELECT id FROM t");
            autocommit(db, "DELETE FROM t WHERE id = 1");
        }
        db.nextSequenceValue("s");
        AtomicLong handedOut = new AtomicLong();
        Thread caller = new Thread(() -> handedOut.set(db.nextSequenceValue("s")));
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterCatalogSave".equals(point)) {
                caller.start();
                awaitEndOrBlock(caller);
            }
        });

        // when
        db.checkpoint();
        SeonDatabase.crashHookForTest(null);
        caller.join(5000);
        db.simulateCrashForTest();
        long firstAfterCrash = open().nextSequenceValue("s");

        // then
        assertEquals(2, handedOut.get());
        assertEquals(3, firstAfterCrash);
        assertEquals(isWalKept ? List.of() : List.of("1"), rows(opened.get(1), "SELECT id FROM t"));
    }

    @ParameterizedTest
    @CsvSource({"INSERT, 0", "UPDATE, 0", "DELETE, 0", "UPDATE, 2"})
    @DisplayName("Writers that never leave a gap do not grow the WAL without bound, and a crash afterwards loses nothing")
    void overlappingWritersAreCheckpointed(String work, int readers) throws Exception {
        // given
        int walCheckpointBytes = 64 * 1024;
        int commitsPerWriter = 200;
        System.setProperty("seonsql.walCheckpointBytes", Integer.toString(walCheckpointBytes));
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        if (!"INSERT".equals(work)) {
            Transaction load = db.beginTransaction();
            for (int id = 0; id < WRITERS * commitsPerWriter; id++) {
                exec(db, load, insert(id, 2000));
            }
            db.commit(load);
        }
        db.checkpoint();
        AtomicLong largestWal = new AtomicLong();
        AtomicBoolean isDone = new AtomicBoolean();
        List<Future<?>> reading = new ArrayList<>();
        for (int r = 0; r < readers; r++) {
            reading.add(pool.submit(() -> {
                while (!isDone.get()) {
                    assertEquals(List.of("800"), rows(db, "SELECT COUNT(*) FROM t WHERE v <> ''"));
                }
            }));
        }

        // when
        List<Future<?>> writers = new ArrayList<>();
        for (int w = 0; w < WRITERS; w++) {
            int first = w;
            writers.add(pool.submit(() -> {
                for (int id = first; id < WRITERS * commitsPerWriter; id += WRITERS) {
                    autocommit(db, switch (work) {
                        case "INSERT" -> insert(id, 2000);
                        case "UPDATE" -> "UPDATE t SET v = '" + "y".repeat(1500) + "' WHERE id = " + id;
                        default -> "DELETE FROM t WHERE id = " + id;
                    });
                    largestWal.accumulateAndGet(walFile().toFile().length(), Math::max);
                }
            }));
        }
        for (Future<?> writer : writers) {
            writer.get(60, TimeUnit.SECONDS);
        }
        isDone.set(true);
        for (Future<?> reader : reading) {
            reader.get(60, TimeUnit.SECONDS);
        }
        db.simulateCrashForTest();

        // then
        assertTrue(largestWal.get() < 8 * walCheckpointBytes, "the WAL grew to " + largestWal.get() + " bytes");
        List<String> expected = switch (work) {
            case "INSERT" -> List.of("800:2000:2000");
            case "UPDATE" -> List.of("800:1500:1500");
            default -> List.of("0:null:null");
        };
        assertEquals(expected, rows(open(), "SELECT COUNT(*), MIN(LENGTH(v)), MAX(LENGTH(v)) FROM t"));
    }

    @Test
    @DisplayName("While an old reader keeps the WAL, commits do not write all pages each time; the first commit after it empties the WAL")
    void oldReaderDoesNotMakeEveryCommitFlush() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, insert(1, 1));
        db.checkpoint();
        Transaction reader = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, reader, "SELECT id FROM t");
        AtomicInteger flushes = new AtomicInteger();
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterFlush".equals(point)) {
                flushes.incrementAndGet();
            }
        });

        // when
        for (int i = 0; i < 200; i++) {
            autocommit(db, "UPDATE t SET v = '" + i + "' WHERE id = 1");
        }
        int flushesBesideReader = flushes.get();
        List<String> seenByReader = rowsIn(db, reader, "SELECT v FROM t");
        db.commit(reader);
        autocommit(db, "UPDATE t SET v = 'last' WHERE id = 1");

        // then
        assertEquals(0, flushesBesideReader);
        assertEquals(List.of("x"), seenByReader);
        assertEquals(1, flushes.get());
        assertEquals(0, walFile().toFile().length());
        db.simulateCrashForTest();
        assertEquals(List.of("last"), rows(open(), "SELECT v FROM t"));
    }

    @Test
    @DisplayName("A transaction that is open between two statements does not keep the WAL, and reads the latest rows afterwards")
    void idleTransactionDoesNotKeepWal() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        autocommit(db, insert(1, 1));
        db.checkpoint();
        Transaction idle = db.beginTransaction(Connection.TRANSACTION_READ_COMMITTED);
        List<String> before = rowsIn(db, idle, "SELECT v FROM t");

        // when
        long smallestWal = Long.MAX_VALUE;
        for (int i = 0; i < 200; i++) {
            autocommit(db, "UPDATE t SET v = '" + i + "' WHERE id = 1");
            smallestWal = Math.min(smallestWal, walFile().toFile().length());
        }
        List<String> after = rowsIn(db, idle, "SELECT v FROM t WHERE id = 1");
        db.commit(idle);
        db.simulateCrashForTest();

        // then
        assertEquals(0, smallestWal);
        assertEquals(List.of("x"), before);
        assertEquals(List.of("199"), after);
        assertEquals(List.of("199"), rows(open(), "SELECT v FROM t"));
    }

    @Test
    @DisplayName("One thread that commits transactions while it keeps another one open is never refused, and the WAL is emptied afterwards")
    void openWriterOfSameThreadDoesNotStopCommits() {
        // given
        System.setProperty("seonsql.walCheckpointBytes", "4096");
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(4000))");
        db.checkpoint();
        Transaction open = db.beginTransaction();
        exec(db, open, insert(1000, 1));

        // when
        for (int id = 0; id < 200; id++) {
            autocommit(db, insert(id, 100));
        }
        exec(db, open, insert(1001, 1));
        long walBesideWriter = walFile().toFile().length();
        db.commit(open);

        // then
        assertTrue(walBesideWriter > 4096, "the WAL has to keep the changes of the open transaction");
        assertEquals(0, walFile().toFile().length());
        db.simulateCrashForTest();
        assertEquals(List.of("202"), rows(open(), "SELECT COUNT(*) FROM t"));
    }

    private Path walFile() {
        return Path.of(dir.resolve("db") + ".wal");
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("checkpoint-defect-" + UUID.randomUUID(), dir.resolve("db"), 1000);
        opened.add(db);
        return db;
    }

    private static void awaitEndOrBlock(Thread thread) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.TERMINATED && thread.getState() != Thread.State.BLOCKED
                && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
    }

    private static String insert(int id, int length) {
        return "INSERT INTO t (id, v) VALUES (" + id + ", '" + "x".repeat(length) + "')";
    }

    private static QueryResult exec(SeonDatabase db, Transaction tx, String sql) {
        return new QueryExecutor(db).executeSql(sql, tx, List.of());
    }

    private static void autocommit(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        try {
            exec(db, tx, sql);
            db.commit(tx);
        } finally {
            db.rollback(tx);
        }
    }

    private static List<String> rows(SeonDatabase db, String sql) {
        Transaction tx = db.beginTransaction();
        try {
            return rowsIn(db, tx, sql);
        } finally {
            db.commit(tx);
        }
    }

    private static List<String> rowsIn(SeonDatabase db, Transaction tx, String sql) {
        return exec(db, tx, sql).getRows().stream()
                .map(row -> String.join(":", Arrays.stream(row).map(CheckpointDefectTest::text).toList()))
                .toList();
    }

    private static String text(Value value) {
        return value.isNull() ? "null" : value.asString();
    }
}
