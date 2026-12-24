package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.TableMetadata;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableHeapFreeSpaceTest {
    private static final int POOL_SIZE = 8;
    private static final int MAX_PAGES_PER_INSERT = 4;

    private final CountingDisk disk = new CountingDisk();
    private final TableMetadata table = new TableMetadata("t", List.of(), List.of(), List.of(), List.of(), List.of(), 1);
    private final BufferPoolManager buffer = new BufferPoolManager(disk, POOL_SIZE);
    private final TableHeap heap = new TableHeap(buffer, table);

    @Test
    @DisplayName("An insert reads a few pages at most, however many pages the table has")
    void insertReadsFewPages() {
        // given
        for (int i = 0; i < 300; i++) {
            heap.insert(new byte[3000]);
        }
        assertEquals(300, table.pageCount());

        // when
        int most = 0;
        for (int i = 0; i < 50; i++) {
            disk.reads.set(0);
            heap.insert(new byte[2000]);
            most = Math.max(most, disk.reads.get());
        }

        // then
        assertTrue(most <= MAX_PAGES_PER_INSERT, "pages read by one insert: " + most);
        assertEquals(325, table.pageCount(), "two rows of 2000 bytes share a page");
    }

    @Test
    @DisplayName("Rows of mixed lengths fill the room that longer rows left behind")
    void shortRowsFillRoomLeftByLongRows() {
        // given
        for (int i = 0; i < 100; i++) {
            heap.insert(new byte[3000]);
        }

        // when
        for (int i = 0; i < 200; i++) {
            heap.insert(new byte[500]);
        }

        // then
        assertEquals(100, table.pageCount());
    }

    @Test
    @DisplayName("Room of freed slots is used again, also by a heap that has to learn it from the pages")
    void freedRoomIsUsedAgain() {
        // given
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            rids.add(heap.insert(new byte[900]));
        }
        int pages = table.pageCount();
        for (int i = 0; i < 400; i += 2) {
            assertTrue(heap.deletePhysical(rids.get(i)));
        }

        // when
        for (int i = 0; i < 100; i++) {
            heap.insert(new byte[900]);
        }
        buffer.flushAll();
        TableHeap reopened = new TableHeap(new BufferPoolManager(disk, POOL_SIZE), table);
        int rowsBefore = reopened.scanAll(true).size();
        for (int i = 0; i < 100; i++) {
            reopened.insert(new byte[900]);
        }

        // then
        assertEquals(300, rowsBefore);
        assertEquals(pages, table.pageCount());
        assertEquals(400, reopened.scanAll().size());
    }

    @Test
    @DisplayName("Remembered pages that left the table never take a row and cost an insert only a few reads")
    void droppedPagesTakeNoRows() {
        // given
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            rids.add(heap.insert(new byte[3500]));
        }
        rids.forEach(heap::deletePhysical);
        table.resetTo(10, 1);
        Set<Integer> kept = new HashSet<>(table.getPageIds());

        // when
        Set<Integer> used = new HashSet<>();
        int most = 0;
        for (int i = 0; i < 40; i++) {
            disk.reads.set(0);
            RecordId rid = heap.insert(new byte[3500]);
            most = Math.max(most, disk.reads.get());
            used.add(rid.pageId());
            assertNotNull(heap.read(rid));
        }

        // then
        assertTrue(most <= MAX_PAGES_PER_INSERT, "pages read by one insert: " + most);
        assertEquals(40, used.size());
        assertEquals(new HashSet<>(table.getPageIds()), union(kept, used));
        assertEquals(40, heap.scanAll().size());
    }

    @Test
    @DisplayName("Remembered pages that left the table do not hide the room of the pages behind them")
    void droppedPagesDoNotHideRoom() {
        // given
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            rids.add(heap.insert(new byte[3500]));
        }
        rids.forEach(heap::deletePhysical);
        for (int i = 0; i < 60; i += 2) {
            table.removePageId(rids.get(i).pageId());
        }
        List<Integer> kept = table.getPageIds();

        // when
        for (int i = 0; i < 30; i++) {
            heap.insert(new byte[3500]);
        }

        // then
        assertEquals(30, kept.size());
        assertEquals(kept, table.getPageIds());
        assertEquals(30, heap.scanAll().size());
    }

    @Test
    @DisplayName("Threads that insert and free rows at once lose no row and leave no page almost empty")
    void concurrentInsertsAndDeletes() throws Exception {
        // given
        int threads = 8;
        int rowsPerThread = 1000;
        TableHeap shared = new TableHeap(new BufferPoolManager(disk, 64), table);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        Set<RecordId> kept = Collections.synchronizedSet(new HashSet<>());

        // when
        try {
            List<Callable<Void>> work = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                byte tag = (byte) (t + 1);
                work.add(() -> {
                    for (int i = 0; i < rowsPerThread; i++) {
                        byte[] row = new byte[300];
                        row[0] = tag;
                        RecordId rid = shared.insert(row);
                        assertEquals(tag, shared.read(rid)[0]);
                        if (i % 2 == 0) {
                            assertTrue(shared.deletePhysical(rid));
                        } else {
                            assertTrue(kept.add(rid), "slot given out twice: " + rid);
                        }
                    }
                    return null;
                });
            }
            for (Future<Void> done : pool.invokeAll(work, 60, TimeUnit.SECONDS)) {
                done.get();
            }
        } finally {
            pool.shutdownNow();
        }

        // then
        Set<RecordId> found = new HashSet<>();
        shared.scanAll().forEach(row -> found.add(row.rid()));
        assertEquals(kept, found);
        int rowsPerPage = (DiskManager.PAGE_SIZE - SlottedPage.HEADER_SIZE) / (300 + SlottedPage.SLOT_SIZE);
        int fullPages = kept.size() / rowsPerPage;
        assertTrue(table.pageCount() <= fullPages + 2 * threads, table.pageCount() + " pages for " + fullPages + " full ones");
    }

    private static Set<Integer> union(Set<Integer> a, Set<Integer> b) {
        Set<Integer> all = new HashSet<>(a);
        all.addAll(b);
        return all;
    }

    private static final class CountingDisk implements DiskManager {
        private final MemoryDiskManager disk = new MemoryDiskManager();
        private final AtomicInteger reads = new AtomicInteger();

        @Override
        public byte[] readPage(int pageId) {
            reads.incrementAndGet();
            return disk.readPage(pageId);
        }

        @Override
        public void writePage(int pageId, byte[] data) {
            disk.writePage(pageId, data);
        }

        @Override
        public int allocatePage() {
            return disk.allocatePage();
        }

        @Override
        public int getTotalPageCount() {
            return disk.getTotalPageCount();
        }

        @Override
        public void sync() {
            disk.sync();
        }

        @Override
        public void close() {
            disk.close();
        }
    }
}
