package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import com.seon.seonsql.tx.StatementLimit;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.pkRid;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReadTransactionTest {
    private static final int ACCOUNTS = 60;

    @TempDir
    Path dir;

    private final ExecutorService pool = Executors.newCachedThreadPool();
    private SeonDatabase db;

    @AfterEach
    void tearDown() {
        System.clearProperty("seonsql.lockTimeoutMs");
        pool.shutdownNow();
        if (db != null) {
            db.close();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ})
    @DisplayName("Transactions that only read take no id and are open until they end")
    void readTakesNoId(int isolation) {
        // given
        open(5000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        long nextTxId = db.getTransactionManager().inspect().nextTxId();

        // when
        Transaction committed = db.beginTransaction(isolation);
        Transaction undone = db.beginTransaction(isolation);
        for (Transaction reader : List.of(committed, undone)) {
            exec(db, reader, "SELECT * FROM t WHERE id = 1");
            exec(db, reader, "SELECT COUNT(*) FROM t WHERE v IN (SELECT v FROM t)");
            assertThrows(SeonSqlException.class, () -> exec(db, reader, "SELECT missing FROM t"));
        }
        long openCount = db.getTransactionManager().openTransactionCount();
        List<Long> ids = List.of(committed.getTxId(), undone.getTxId());
        db.commit(committed);
        db.rollback(undone);

        // then
        assertEquals(2, openCount);
        assertEquals(List.of(0L, 0L), ids);
        assertEquals(0, db.getTransactionManager().openTransactionCount());
        assertEquals(nextTxId, db.getTransactionManager().inspect().nextTxId());
        assertEquals(0, db.getTransactionManager().inspect().openSnapshotCount());
        SeonSqlException ended = assertThrows(SeonSqlException.class, () -> exec(db, undone, "SELECT * FROM t"));
        assertEquals(SqlState.INVALID_TRANSACTION_STATE, ended.getSqlState());
        assertEquals("The transaction is no longer active", ended.getMessage());
        assertEquals(List.of(), db.getTransactionManager().inspect().activeTxIds());
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ})
    @DisplayName("Going back to a savepoint set before the first write undoes that write and frees its row, and the transaction can write again")
    void savepointBeforeFirstWrite(int isolation) {
        // given
        open(200);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10), (2, 20)");
        Transaction tx = db.beginTransaction(isolation);
        exec(db, tx, "SELECT * FROM t");
        tx.addUserSavepoint("before", 0);
        exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1");
        exec(db, tx, "INSERT INTO t (id, v) VALUES (3, 30)");

        // when
        db.rollbackToSavepoint(tx, tx.getUserSavepoint(0));
        String seen = text(exec(db, tx, "SELECT id, v FROM t ORDER BY id"));
        autocommit(db, "UPDATE t SET v = 12 WHERE id = 1");
        exec(db, tx, "UPDATE t SET v = 21 WHERE id = 2");
        db.commit(tx);

        // then
        assertEquals("1:10;2:20;", seen);
        assertEquals(List.of("1:12", "2:21"), rows(db, "SELECT id, v FROM t ORDER BY id"));
        assertEquals(0, db.getLockManager().trackedRowLockCount());
        assertEquals(List.of(), db.getTransactionManager().inspect().activeTxIds());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("A transaction whose first write gives up waiting has no id and no longer counts as open once it ends")
    void firstWriteGivesUpWaiting(boolean isStatementLimited) {
        // given
        open(isStatementLimited ? 20_000 : 200);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        db.createSnapshot("snap");
        Transaction ddl = db.beginTransaction();
        exec(db, ddl, "CREATE TABLE other (id INT PRIMARY KEY)");
        Transaction tx = db.beginTransaction();
        exec(db, tx, "SELECT * FROM t");
        tx.setLimit(isStatementLimited ? new StatementLimit(100) : StatementLimit.NONE);

        // when
        SeonSqlException stopped = assertThrows(SeonSqlException.class, () -> exec(db, tx, "UPDATE t SET v = 11 WHERE id = 1"));
        long id = tx.getTxId();
        db.rollback(tx);
        long openBesideDdl = db.getTransactionManager().openTransactionCount();
        db.rollback(ddl);
        db.restoreSnapshot("snap");

        // then
        assertEquals(isStatementLimited ? SqlState.QUERY_CANCELED : SqlState.LOCK_TIMEOUT, stopped.getSqlState());
        assertEquals(0L, id);
        assertEquals(1, openBesideDdl);
        assertEquals(List.of("1:10"), rows(db, "SELECT id, v FROM t"));
    }

    @ParameterizedTest
    @ValueSource(ints = {Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ})
    @DisplayName("A transaction that reads first and writes later sees its own changes, cascades included, and a rollback undoes them")
    void writeAfterReadSeesOwnChanges(int isolation) {
        // given
        open(5000);
        autocommit(db, "CREATE TABLE p (id INT PRIMARY KEY, v INT)");
        autocommit(db, "CREATE TABLE c (id INT PRIMARY KEY, p_id INT, FOREIGN KEY (p_id) REFERENCES p (id) ON DELETE CASCADE)");
        autocommit(db, "CREATE TABLE g (id INT PRIMARY KEY, c_id INT, FOREIGN KEY (c_id) REFERENCES c (id) ON DELETE CASCADE)");
        autocommit(db, "INSERT INTO p (id, v) VALUES (1, 10), (2, 20)");
        autocommit(db, "INSERT INTO c (id, p_id) VALUES (11, 1), (12, 2)");
        autocommit(db, "INSERT INTO g (id, c_id) VALUES (111, 11), (112, 12)");
        Transaction tx = db.beginTransaction(isolation);
        List<String> before = rowsIn(tx);
        autocommit(db, "INSERT INTO p (id, v) VALUES (3, 30)");

        // when
        long idWhileReading = tx.getTxId();
        exec(db, tx, "DELETE FROM p WHERE id = 1");
        List<String> afterDelete = rowsIn(tx);
        exec(db, tx, "UPDATE p SET v = v + 1 WHERE id = 2");
        exec(db, tx, "INSERT INTO p (id, v) VALUES (4, 40)");
        exec(db, tx, "INSERT INTO c (id, p_id) VALUES (14, 4)");
        List<String> afterInsert = rowsIn(tx);
        long idWhileWriting = tx.getTxId();
        List<String> seenByOthers = rows(db, "SELECT id FROM g ORDER BY id");
        db.rollback(tx);

        // then
        boolean isRepeatable = isolation == Connection.TRANSACTION_REPEATABLE_READ;
        assertEquals(List.of("p1:10", "p2:20", "c11", "c12", "g111", "g112"), before);
        assertEquals(isRepeatable ? List.of("p2:20", "c12", "g112") : List.of("p2:20", "p3:30", "c12", "g112"), afterDelete);
        assertEquals(isRepeatable ? List.of("p2:21", "p4:40", "c12", "c14", "g112")
                : List.of("p2:21", "p3:30", "p4:40", "c12", "c14", "g112"), afterInsert);
        assertEquals(0L, idWhileReading);
        assertNotEquals(0L, idWhileWriting);
        assertEquals(List.of("111", "112"), seenByOthers);
        assertEquals(List.of("1:10", "2:20", "3:30"), rows(db, "SELECT id, v FROM p ORDER BY id"));
        assertEquals(List.of("11", "12"), rows(db, "SELECT id FROM c ORDER BY id"));
        assertEquals(List.of(), db.getTransactionManager().inspect().activeTxIds());
    }

    @Test
    @DisplayName("A row lock taken after reads belongs to that transaction and holds others back")
    void rowLockAfterReadHasOwner() {
        // given
        open(200);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction holder = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, holder, "SELECT * FROM t");

        // when
        exec(db, holder, "SELECT * FROM t WHERE id = 1 FOR UPDATE");
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> autocommit(db, "UPDATE t SET v = 11 WHERE id = 1"));
        db.commit(holder);
        autocommit(db, "UPDATE t SET v = 12 WHERE id = 1");

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, refused.getSqlState());
        assertEquals(List.of("1:12"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("A shared row lock taken by a transaction that is no writer yet belongs to it as well")
    void sharedRowLockOfReaderHasOwner() {
        // given
        open(200);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction holder = db.beginTransaction();

        // when
        db.acquireRowLock(holder, "t", pkRid(db, "t", 1), RowLockMode.SHARED);
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> autocommit(db, "UPDATE t SET v = 11 WHERE id = 1"));
        db.rollback(holder);
        autocommit(db, "UPDATE t SET v = 12 WHERE id = 1");

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, refused.getSqlState());
        assertEquals(List.of("1:12"), rows(db, "SELECT id, v FROM t"));
    }

    @Test
    @DisplayName("Every reader sees the same total, by scan and by index, while money moves between rows that change their slots")
    void totalStaysWhileRowsMove() throws Exception {
        // given
        open(20_000);
        autocommit(db, "CREATE TABLE acc (id INT PRIMARY KEY, grp INT, v INT)");
        autocommit(db, "CREATE INDEX acc_grp ON acc (grp)");
        for (int id = 0; id < ACCOUNTS; id++) {
            autocommit(db, "INSERT INTO acc (id, grp, v) VALUES (" + id + ", " + id % 3 + ", 1000)");
        }
        AtomicBoolean isDone = new AtomicBoolean();
        List<String> failures = Collections.synchronizedList(new ArrayList<>());
        List<Future<?>> writers = new ArrayList<>();
        List<Future<List<String>>> readers = new ArrayList<>();

        // when
        for (int thread = 0; thread < 3; thread++) {
            Random random = new Random(thread);
            writers.add(pool.submit(() -> {
                int done = 0;
                while (done < 400) {
                    int from = random.nextInt(ACCOUNTS - 1);
                    int to = from + 1 + random.nextInt(ACCOUNTS - 1 - from);
                    Transaction tx = db.beginTransaction();
                    int amount = random.nextInt(50);
                    try {
                        // lower id first, so writers never wait for each other in a circle
                        int found = exec(db, tx, "UPDATE acc SET v = v - " + amount + " WHERE id = " + from).getUpdateCount();
                        if (random.nextBoolean()) {
                            found += exec(db, tx, "UPDATE acc SET v = v + " + amount + ", grp = " + random.nextInt(3)
                                    + " WHERE id = " + to).getUpdateCount();
                        } else {
                            List<Value[]> old = exec(db, tx, "SELECT v FROM acc WHERE id = " + to + " FOR UPDATE").getRows();
                            for (Value[] row : old) {
                                int moved = Integer.parseInt(row[0].asString()) + amount;
                                exec(db, tx, "DELETE FROM acc WHERE id = " + to);
                                exec(db, tx, "INSERT INTO acc (id, grp, v) VALUES (" + to + ", " + random.nextInt(3) + ", " + moved + ")");
                                found++;
                            }
                        }
                        if (found < 2) {
                            // the row it waited for was replaced by a new one that its statement does not see
                            db.rollback(tx);
                            continue;
                        }
                    } catch (RuntimeException e) {
                        failures.add(from + " to " + to + ": " + e);
                        db.rollback(tx);
                        return;
                    }
                    if (random.nextInt(5) == 0) {
                        db.rollback(tx);
                    } else {
                        db.commit(tx);
                    }
                    done++;
                }
            }));
        }
        for (int thread = 0; thread < 4; thread++) {
            boolean isRepeatable = thread % 2 == 0;
            Random random = new Random(100 + thread);
            readers.add(pool.submit(() -> {
                List<String> wrong = new ArrayList<>();
                int reads = 0;
                while (!isDone.get()) {
                    Transaction tx = db.beginTransaction(isRepeatable ? Connection.TRANSACTION_REPEATABLE_READ
                            : Connection.TRANSACTION_READ_COMMITTED);
                    check(tx, "SELECT COUNT(*), SUM(v) FROM acc", wrong);
                    check(tx, "SELECT COUNT(*), SUM(v) FROM acc WHERE id >= 0", wrong);
                    check(tx, "SELECT COUNT(*), SUM(v) FROM acc WHERE grp IN (0, 1, 2)", wrong);
                    if (isRepeatable) {
                        int id = random.nextInt(ACCOUNTS);
                        String sql = "SELECT v, grp FROM acc WHERE id = " + id;
                        String first = text(exec(db, tx, sql));
                        String second = text(exec(db, tx, sql));
                        if (first.isEmpty() || !first.equals(second)) {
                            wrong.add(id + ": " + first + " then " + second);
                        }
                    }
                    db.commit(tx);
                    reads++;
                }
                if (reads < 20) {
                    wrong.add("only " + reads + " rounds");
                }
                return wrong;
            }));
        }
        try {
            for (Future<?> writer : writers) {
                writer.get(60, TimeUnit.SECONDS);
            }
        } finally {
            isDone.set(true);
        }

        // then
        assertEquals(List.of(), failures);
        for (Future<List<String>> reader : readers) {
            assertEquals(List.of(), reader.get(20, TimeUnit.SECONDS));
        }
        assertEquals(List.of(ACCOUNTS + ":" + ACCOUNTS * 1000), rows(db, "SELECT COUNT(*), SUM(v) FROM acc"));
        db.runMvccGc();
        assertEquals(List.of(), db.getVersionStore().findVersionedRows("acc"));
        assertEquals(0, db.getTransactionManager().inspect().openSnapshotCount());
    }

    @Test
    @DisplayName("ALTER TABLE gets its turn although queries on the table overlap without a break")
    void alterTableBesideOverlappingQueries() throws Exception {
        // given
        open(4000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        for (int from = 0; from < 20_000; from += 1000) {
            StringBuilder values = new StringBuilder();
            for (int id = from; id < from + 1000; id++) {
                values.append(id == from ? "" : ", ").append("(").append(id).append(", ").append(id % 7).append(")");
            }
            autocommit(db, "INSERT INTO t (id, v) VALUES " + values);
        }
        AtomicBoolean isDone = new AtomicBoolean();
        List<Future<Integer>> readers = new ArrayList<>();
        for (int thread = 0; thread < 8; thread++) {
            readers.add(pool.submit(() -> {
                int reads = 0;
                while (!isDone.get()) {
                    assertEquals(7, autocommit(db, "SELECT v, COUNT(*) FROM t GROUP BY v").getRows().size());
                    reads++;
                }
                return reads;
            }));
        }
        Thread.sleep(200);

        // when
        try {
            autocommit(db, "ALTER TABLE t ADD COLUMN w INT DEFAULT 5");
            autocommit(db, "ALTER TABLE t DROP COLUMN w");
            autocommit(db, "ALTER TABLE t ADD COLUMN x INT DEFAULT 6");
        } finally {
            isDone.set(true);
        }

        // then
        int reads = 0;
        for (Future<Integer> reader : readers) {
            reads += reader.get(20, TimeUnit.SECONDS);
        }
        assertTrue(reads > 0);
        assertEquals(List.of("20000:120000"), rows(db, "SELECT COUNT(*), SUM(x) FROM t"));
    }

    @Test
    @DisplayName("A query with a short time limit ends with 57014 while a waiting ALTER TABLE holds it back")
    void shortLimitBesideWaitingAlterTable() throws Exception {
        // given
        open(20_000);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, v INT)");
        autocommit(db, "INSERT INTO t (id, v) VALUES (1, 10)");
        Transaction longQuery = db.beginTransaction();
        db.beginStatement(longQuery);
        db.acquireStatementReadLock(longQuery, "t");
        AtomicReference<Thread> altering = new AtomicReference<>();
        Future<QueryResult> alter = pool.submit(() -> {
            altering.set(Thread.currentThread());
            return autocommit(db, "ALTER TABLE t ADD COLUMN w INT DEFAULT 5");
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (altering.get() == null || altering.get().getState() != Thread.State.TIMED_WAITING) {
            assertTrue(!alter.isDone() && System.nanoTime() < deadline, "it never waited");
            Thread.sleep(1);
        }
        Transaction query = db.beginTransaction();

        // when: well within the 5 s for which the ALTER TABLE holds others back
        query.setLimit(new StatementLimit(100));
        SeonSqlException stopped = assertThrows(SeonSqlException.class, () -> exec(db, query, "SELECT * FROM t"));
        query.setLimit(StatementLimit.NONE);
        db.endStatement(longQuery, true);
        db.commit(longQuery);
        alter.get(20, TimeUnit.SECONDS);
        String after = text(exec(db, query, "SELECT id, v, w FROM t"));
        db.commit(query);

        // then
        assertEquals(SqlState.QUERY_CANCELED, stopped.getSqlState());
        assertEquals("1:10:5;", after);
    }

    private void open(long lockTimeoutMs) {
        System.setProperty("seonsql.lockTimeoutMs", Long.toString(lockTimeoutMs));
        db = new SeonDatabase("read-tx-" + UUID.randomUUID(), dir.resolve("db"), 64);
    }

    private void check(Transaction tx, String sql, List<String> wrong) {
        String seen = text(exec(db, tx, sql));
        if (!seen.equals(ACCOUNTS + ":" + ACCOUNTS * 1000 + ";")) {
            wrong.add(sql + " -> " + seen);
        }
    }

    private List<String> rowsIn(Transaction tx) {
        List<String> all = new ArrayList<>();
        exec(db, tx, "SELECT id, v FROM p ORDER BY id").getRows()
                .forEach(row -> all.add("p" + row[0].asString() + ":" + row[1].asString()));
        exec(db, tx, "SELECT id FROM c ORDER BY id").getRows().forEach(row -> all.add("c" + row[0].asString()));
        exec(db, tx, "SELECT id FROM g ORDER BY id").getRows().forEach(row -> all.add("g" + row[0].asString()));
        return all;
    }

    private static String text(QueryResult result) {
        StringBuilder text = new StringBuilder();
        result.getRows().forEach(row -> {
            for (int i = 0; i < row.length; i++) {
                text.append(i == 0 ? "" : ":").append(row[i].asString());
            }
            text.append(";");
        });
        return text.toString();
    }
}
