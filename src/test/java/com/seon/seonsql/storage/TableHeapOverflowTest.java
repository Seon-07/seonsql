package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TableHeapOverflowTest {
    private static final int NEXT_PAGE_OFFSET = 4;
    private static final int LENGTH_OFFSET = 8;

    private final BufferPoolManager pool = new BufferPoolManager(new MemoryDiskManager(), 16);
    private final TableHeap heap = new TableHeap(pool, new TableMetadata("t", List.of(RandomRows.column(DataType.VARCHAR, 0)), List.of(), List.of(), List.of(), List.of(), 1));

    private enum Damage {
        ZERO_LENGTH, SHORT_LENGTH, TOO_LONG, CYCLE, ENDS_EARLY, CONTINUES_AFTER_END, ZEROED_PAGE, DATA_PAGE, MISSING_PAGE
    }

    @ParameterizedTest
    @EnumSource(Damage.class)
    @DisplayName("A damaged overflow chain fails at once instead of looping or returning wrong bytes")
    void damagedChainFails(Damage damage) {
        // given
        RecordId rid = heap.insert(RandomRows.textRow(1, 3 * OverflowPage.MAX_CHUNK_SIZE));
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
            case DATA_PAGE -> SlottedPage.init(page, PageTemplate.EMPTY);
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
    @DisplayName("A cursor says that it read a long row only until other rows are loaded, one alone too")
    void longRowIsForgottenWithItsPage() {
        // given
        RecordId small = heap.insert(RandomRows.textRow(1, 10));
        RecordId big = heap.insert(RandomRows.textRow(2, OverflowPage.MAX_CHUNK_SIZE));
        HeapCursor cursor = heap.newCursor(new RowReader());
        assertEquals(small.pageId(), big.pageId());

        for (List<RecordId> next : List.of(List.of(small), List.of(small, small))) {
            // when
            cursor.loadPage(big.pageId());
            cursor.read(1);
            assertTrue(cursor.isOverflowRead());
            cursor.loadRows(next, 0);
            cursor.read(0);

            // then
            assertFalse(cursor.isOverflowRead());
        }
    }

    @Test
    @DisplayName("Long rows of every length around the chunk size are read back unchanged")
    void intactChainsAreReadBack() {
        for (int length : new int[] {SlottedPage.MAX_INLINE_SIZE + 1, OverflowPage.MAX_CHUNK_SIZE, OverflowPage.MAX_CHUNK_SIZE + 1,
                2 * OverflowPage.MAX_CHUNK_SIZE, 5 * OverflowPage.MAX_CHUNK_SIZE - 1}) {
            // given
            byte[] row = RandomRows.textRow(7, length);

            // when
            RecordId rid = heap.insert(row);

            // then
            assertArrayEquals(row, heap.read(rid), "length " + length);
        }
    }

    @Test
    @DisplayName("Columns at the beginning of a long row are read without the rest of its chain, others with it")
    void readsOnlyTheChunksItNeeds() {
        // given
        List<ColumnDefinition> columns = RandomRows.named(List.of(RandomRows.column(DataType.VARCHAR, 0),
                RandomRows.column(DataType.VARCHAR, 0), RandomRows.column(DataType.VARCHAR, 0), RandomRows.column(DataType.INT, 0)));
        TableHeap wide = new TableHeap(pool, new TableMetadata("w", columns, List.of(), List.of(), List.of(), List.of(), 1));
        Value[] row = {Value.ofVarchar("first"), Value.ofVarchar(RandomRows.text(3, 20_000)), Value.ofVarchar("last"), Value.ofInt(7)};
        RecordId rid = wide.insert(RowCodec.encode(row, columns));
        for (int column = 0; column < row.length; column++) {
            int c = column;
            assertEquals(row[c], wide.readColumns(rid, new int[] {c}, reader -> reader.value(c)));
        }

        // when
        ByteBuffer.wrap(pool.fetchPage(firstOverflowPage(rid)).getData()).putInt(NEXT_PAGE_OFFSET, 9999);

        // then
        assertEquals(row[0], wide.readColumns(rid, new int[] {0, 3}, reader -> reader.value(0)));
        assertEquals(row[3], wide.readColumns(rid, new int[] {0, 3}, reader -> reader.value(3)));
        for (int[] behind : new int[][] {{1}, {2}, {0, 2}}) {
            assertEquals(SqlState.INTERNAL_ERROR, assertThrows(SeonSqlException.class,
                    () -> wide.readColumns(rid, behind, reader -> reader.value(0))).getSqlState());
        }
        assertNull(wide.readColumns(new RecordId(rid.pageId(), rid.slotId() + 1), new int[] {0}, reader -> reader.value(0)));
    }

    @Test
    @Timeout(60)
    @DisplayName("Threads that share a place for spare readers get the columns of the rows they ask for")
    void threadsOfOneGroupReadTogether() throws Exception {
        // given: rows on pages of their own, and thread ids that are 64 apart belong to one group
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            rids.add(heap.insert(RandomRows.textRow(i, 3_000)));
        }
        List<Value> expected = rids.stream().map(this::readText).toList();
        List<Object> wrong = Collections.synchronizedList(new ArrayList<>());
        List<Thread> readers = new ArrayList<>();
        while (readers.size() < 2) {
            int own = readers.size();
            Thread reader = new Thread(() -> {
                try {
                    for (int i = 0; i < 200_000; i++) {
                        if (!expected.get(own).equals(readText(rids.get(own)))) {
                            wrong.add("value of another row");
                        }
                    }
                } catch (RuntimeException e) {
                    wrong.add(e);
                }
            });
            if (readers.isEmpty() || (reader.threadId() - readers.getFirst().threadId()) % 64 == 0) {
                readers.add(reader);
            }
        }

        // when
        readers.forEach(Thread::start);
        for (Thread reader : readers) {
            reader.join();
        }

        // then
        assertNotEquals(rids.get(0).pageId(), rids.get(1).pageId());
        assertNotEquals(expected.get(0), expected.get(1));
        assertEquals(List.of(), wrong.stream().limit(3).toList());
    }

    private Value readText(RecordId rid) {
        return heap.readColumns(rid, new int[] {0}, reader -> reader.value(0));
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
