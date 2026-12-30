package com.seon.seonsql.tx;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.storage.BufferPoolManager;
import com.seon.seonsql.storage.HeapCursor;
import com.seon.seonsql.storage.MemoryDiskManager;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.tx.MvccVersionStore.VersionNode;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.AbstractSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MvccVersionStoreTest {
    private final MvccVersionStore store = new MvccVersionStore();
    private final TransactionManager transactions = new TransactionManager();

    @Test
    @DisplayName("The counters say that there are no versions exactly while there are none, whatever added and removed them")
    void countersFollowVersions() {
        Random random = new Random(21);
        int emptyTimes = 0;
        for (int step = 0; step < 200_000; step++) {
            // when
            changeRandomly(random, 1 + random.nextInt(3));
            if (random.nextInt(50) == 0) {
                store.findVersionedRows("t").forEach(rid -> store.removeEntry("T", rid));
            }

            // then
            boolean isEmpty = store.copyTable("t").isEmpty();
            assertEquals(isEmpty, store.hasNoVersions("t"), "step " + step);
            emptyTimes += isEmpty ? 1 : 0;
        }
        assertTrue(emptyTimes > 1000, "precondition: the last version went " + emptyTimes + " times");
    }

    @Test
    @DisplayName("A version that is there all the time is never missed while others of its page come and go in many threads")
    void lastingVersionIsAlwaysCounted() throws Exception {
        // given
        store.recordInsert("t", new RecordId(1, 99), 1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> changes = new ArrayList<>();

        // when
        for (int thread = 0; thread < 4; thread++) {
            int seed = thread;
            changes.add(pool.submit(() -> {
                Random random = new Random(seed);
                for (int i = 0; i < 200_000; i++) {
                    RecordId rid = new RecordId(1 + 256 * random.nextInt(2), random.nextInt(3));
                    switch (random.nextInt(4)) {
                        case 0 -> store.recordInsert("t", rid, 1);
                        case 1 -> store.recordDelete("t", rid, 1, null);
                        case 2 -> store.undoLatest("t", rid, 1);
                        default -> store.removeEntry("t", rid);
                    }
                }
            }));
        }
        int checks = 0;
        while (changes.stream().anyMatch(change -> !change.isDone())) {
            assertFalse(store.hasNoVersions("t"));
            checks++;
        }
        pool.shutdown();
        for (Future<?> change : changes) {
            change.get();
        }

        // then
        assertTrue(checks > 0);
        store.findVersionedRows("t").forEach(rid -> store.removeEntry("t", rid));
        assertTrue(store.hasNoVersions("t"));
    }

    @Test
    @DisplayName("Each row of a page answers with its own last change, in whatever order the slots come and go")
    void versionsFollowModel() {
        Random random = new Random(26);
        Map<Integer, VersionNode> model = new TreeMap<>();
        for (int step = 0; step < 50_000; step++) {
            // when
            int slotId = random.nextInt(200);
            RecordId rid = new RecordId(7, slotId);
            long txId = 1 + random.nextInt(3);
            VersionNode head = model.get(slotId);
            switch (random.nextInt(5)) {
                case 0 -> {
                    store.recordInsert("t", rid, txId);
                    model.put(slotId, new VersionNode(txId, false, null, null));
                }
                case 1 -> {
                    if (head == null || !head.deleted()) {
                        RecordId next = random.nextBoolean() ? null : new RecordId(Integer.MAX_VALUE, random.nextInt(2048));
                        store.recordDelete("t", rid, txId, next);
                        model.put(slotId, new VersionNode(txId, true, next, head == null ? new VersionNode(0, false, null, null) : head));
                    }
                }
                case 2, 3 -> {
                    store.undoLatest("t", rid, txId);
                    if (head != null && head.txId() == txId) {
                        boolean isAnyLeft = head.deleted() && head.prev().txId() != 0;
                        model.compute(slotId, (k, undone) -> isAnyLeft ? undone.prev() : null);
                    }
                }
                default -> {
                    store.removeEntry("t", rid);
                    model.remove(slotId);
                }
            }

            // then
            assertEquals(model.get(slotId), store.getHead("t", rid), "step " + step);
            if (step % 500 == 0) {
                assertEquals(List.copyOf(model.keySet()), store.findVersionedRows("t").stream().map(RecordId::slotId).toList());
                model.forEach((slot, version) -> assertEquals(version, store.getHead("t", new RecordId(7, slot))));
            }
        }
    }

    @Test
    @DisplayName("While a snapshot stays open each commit looks at one waiting commit only, and all of them go once it is closed")
    void openSnapshotCostsEachCommitTheSame() {
        // given
        long reader = transactions.begin();
        Snapshot open = transactions.takeSnapshot(reader);
        int[] asked = new int[1];
        List<RecordId> freed = new ArrayList<>();

        // when
        for (int i = 0; i < 10_000; i++) {
            RecordId old = new RecordId(i / 100, i % 100);
            commitUpdate(old, new RecordId(1000 + i / 100, i % 100));
            assertFalse(store.collectGarbage(txId -> {
                asked[0]++;
                return transactions.isVisibleToAllSnapshots(txId);
            }, (table, dead) -> freed.add(dead), transactions));
        }

        // then
        assertTrue(asked[0] <= 20_000, asked[0] + " questions");
        assertEquals(List.of(), freed);
        transactions.releaseSnapshot(open);
        assertTrue(store.collectGarbage(transactions::isVisibleToAllSnapshots, (table, dead) -> freed.add(dead), transactions));
        assertEquals(10_000, Set.copyOf(freed).size());
        assertEquals(10_000, freed.size());
        store.dropFreedSlots(transactions.safeGcHorizon());
        assertFalse(store.hasNoVersions("t"), "the reader began before the slots were freed");
        transactions.markAborted(reader);
        store.dropFreedSlots(transactions.safeGcHorizon());
        assertTrue(store.hasNoVersions("t"));
        assertEquals(List.of(), store.findPending());
    }

    @Test
    @DisplayName("A reader without an id never sees a slot it knows from before the delete, neither freed nor used again")
    void freedSlotStaysHiddenFromOlderReader() throws Exception {
        // given
        TableMetadata meta = new TableMetadata("t", List.of(RandomRows.column(DataType.INT, 0)), List.of(), List.of(), List.of(), List.of(), 1);
        TableHeap heap = new TableHeap(new BufferPoolManager(new MemoryDiskManager(), 4), meta);
        RecordId rid = heap.insert(RowCodec.encode(new Value[] {Value.ofInt(1)}, meta.getColumns()));
        HeapCursor known = heap.newCursor(new RowReader());
        known.loadRows(List.of(rid), 0);
        long deleter = transactions.begin();
        store.recordDelete("t", rid, deleter, null);
        transactions.markCommitted(deleter);
        RowChanges deleted = new RowChanges();
        deleted.add("T", rid, true);
        store.addCommitted(deleter, deleted, Set.of());
        List<RecordId> freed = new ArrayList<>();

        // when
        Snapshot reader = transactions.takeSnapshot(0L);
        assertTrue(store.collectGarbage(transactions::isVisibleToAllSnapshots, (table, dead) -> freed.add(dead), transactions));
        store.dropFreedSlots(transactions.safeGcHorizon());
        boolean isHiddenOnceFreed = store.findHidden("t", known, reader)[0];
        long inserter = transactions.begin();
        store.recordInsert("t", rid, inserter);
        boolean isHiddenWhileInserted = store.findHidden("t", known, reader)[0];
        transactions.markCommitted(inserter);
        store.addCommitted(inserter, changes(rid, null), Set.of());
        store.collectGarbage(transactions::isVisibleToAllSnapshots, (table, dead) -> freed.add(dead), transactions);
        store.dropFreedSlots(transactions.safeGcHorizon());
        boolean isHiddenOnceCommitted = store.findHidden("t", known, reader)[0];
        transactions.releaseSnapshot(reader);
        store.collectGarbage(transactions::isVisibleToAllSnapshots, (table, dead) -> freed.add(dead), transactions);
        store.dropFreedSlots(transactions.safeGcHorizon());

        // then
        assertEquals(List.of(rid), freed);
        assertTrue(isHiddenOnceFreed);
        assertTrue(isHiddenWhileInserted);
        assertTrue(isHiddenOnceCommitted);
        assertTrue(store.hasNoVersions("t"), "nothing may stay once the reader is gone");
    }

    @Test
    @DisplayName("A deleted row that is locked keeps the WAL, does not hold up others and is freed at the next try")
    void lockedRowIsTriedAgain() {
        // given
        RecordId locked = new RecordId(1, 0);
        RecordId other = new RecordId(1, 1);
        commitUpdate(locked, new RecordId(2, 0));
        commitUpdate(other, new RecordId(2, 1));
        List<RecordId> freed = new ArrayList<>();

        // when
        boolean isAllFreed = store.collectGarbage(tx -> true, (table, dead) -> !dead.equals(locked) && freed.add(dead), transactions);

        // then
        assertFalse(isAllFreed);
        assertEquals(List.of(other), freed);
        assertTrue(store.getHead("t", locked).deleted());
        assertTrue(store.collectGarbage(tx -> true, (table, dead) -> freed.add(dead), transactions));
        assertEquals(List.of(other, locked), freed);
        store.dropFreedSlots(Long.MAX_VALUE);
        assertTrue(store.hasNoVersions("t"));
        assertEquals(List.of(), store.findPending());
    }

    @Test
    @DisplayName("A deleted row that is locked stays hidden when DDL forgets the freed slots, and also where DDL moves it")
    void lockedRowStaysHiddenThroughDdl() {
        // given
        RecordId locked = new RecordId(1, 0);
        RecordId replacement = new RecordId(2, 0);
        commitUpdate(locked, replacement);
        commitUpdate(new RecordId(1, 1), new RecordId(2, 1));
        assertFalse(store.collectGarbage(tx -> true, (table, dead) -> !dead.equals(locked), transactions));

        // when
        store.dropFreedSlots("T");

        // then
        assertEquals(List.of(locked), store.findVersionedRows("t"));
        assertEquals(new VersionNode(0, true, replacement, null), store.getHead("t", locked));

        // when
        RecordId moved = new RecordId(3, 5);
        RecordId movedReplacement = new RecordId(3, 6);
        long ddl = transactions.begin();
        store.rewriteTable("t", Map.of(locked, moved, replacement, movedReplacement));
        transactions.markCommitted(ddl);
        store.addCommitted(ddl, new RowChanges(), Set.of("t"));

        // then
        assertEquals(List.of(moved), store.findVersionedRows("t"));
        assertEquals(new VersionNode(0, true, movedReplacement, null), store.getHead("t", moved));
        List<RecordId> freed = new ArrayList<>();
        assertTrue(store.collectGarbage(tx -> true, (table, dead) -> freed.add(dead), transactions));
        assertEquals(List.of(moved), freed);
    }

    @Test
    @DisplayName("After a failure while a row is freed the same rows are offered again")
    void failureLosesNothing() {
        // given
        commitUpdate(new RecordId(1, 0), new RecordId(2, 0));
        commitUpdate(new RecordId(1, 1), new RecordId(2, 1));

        // when
        assertThrows(IllegalStateException.class, () -> store.collectGarbage(tx -> true, (table, dead) -> {
            throw new IllegalStateException();
        }, transactions));

        // then
        List<RecordId> freed = new ArrayList<>();
        assertTrue(store.collectGarbage(tx -> true, (table, dead) -> freed.add(dead), transactions));
        assertEquals(List.of(new RecordId(1, 0), new RecordId(1, 1)), freed);
    }

    @Test
    @DisplayName("An insert that an undone delete uncovers goes too, whether its turn came before or after the undo")
    void uncoveredInsertGoes() {
        for (boolean isTurnBeforeUndo : new boolean[] {true, false}) {
            // given
            RecordId rid = new RecordId(1, 0);
            long inserter = transactions.begin();
            store.recordInsert("t", rid, inserter);
            transactions.markCommitted(inserter);
            store.addCommitted(inserter, changes(rid, null), Set.of());
            long deleter = transactions.begin();
            store.recordDelete("t", rid, deleter, null);

            // when
            if (isTurnBeforeUndo) {
                store.collectGarbage(tx -> tx == inserter, (table, dead) -> true, transactions);
            }
            store.undoLatest("t", rid, deleter);
            transactions.markAborted(deleter);
            store.collectGarbage(tx -> tx == inserter, (table, dead) -> true, transactions);

            // then
            assertTrue(store.hasNoVersions("t"), "turn before undo: " + isTurnBeforeUndo);
            assertEquals(List.of(), store.findPending());
        }
    }

    @Test
    @DisplayName("While a reader still judges what it sees of a page, a writer can change the page, and the reader does not see that")
    void judgingDoesNotHoldPage() {
        // given
        TableMetadata meta = new TableMetadata("t", List.of(RandomRows.column(DataType.INT, 0)), List.of(), List.of(), List.of(), List.of(), 1);
        TableHeap heap = new TableHeap(new BufferPoolManager(new MemoryDiskManager(), 4), meta);
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            rids.add(heap.insert(RowCodec.encode(new Value[] {Value.ofInt(i)}, meta.getColumns())));
        }
        int pageId = rids.getFirst().pageId();
        HeapCursor loneRow = heap.newCursor(new RowReader());
        loneRow.loadRows(rids.subList(0, 1), 0);
        HeapCursor wholePage = heap.newCursor(new RowReader());
        wholePage.loadPage(pageId);

        try (ExecutorService writer = Executors.newSingleThreadExecutor()) {
            for (HeapCursor rows : List.of(loneRow, wholePage)) {
                long running = transactions.begin();
                rids.forEach(rid -> store.recordInsert("t", rid, running));
                RecordId added = new RecordId(pageId, 99);
                Snapshot snapshot = new Snapshot(0L, new TransactionManager.View(running, running + 1, whenAsked(writer, () -> {
                    rids.forEach(rid -> store.undoLatest("t", rid, running));
                    store.recordInsert("t", added, running);
                })), transactions);

                // when
                boolean[] isHidden = store.findHidden("t", rows, snapshot);

                // then
                boolean[] all = new boolean[rows.size()];
                Arrays.fill(all, true);
                assertArrayEquals(all, isHidden);
                assertEquals(List.of(added), store.findVersionedRows("t"));
                store.removeEntry("t", added);
            }
        }
    }

    /** @return transactions in flight that hold up whoever looks one up until another thread has made the change */
    private static Set<Long> whenAsked(ExecutorService other, Runnable change) {
        return new AbstractSet<>() {
            @Override
            public boolean contains(Object txId) {
                Future<?> changed = other.submit(change);
                assertDoesNotThrow(() -> changed.get(5, TimeUnit.SECONDS), "the page is locked");
                return true;
            }

            @Override
            public Iterator<Long> iterator() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int size() {
                throw new UnsupportedOperationException();
            }
        };
    }

    private void commitUpdate(RecordId old, RecordId replacement) {
        long txId = transactions.begin();
        store.recordInsert("t", replacement, txId);
        store.recordDelete("t", old, txId, replacement);
        transactions.markCommitted(txId);
        store.addCommitted(txId, changes(replacement, old), Set.of());
    }

    private static RowChanges changes(RecordId inserted, RecordId deleted) {
        RowChanges changes = new RowChanges();
        changes.add("T", inserted, false);
        if (deleted != null) {
            changes.add("T", deleted, true);
        }
        return changes;
    }

    private void changeRandomly(Random random, long txId) {
        RecordId rid = new RecordId(random.nextInt(2) + 256 * random.nextInt(2), random.nextInt(2));
        switch (random.nextInt(11)) {
            case 0, 1 -> store.recordInsert("t", rid, txId);
            case 2 -> store.recordDelete("T", rid, txId, null);
            case 3 -> store.undoLatest("t", rid, txId);
            case 4 -> {
                store.markInsertUndone("t", rid, txId);
                store.retireUndoneInserts(changes(rid, null), txId, transactions);
            }
            case 5 -> store.dropFreedSlots(Long.MAX_VALUE);
            case 6 -> store.dropFreedSlots("t");
            case 7 -> store.removeEntry("t", rid);
            case 8 -> {
                store.removeEntry("t", rid);
                assertNull(store.getHead("t", rid));
            }
            case 9 -> {
                RowChanges all = new RowChanges();
                store.findVersionedRows("t").forEach(versioned -> all.add("t", versioned, true));
                store.addCommitted(txId, all, Set.of());
                assertTrue(store.collectGarbage(tx -> true, (table, dead) -> true, transactions));
            }
            default -> {
                Map<RecordId, RecordId> newRids = new HashMap<>();
                store.findVersionedRows("t").forEach(old -> {
                    if (random.nextInt(4) > 0) {
                        newRids.put(old, new RecordId(old.pageId() ^ 1, old.slotId()));
                    }
                });
                store.rewriteTable("t", newRids);
            }
        }
    }
}
