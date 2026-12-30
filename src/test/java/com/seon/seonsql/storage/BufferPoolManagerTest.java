package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BufferPoolManagerTest {
    private enum Failure {
        READ,
        WRITE_OF_EVICTED_PAGE,
        ALLOCATE
    }

    private final FailingDisk disk = new FailingDisk();
    private final BufferPoolManager pool = new BufferPoolManager(disk, 4);

    @Test
    @DisplayName("A frame takes memory for a page only while it holds one")
    void framesHoldNoMemoryUntilUsed() {
        // given
        byte[] beforeUse = new BufferFrame().getData();
        BufferFrame used = pool.newPage();
        byte[] whileUsed = used.getData();

        // when
        pool.clear();

        // then
        assertNull(beforeUse);
        assertEquals(DiskManager.PAGE_SIZE, whileUsed.length);
        assertNull(used.getData());
    }

    @Test
    @DisplayName("The spare readers belong to one pool, so that they go with its database")
    void spareReadersPerPool() {
        assertSame(pool.spareReaders(), pool.spareReaders());
        assertNotSame(pool.spareReaders(), new BufferPoolManager(disk, 4).spareReaders());
    }

    @Test
    @DisplayName("Pages written before the pool was cleared are read back from disk")
    void clearedPoolReadsFromDisk() {
        // given
        int pages = 10;
        for (int i = 0; i < pages; i++) {
            BufferFrame frame = pool.newPage();
            frame.getData()[0] = (byte) (i + 1);
            pool.unpinPage(frame.getPageId(), true);
        }
        pool.flushAll();

        // when
        pool.clear();
        byte[] firstBytes = new byte[pages];
        for (int pageId = 0; pageId < pages; pageId++) {
            firstBytes[pageId] = pool.fetchPage(pageId).getData()[0];
            pool.unpinPage(pageId, false);
        }

        // then
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9, 10}, firstBytes);
    }

    @ParameterizedTest
    @EnumSource(Failure.class)
    @DisplayName("After a disk operation failed, the pool still returns the latest content of every page")
    void failedDiskOperationLeavesNoStalePage(Failure failure) {
        // given
        int pages = 12;
        for (int pageId = 0; pageId < pages; pageId++) {
            disk.allocatePage();
        }
        for (int pageId = 0; pageId < 4; pageId++) {
            pool.fetchPage(pageId).getData()[0] = 1;
            pool.unpinPage(pageId, true);
        }
        disk.failNext = failure;
        assertThrows(SeonSqlException.class, () -> {
            if (failure == Failure.ALLOCATE) {
                pool.newPage();
            } else {
                pool.fetchPage(4);
            }
        });

        // when
        int stale = 0;
        for (int pageId = 0; pageId < 4; pageId++) {
            pool.fetchPage(pageId).getData()[0] = 2;
            for (int other = 4; other < pages; other++) {
                read(other);
                if (read(pageId) != 2) {
                    stale++;
                }
            }
            pool.unpinPage(pageId, true);
        }

        // then
        assertEquals(0, stale);
    }

    private int read(int pageId) {
        int value = pool.fetchPage(pageId).getData()[0];
        pool.unpinPage(pageId, false);
        return value;
    }

    private static final class FailingDisk implements DiskManager {
        private final MemoryDiskManager pages = new MemoryDiskManager();
        private Failure failNext;

        @Override
        public byte[] readPage(int pageId) {
            failIf(Failure.READ);
            return pages.readPage(pageId);
        }

        @Override
        public void writePage(int pageId, byte[] data) {
            failIf(Failure.WRITE_OF_EVICTED_PAGE);
            pages.writePage(pageId, data);
        }

        @Override
        public int allocatePage() {
            failIf(Failure.ALLOCATE);
            return pages.allocatePage();
        }

        @Override
        public int getTotalPageCount() {
            return pages.getTotalPageCount();
        }

        @Override
        public void sync() {
            pages.sync();
        }

        @Override
        public void close() {
            pages.close();
        }

        private void failIf(Failure failure) {
            if (failNext == failure) {
                failNext = null;
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "injected " + failure);
            }
        }
    }
}
