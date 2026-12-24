package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableHeapOverflowTest {
    private static final int NEXT_PAGE_OFFSET = 4;
    private static final int LENGTH_OFFSET = 8;

    private final BufferPoolManager pool = new BufferPoolManager(new MemoryDiskManager(), 16);
    private final TableHeap heap = new TableHeap(pool, new TableMetadata("t", List.of(), List.of(), List.of(), List.of(), List.of(), 1));

    private enum Damage {
        ZERO_LENGTH, SHORT_LENGTH, TOO_LONG, CYCLE, ENDS_EARLY, CONTINUES_AFTER_END, ZEROED_PAGE, DATA_PAGE, MISSING_PAGE
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    @DisplayName("A damaged overflow chain fails at once instead of looping or returning wrong bytes")
    void damagedChainFails(Damage damage) {
        // given
        RecordId rid = heap.insert(new byte[3 * OverflowPage.MAX_CHUNK_SIZE]);
        int first = firstOverflowPage(rid);
        byte[] page = pool.fetchPage(first).getData();
        ByteBuffer header = ByteBuffer.wrap(page);
        int second = header.getInt(NEXT_PAGE_OFFSET);
        int third = ByteBuffer.wrap(pool.fetchPage(second).getData()).getInt(NEXT_PAGE_OFFSET);

        // when
        switch (damage) {
            case ZERO_LENGTH -> header.putInt(LENGTH_OFFSET, 0);
            case SHORT_LENGTH -> header.putInt(LENGTH_OFFSET, OverflowPage.MAX_CHUNK_SIZE - 1);
            case TOO_LONG -> header.putInt(LENGTH_OFFSET, OverflowPage.MAX_CHUNK_SIZE + 1);
            case CYCLE -> header.putInt(NEXT_PAGE_OFFSET, first);
            case ENDS_EARLY -> header.putInt(NEXT_PAGE_OFFSET, -1);
            case CONTINUES_AFTER_END -> ByteBuffer.wrap(pool.fetchPage(third).getData()).putInt(NEXT_PAGE_OFFSET, first);
            case ZEROED_PAGE -> Arrays.fill(page, (byte) 0);
            case DATA_PAGE -> SlottedPage.init(page);
            case MISSING_PAGE -> header.putInt(NEXT_PAGE_OFFSET, 9999);
        }

        // then
        SeonSqlException read = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(SeonSqlException.class, () -> heap.read(rid)));
        SeonSqlException scan = assertTimeoutPreemptively(Duration.ofSeconds(5),
                () -> assertThrows(SeonSqlException.class, heap::scanAll));
        assertEquals(SqlState.INTERNAL_ERROR, read.getSqlState());
        assertEquals(SqlState.INTERNAL_ERROR, scan.getSqlState());
        assertTrue(read.getMessage().contains("page"), read.getMessage());
    }

    @Test
    @DisplayName("Long rows of every length around the chunk size are read back unchanged")
    void intactChainsAreReadBack() {
        // given
        Random random = new Random(7);

        for (int length : new int[] {SlottedPage.MAX_INLINE_SIZE + 1, OverflowPage.MAX_CHUNK_SIZE, OverflowPage.MAX_CHUNK_SIZE + 1,
                2 * OverflowPage.MAX_CHUNK_SIZE, 5 * OverflowPage.MAX_CHUNK_SIZE - 1}) {
            byte[] row = new byte[length];
            random.nextBytes(row);

            // when
            RecordId rid = heap.insert(row);

            // then
            assertArrayEquals(row, heap.read(rid), "length " + length);
        }
    }

    private int firstOverflowPage(RecordId rid) {
        BufferFrame frame = pool.fetchPage(rid.pageId());
        try {
            return new SlottedPage(frame.getData()).readOverflowPointer(rid.slotId())[0];
        } finally {
            pool.unpinPage(rid.pageId(), false);
        }
    }
}
