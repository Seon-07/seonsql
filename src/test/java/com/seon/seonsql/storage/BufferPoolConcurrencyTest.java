package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class BufferPoolConcurrencyTest {
    /** More than hash chains, so that most chains hold several. */
    private static final int FRAMES = 15;
    private static final int PAGES = 40;
    /** One less than frames, and more than most machines have cores, so that threads are stopped anywhere. */
    private static final int WORKERS = FRAMES - 1;

    private final UnreliableDisk disk = new UnreliableDisk();
    private final BufferPoolManager pool = new BufferPoolManager(disk, FRAMES);
    /** Changes made to each page, counted while its content is locked. */
    private final AtomicLongArray changes = new AtomicLongArray(PAGES);

    @Test
    @DisplayName("Threads that read, change, evict and flush pages of a small pool always see the page they asked for with its last change")
    void pagesKeepTheirLastChange() throws Exception {
        // given
        fillPages();
        AtomicInteger workers = new AtomicInteger(WORKERS);
        AtomicInteger failures = new AtomicInteger();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < WORKERS; t++) {
            Random random = new Random(t);
            tasks.add(() -> {
                try {
                    for (int i = 0; i < 40_000; i++) {
                        // half of the visits go to a few pages, which then stay in memory
                        int pageId = random.nextBoolean() ? random.nextInt(4) : random.nextInt(PAGES);
                        failures.addAndGet(visit(pageId, random.nextInt(3) == 0) ? 0 : 1);
                    }
                } finally {
                    workers.decrementAndGet();
                }
                return null;
            });
        }
        tasks.add(() -> {
            while (workers.get() > 0) {
                try {
                    pool.flushAll();
                } catch (SeonSqlException e) {
                    assertInjected(e);
                    failures.incrementAndGet();
                }
            }
            return null;
        });

        // when
        disk.failEvery = 50;
        runAll(tasks);
        disk.failEvery = 0;

        // then
        assertTrue(failures.get() > 100, "precondition: " + failures + " failed writes");
        for (int pageId = 0; pageId < PAGES; pageId++) {
            assertTrue(visit(pageId, false));
        }
        pool.flushAll();
        for (int pageId = 0; pageId < PAGES; pageId++) {
            assertContent(pageId, disk.readPage(pageId));
        }
        assertAllFramesAreFree();
    }

    @Test
    @DisplayName("A pool with fewer pins than frames never reports that all are pinned")
    void freeFrameIsFound() throws Exception {
        // given
        fillPages();
        List<Callable<Void>> tasks = new ArrayList<>();
        for (int t = 0; t < WORKERS; t++) {
            Random random = new Random(t);
            tasks.add(() -> {
                for (int i = 0; i < 300_000; i++) {
                    // as many pages as threads stay in memory, one more visit in 20 needs a frame for another page
                    int pageId = random.nextInt(20) == 0 ? random.nextInt(PAGES) : random.nextInt(FRAMES);
                    pool.fetchPage(pageId);
                    pool.unpinPage(pageId, false);
                }
                return null;
            });
        }

        // when
        runAll(tasks);

        // then
        assertEquals(FRAMES, pool.getCachedPageCount());
        assertAllFramesAreFree();
    }

    @Test
    @DisplayName("While all frames are pinned, a thread that needs one waits for it")
    void waitsForFrame() throws Exception {
        // given
        fillPages();
        for (int pageId = 0; pageId < FRAMES; pageId++) {
            pool.fetchPage(pageId);
        }

        // when: the pool waits for 100 ms only, so a machine that stands still that long needs another try
        BufferFrame fetched = null;
        for (int i = 0; i < 5 && fetched == null; i++) {
            FutureTask<BufferFrame> waiting = new FutureTask<>(() -> pool.fetchPage(FRAMES));
            Thread thread = new Thread(waiting);
            thread.start();
            while (thread.getState() != Thread.State.TIMED_WAITING && !waiting.isDone()) {
                Thread.onSpinWait();
            }
            boolean isEarly = waiting.isDone();
            pool.unpinPage(3, false);
            try {
                fetched = waiting.get();
                assertFalse(isEarly, "it got a frame while all were pinned");
            } catch (ExecutionException e) {
                pool.fetchPage(3);
            }
        }

        // then
        assertNotNull(fetched, "it never got the frame that became free");
        assertContent(FRAMES, fetched.getData());
        for (int pageId = 0; pageId <= FRAMES; pageId++) {
            if (pageId != 3) {
                pool.unpinPage(pageId, false);
            }
        }
        assertAllFramesAreFree();
    }

    @Test
    @DisplayName("A thread that finds no frame in time fails, and the pool goes on once a frame is free")
    void failsWithoutFrame() {
        // given
        fillPages();
        for (int pageId = 0; pageId < FRAMES; pageId++) {
            pool.fetchPage(pageId);
        }

        // when
        SeonSqlException failure = assertThrows(SeonSqlException.class, () -> pool.fetchPage(FRAMES));
        for (int pageId = 0; pageId < FRAMES; pageId++) {
            pool.unpinPage(pageId, false);
        }

        // then
        assertEquals("All buffer frames are pinned", failure.getMessage());
        assertTrue(visit(FRAMES, true));
        assertAllFramesAreFree();
    }

    /** All frames can be pinned at a time only when no pin was left behind. */
    private void assertAllFramesAreFree() {
        for (int pageId = 0; pageId < FRAMES; pageId++) {
            BufferFrame frame = pool.fetchPage(pageId);
            assertEquals(pageId, frame.getPageId());
            assertFalse(frame.isDirty());
        }
    }

    private void fillPages() {
        for (int i = 0; i < PAGES; i++) {
            BufferFrame frame = pool.newPage();
            write(frame.getData(), frame.getPageId(), 0);
            pool.unpinPage(frame.getPageId(), true);
        }
        pool.flushAll();
    }

    /** @return false when the page could not be loaded because the write of another one failed */
    private boolean visit(int pageId, boolean isChanged) {
        BufferFrame frame;
        try {
            frame = pool.fetchPage(pageId);
        } catch (SeonSqlException e) {
            assertInjected(e);
            return false;
        }
        synchronized (frame) {
            assertContent(pageId, frame.getData());
            if (isChanged) {
                write(frame.getData(), pageId, changes.incrementAndGet(pageId));
            }
        }
        pool.unpinPage(pageId, isChanged);
        return true;
    }

    private void assertContent(int pageId, byte[] data) {
        ByteBuffer page = ByteBuffer.wrap(data);
        assertEquals(pageId, page.getInt(0));
        assertEquals(changes.get(pageId), page.getLong(8), "page " + pageId);
        assertEquals(changes.get(pageId), page.getLong(DiskManager.PAGE_SIZE - 8), "end of page " + pageId);
    }

    private static void write(byte[] data, int pageId, long count) {
        ByteBuffer.wrap(data).putInt(0, pageId).putLong(8, count).putLong(DiskManager.PAGE_SIZE - 8, count);
    }

    private static void assertInjected(SeonSqlException e) {
        assertTrue(e.getMessage().contains("injected"), e.toString());
    }

    private static void runAll(List<Callable<Void>> tasks) throws Exception {
        try (ExecutorService threads = Executors.newFixedThreadPool(tasks.size())) {
            for (Future<Void> result : threads.invokeAll(tasks)) {
                result.get();
            }
        }
    }

    /** Copies pages in and out; one write or sync in failEvery fails. */
    private static final class UnreliableDisk implements DiskManager {
        private final MemoryDiskManager pages = new MemoryDiskManager();
        private final AtomicInteger calls = new AtomicInteger();
        private volatile int failEvery;

        @Override
        public byte[] readPage(int pageId) {
            return pages.readPage(pageId).clone();
        }

        @Override
        public void writePage(int pageId, byte[] data) {
            failSometimes();
            pages.writePage(pageId, data.clone());
        }

        @Override
        public int allocatePage() {
            return pages.allocatePage();
        }

        @Override
        public int getTotalPageCount() {
            return pages.getTotalPageCount();
        }

        @Override
        public void sync() {
            failSometimes();
        }

        @Override
        public void close() {
            pages.close();
        }

        private void failSometimes() {
            if (failEvery > 0 && calls.incrementAndGet() % failEvery == 0) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "injected");
            }
        }
    }
}
