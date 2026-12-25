package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.Transaction;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.StringJoiner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VisibleRowsTest {
    private static final int ROWS = 1500;

    private final SeonDatabase db = new SeonDatabase("visible", null, 2000);

    @AfterEach
    void tearDown() {
        db.close();
    }

    private void createTable() {
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, v VARCHAR(5000))");
        StringJoiner values = new StringJoiner(", ");
        for (int id = 0; id < ROWS; id++) {
            values.add("(" + id + ", 1, 'ORD-2026-" + id + "')");
        }
        autocommit(db, "INSERT INTO t (id, n, v) VALUES " + values);
    }

    private List<String> read(VisibleRows rows) {
        List<String> read = new ArrayList<>();
        while (rows.next()) {
            RowReader row = rows.row();
            read.add(row.longValue(0) + ":" + row.value(2).asString().length() + "@" + rows.rid().slotId());
        }
        return read;
    }

    @Test
    @DisplayName("A page and a list of rids give what the snapshot sees: old versions, own changes, long rows, no rows of others")
    void rowsOfSnapshot() {
        // given
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, n INT, v VARCHAR(5000))");
        autocommit(db, "INSERT INTO t (id, n, v) VALUES (1, 1, 'a'), (2, 1, '" + "b".repeat(4500)
                + "'), (3, 1, 'ccc'), (4, 1, 'dddd')");
        TableMetadata meta = db.getCatalog().getTable("t");
        int pageId = meta.lastPageId();
        Transaction old = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, old, "SELECT id FROM t");
        autocommit(db, "DELETE FROM t WHERE id = 1");
        autocommit(db, "UPDATE t SET v = 'changed' WHERE id = 3");
        Transaction own = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, own, "INSERT INTO t (id, n, v) VALUES (5, 1, 'own')");
        List<RecordId> rids = Stream.of(3, 1, 77, 0).map(slotId -> new RecordId(pageId, slotId)).toList();

        // when
        VisibleRows oldRows = db.openRows(meta, old.getTxSnapshot());
        oldRows.loadPage(pageId);
        List<String> oldPage = read(oldRows);
        int next = oldRows.loadRows(rids, 0);
        List<String> oldRids = read(oldRows);
        VisibleRows ownRows = db.openRows(meta, own.getTxSnapshot());
        ownRows.loadPage(pageId);
        List<String> ownPage = read(ownRows);

        // then
        assertEquals(List.of("1:1@0", "2:4500@1", "3:3@2", "4:4@3"), oldPage);
        assertEquals(rids.size(), next);
        assertEquals(List.of("4:4@3", "2:4500@1", "1:1@0"), oldRids);
        assertEquals(List.of("2:4500@1", "4:4@3", "3:7@4", "5:3@5"), ownPage);
        db.commit(old);
        db.commit(own);
    }

    @Test
    @DisplayName("Changes made while the rows of a page are read do not change which of them are read")
    void pageIsSettledWhenLoaded() {
        // given
        createTable();
        TableMetadata meta = db.getCatalog().getTable("t");
        Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
        exec(db, tx, "SELECT id FROM t WHERE id = 0");
        VisibleRows rows = db.openRows(meta, tx.getTxSnapshot());
        rows.loadPage(meta.getPageIds().get(0));
        assertTrue(rows.next());

        // when
        exec(db, tx, "DELETE FROM t");

        // then
        List<String> rest = read(rows);
        rows.loadPage(meta.getPageIds().get(0));
        assertTrue(rest.size() > 50, "precondition: the page has many rows");
        assertEquals(List.of(), read(rows));
        db.rollback(tx);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    @DisplayName("Every snapshot sees the same number of rows while others insert, delete, update, roll back and collect garbage")
    void rowCountOfSnapshotNeverChanges() throws Exception {
        // given
        createTable();
        TableMetadata meta = db.getCatalog().getTable("t");
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicInteger commits = new AtomicInteger();
        ExecutorService pool = Executors.newCachedThreadPool();
        List<Future<?>> writers = new ArrayList<>();
        for (int w = 0; w < 3; w++) {
            int writer = w;
            writers.add(pool.submit(() -> {
                Random random = new Random(writer);
                List<Integer> ids = new ArrayList<>();
                for (int id = writer; id < ROWS; id += 3) {
                    ids.add(id);
                }
                int nextId = ROWS + writer;
                while (!isDone.get()) {
                    Transaction tx = db.beginTransaction();
                    Collections.shuffle(ids, random);
                    List<Integer> changed = new ArrayList<>(ids);
                    for (int i = 0; i < 1 + random.nextInt(20); i++) {
                        String value = "'ORD-2026-" + "z".repeat(random.nextInt(50) == 0 ? 4500 : random.nextInt(40)) + "'";
                        if (random.nextBoolean()) {
                            exec(db, tx, "UPDATE t SET v = " + value + " WHERE id = " + changed.get(i));
                            continue;
                        }
                        exec(db, tx, "DELETE FROM t WHERE id = " + changed.get(i));
                        exec(db, tx, "INSERT INTO t (id, n, v) VALUES (" + nextId + ", 1, " + value + ")");
                        changed.set(i, nextId);
                        nextId += 3;
                        try {
                            exec(db, tx, "INSERT INTO t (id, n, v) VALUES (" + nextId + ", 1, 'x'), ("
                                    + changed.get(i) + ", 1, 'dup')");
                        } catch (SeonSqlException expected) {
                            // the statement is undone, the transaction goes on
                        }
                    }
                    if (random.nextInt(3) == 0) {
                        db.rollback(tx);
                    } else {
                        db.commit(tx);
                        commits.incrementAndGet();
                        ids.clear();
                        ids.addAll(changed);
                    }
                    if (random.nextInt(5) == 0) {
                        db.runMvccGc();
                    }
                }
                return null;
            }));
        }

        // when
        int snapshots = 0;
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < end || commits.get() < 50) {
                assertTrue(writers.stream().noneMatch(Future::isDone), "a writer failed");
                Transaction tx = db.beginTransaction(Connection.TRANSACTION_REPEATABLE_READ);
                exec(db, tx, "SELECT id FROM t WHERE id = -1");
                VisibleRows rows = db.openRows(meta, tx.getTxSnapshot());
                List<RecordId> rids = new ArrayList<>();
                List<Integer> pageIds = meta.getPageIds();
                long sum = 0;
                for (int pageId : pageIds) {
                    rows.loadPage(pageId);
                    while (rows.next()) {
                        sum += rows.row().longValue(1);
                        assertTrue(rows.row().value(2).asString().startsWith("ORD-2026-"));
                        rids.add(rows.rid());
                    }
                }

                // then
                assertEquals(ROWS, sum, "snapshot " + snapshots);
                int again = 0;
                for (int next = 0; next < rids.size(); ) {
                    next = rows.loadRows(rids, next);
                    while (rows.next()) {
                        again++;
                    }
                }
                assertEquals(ROWS, again, "snapshot " + snapshots);
                Collections.shuffle(rids);
                int alone = 0;
                for (int next = 0; next < rids.size(); ) {
                    next = rows.loadRows(rids, next);
                    while (rows.next()) {
                        alone += rows.row().value(2).asString().startsWith("ORD-2026-") ? 1 : 0;
                    }
                }
                assertEquals(ROWS, alone, "snapshot " + snapshots);
                for (String where : List.of("n = 1", "n = 1 AND id >= 0", "id >= 0", "v LIKE 'ORD-2026-%'")) {
                    Value[] counted = exec(db, tx, "SELECT COUNT(*), SUM(n), COUNT(v) FROM t WHERE " + where).getRows().get(0);
                    for (Value v : counted) {
                        assertEquals(ROWS, v.asInt(), where + " in snapshot " + snapshots);
                    }
                }
                int decoded = 0;
                for (int pageId : pageIds) {
                    rows.loadPage(pageId);
                    while (rows.next()) {
                        decoded += RowCodec.decode(rows.row().standalone(), meta.getColumns())[1].asInt();
                    }
                }
                assertEquals(ROWS, decoded, "snapshot " + snapshots);
                db.commit(tx);
                snapshots++;
            }
        } finally {
            isDone.set(true);
            for (Future<?> writer : writers) {
                writer.get(30, TimeUnit.SECONDS);
            }
            pool.shutdown();
        }
        assertTrue(snapshots > 10, snapshots + " snapshots");
        db.runMvccGc();
        db.runMvccGc();
        assertEquals(db.getVersionStore().copyTable("t").isEmpty(), db.getVersionStore().hasNoVersions("t"));
        assertEquals(List.of(String.valueOf(ROWS)), rows(db, "SELECT COUNT(v) FROM t"));
    }
}
