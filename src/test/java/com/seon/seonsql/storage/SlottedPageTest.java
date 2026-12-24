package com.seon.seonsql.storage;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlottedPageTest {
    private static final int PAGE_SIZE = DiskManager.PAGE_SIZE;

    private SlottedPage page;

    @BeforeEach
    void setUp() {
        page = SlottedPage.init(new byte[PAGE_SIZE]);
    }

    @Test
    @DisplayName("init 은 빈 페이지 헤더를 만든다")
    void init() {
        assertEquals(SlottedPage.TYPE_DATA, page.getPageType());
        assertEquals(0, page.getSlotCount());
        assertEquals(SlottedPage.HEADER_SIZE, page.getFreeStart());
        assertEquals(PAGE_SIZE, page.getFreeEnd());
        assertEquals(-1, page.getNextPageId());
        assertEquals(0, page.getLiveRowCount());
    }

    @Test
    @DisplayName("insertInline 은 슬롯 번호를 차례로 주고 같은 바이트를 돌려준다")
    void insertAndRead() {
        byte[] a = record(10, 'a');
        byte[] b = record(20, 'b');

        assertEquals(0, page.insertInline(a));
        assertEquals(1, page.insertInline(b));

        assertArrayEquals(a, page.readInline(0));
        assertArrayEquals(b, page.readInline(1));
        assertEquals(2, page.getSlotCount());
        assertEquals(SlottedPage.HEADER_SIZE + 2 * SlottedPage.SLOT_SIZE, page.getFreeStart());
        assertEquals(PAGE_SIZE - 30, page.getFreeEnd());
        assertEquals(30, page.getTotalLivePayloadBytes());
    }

    @Test
    @DisplayName("deleteSlot 후 슬롯은 죽고 같은 슬롯을 다음 insert 가 재사용한다")
    void deleteAndReuseSlot() {
        page.insertInline(record(10, 'a'));
        page.insertInline(record(10, 'b'));
        page.insertInline(record(10, 'c'));

        assertTrue(page.deleteSlot(1));
        assertFalse(page.isSlotAlive(1));
        assertNull(page.readInline(1));
        assertEquals(2, page.getLiveRowCount());
        assertFalse(page.deleteSlot(1));
        assertFalse(page.deleteSlot(99));

        byte[] d = record(5, 'd');
        assertEquals(1, page.insertInline(d));
        assertEquals(3, page.getSlotCount());
        assertArrayEquals(d, page.readInline(1));
        assertArrayEquals(record(10, 'c'), page.readInline(2));
    }

    @Test
    @DisplayName("공간이 모자라면 insert 는 -1 을 돌려준다")
    void insertFailsWhenFull() {
        int inserted = fillWith100ByteRecords();

        // (4096 - 20) / (100 + 4) = 39
        assertEquals(39, inserted);
        assertEquals(-1, page.insertInline(record(100, 'z')));
        assertEquals(39, page.getSlotCount());
    }

    @Test
    @DisplayName("연속 공간이 모자라도 단편화된 공간이 충분하면 compaction 후 insert 한다")
    void insertTriggersCompaction() {
        int inserted = fillWith100ByteRecords();
        for (int slot = 0; slot < inserted; slot += 2) {
            assertTrue(page.deleteSlot(slot));
        }
        int contiguousBefore = page.getContiguousFreeSpace();
        assertTrue(contiguousBefore < 300, "contiguous=" + contiguousBefore);

        byte[] big = record(300, 'B');
        assertEquals(0, page.insertInline(big));

        assertArrayEquals(big, page.readInline(0));
        for (int slot = 1; slot < inserted; slot += 2) {
            assertArrayEquals(record(100, (char) ('A' + slot % 26)), page.readInline(slot), "slot " + slot);
        }
        int liveBytes = 19 * 100 + 300;
        assertEquals(liveBytes, page.getTotalLivePayloadBytes());
        assertEquals(PAGE_SIZE - liveBytes, page.getFreeEnd());
    }

    @Test
    @DisplayName("compact 는 살아 있는 레코드를 페이지 끝으로 모으고 내용을 보존한다")
    void compactPreservesLiveRecords() {
        page.insertInline(record(50, 'a'));
        page.insertInline(record(60, 'b'));
        page.insertInline(record(70, 'c'));
        page.deleteSlot(0);
        page.deleteSlot(2);

        page.compact();

        assertEquals(PAGE_SIZE - 60, page.getFreeEnd());
        assertArrayEquals(record(60, 'b'), page.readInline(1));
        assertEquals(3, page.getSlotCount());
        assertEquals(1, page.getLiveRowCount());
    }

    @Test
    @DisplayName("updateInline: 작아지면 제자리, 커지면 빈 공간으로 옮긴다")
    void updateInline() {
        page.insertInline(record(50, 'a'));
        page.insertInline(record(50, 'b'));
        int offsetBefore = page.getSlotOffset(0);

        assertTrue(page.updateInline(0, record(20, 'x')));
        assertEquals(offsetBefore, page.getSlotOffset(0));
        assertArrayEquals(record(20, 'x'), page.readInline(0));

        assertTrue(page.updateInline(0, record(200, 'y')));
        assertArrayEquals(record(200, 'y'), page.readInline(0));
        assertArrayEquals(record(50, 'b'), page.readInline(1));

        assertFalse(page.updateInline(5, record(10, 'z')));
    }

    @Test
    @DisplayName("updateInline: 연속 공간이 모자라면 compaction 후 갱신한다")
    void updateInlineWithCompaction() {
        int inserted = fillWith100ByteRecords();
        for (int slot = 1; slot < inserted; slot += 2) {
            page.deleteSlot(slot);
        }

        byte[] grown = record(500, 'G');
        assertTrue(page.updateInline(0, grown));

        assertArrayEquals(grown, page.readInline(0));
        for (int slot = 2; slot < inserted; slot += 2) {
            assertArrayEquals(record(100, (char) ('A' + slot % 26)), page.readInline(slot), "slot " + slot);
        }
    }

    @Test
    @DisplayName("overflow 포인터 슬롯은 페이지 id 와 전체 길이를 담는다")
    void overflowPointer() {
        int slot = page.insertOverflowPointer(42, 9000);

        assertTrue(page.isSlotAlive(slot));
        assertTrue(page.isOverflowSlot(slot));
        assertArrayEquals(new int[]{42, 9000}, page.readOverflowPointer(slot));
        assertNull(page.readInline(slot));
        assertEquals(SlottedPage.OVERFLOW_POINTER_SIZE, page.getTotalLivePayloadBytes());
    }

    @Test
    @DisplayName("기존 바이트 배열로 감싸면 헤더와 레코드를 그대로 읽는다")
    void wrapExistingBytes() {
        byte[] raw = new byte[PAGE_SIZE];
        SlottedPage first = SlottedPage.init(raw);
        first.insertInline(record(30, 'q'));
        first.setNextPageId(7);

        SlottedPage reopened = new SlottedPage(raw.clone());

        assertEquals(1, reopened.getSlotCount());
        assertEquals(7, reopened.getNextPageId());
        assertArrayEquals(record(30, 'q'), reopened.readInline(0));
    }

    private int fillWith100ByteRecords() {
        int count = 0;
        while (true) {
            int slot = page.insertInline(record(100, (char) ('A' + count % 26)));
            if (slot < 0) {
                return count;
            }
            assertEquals(count, slot);
            count++;
        }
    }

    private static byte[] record(int length, char fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }
}
