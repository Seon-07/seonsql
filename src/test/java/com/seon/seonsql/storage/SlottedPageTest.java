package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlottedPageTest {
    private static final int PAGE_SIZE = DiskManager.PAGE_SIZE;

    private static final List<ColumnDefinition> COLUMNS = List.of(RandomRows.column(DataType.INT, 0), RandomRows.column(DataType.VARCHAR, 0));
    private static final PageTemplate TEMPLATE = PageTemplate.create(row(1, "ORD-2026-0001"), COLUMNS, PageTemplate.EMPTY, List.of());

    private SlottedPage page;

    @BeforeEach
    void setUp() {
        page = SlottedPage.init(new byte[PAGE_SIZE], PageTemplate.EMPTY);
    }

    @Test
    @DisplayName("init 은 빈 페이지 헤더를 만든다")
    void init() {
        assertEquals(SlottedPage.TYPE_DATA, page.getPageType());
        assertEquals(0, page.getSlotCount());
        assertEquals(SlottedPage.HEADER_SIZE, page.getFreeStart());
        assertEquals(PAGE_SIZE, page.getFreeEnd());
        assertEquals(0, page.readTemplate().bytes().length);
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

        // (4096 - 10) / (100 + 3) = 39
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
        SlottedPage first = SlottedPage.init(raw, TEMPLATE);
        first.insertInline(record(30, 'q'));

        SlottedPage reopened = new SlottedPage(raw.clone());

        assertEquals(1, reopened.getSlotCount());
        assertArrayEquals(TEMPLATE.bytes(), reopened.readTemplate().bytes());
        assertArrayEquals(record(30, 'q'), reopened.readInline(0));
    }

    @Test
    @DisplayName("The template lies between header and slots, stays as it was and packs the rows of the page")
    void templateSharesWhatRowsHaveInCommon() {
        // given
        SlottedPage packed = SlottedPage.init(new byte[PAGE_SIZE], TEMPLATE);
        assertTrue(TEMPLATE.bytes().length > 0, "precondition: rows of these columns share something");
        assertEquals(SlottedPage.HEADER_SIZE + TEMPLATE.bytes().length, packed.getFreeStart());

        // when
        int rows = 0;
        while (packed.insertInline(packed.readTemplate().toPage(row(rows, "ORD-2026-" + (1000 + rows)))) >= 0) {
            rows++;
        }
        for (int slot = 0; slot < rows; slot += 3) {
            packed.deleteSlot(slot);
        }
        packed.compact();

        // then
        int plainRows = (PAGE_SIZE - SlottedPage.HEADER_SIZE) / (row(100, "ORD-2026-1000").length + SlottedPage.SLOT_SIZE);
        assertTrue(rows > plainRows * 1.5, rows + " rows, " + plainRows + " without a template");
        assertArrayEquals(TEMPLATE.bytes(), packed.readTemplate().bytes());
        RowReader reader = new RowReader();
        packed.readTemplate(reader);
        for (int slot = 0; slot < rows; slot++) {
            assertEquals(slot % 3 != 0, packed.isSlotAlive(slot));
            if (slot % 3 != 0) {
                packed.readRow(slot, reader);
                assertArrayEquals(row(slot, "ORD-2026-" + (1000 + slot)), reader.standalone(), "slot " + slot);
            }
        }
    }

    @Test
    @DisplayName("Rows of one byte fill exactly the slots a page can have")
    void mostSlots() {
        for (int slot = 0; slot < SlottedPage.MAX_SLOTS; slot++) {
            assertEquals(slot, page.insertInline(new byte[] {(byte) slot}));
        }
        assertEquals(-1, page.insertInline(new byte[] {1}));
        assertEquals(SlottedPage.MAX_SLOTS, page.getLiveRowCount());
        assertArrayEquals(new byte[] {(byte) 1000}, page.readInline(1000));
        assertFalse(page.putInlineAtSlot(SlottedPage.MAX_SLOTS, new byte[] {1}));
    }

    @Test
    @DisplayName("Random inserts, updates and deletes keep every payload and every number the page reports")
    void randomChangesMatchModel() {
        Random random = new Random(20261225);
        for (int round = 0; round < 60; round++) {
            PageTemplate template = round % 2 == 0 ? PageTemplate.EMPTY : TEMPLATE;
            page = SlottedPage.init(new byte[PAGE_SIZE], template);
            int start = SlottedPage.HEADER_SIZE + template.bytes().length;
            int longest = new int[] {4, 60, 900, SlottedPage.MAX_INLINE_SIZE}[round / 2 % 4];
            TreeMap<Integer, byte[]> model = new TreeMap<>();
            int slots = 0;
            for (int step = 0; step < 1500; step++) {
                int slot = random.nextInt(slots + 1);
                boolean isAlive = model.containsKey(slot);
                int kind = random.nextInt(7);
                boolean isPointer = kind == 0 || kind == 1;
                byte[] payload = new byte[isPointer ? SlottedPage.OVERFLOW_POINTER_SIZE : 1 + random.nextInt(longest)];
                random.nextBytes(payload);
                ByteBuffer pointer = ByteBuffer.wrap(payload);
                int live = model.values().stream().mapToInt(bytes -> bytes.length).sum();
                int lowest = 0;
                while (model.containsKey(lowest)) {
                    lowest++;
                }
                if (kind >= 5) {
                    assertEquals(isAlive, page.deleteSlot(slot));
                    model.remove(slot);
                } else if (kind == 0 || kind >= 3) {
                    int room = PAGE_SIZE - start - 3 * Math.max(slots, lowest + 1) - live;
                    boolean isFitting = payload.length <= room;
                    assertEquals(room, page.getInsertableBytes());
                    assertEquals(isFitting, page.canInsert(payload.length));
                    assertEquals(lowest, page.peekNextSlotId());
                    int given = isPointer ? page.insertOverflowPointer(pointer.getInt(), pointer.getInt()) : page.insertInline(payload);
                    assertEquals(isFitting ? lowest : -1, given);
                    if (isFitting) {
                        model.put(lowest, payload);
                        slots = Math.max(slots, lowest + 1);
                    }
                } else {
                    boolean isFitting = isAlive && payload.length <= PAGE_SIZE - start - 3 * slots - live + model.get(slot).length;
                    assertEquals(isFitting, isPointer
                            ? page.updateOverflowPointer(slot, pointer.getInt(), pointer.getInt()) : page.updateInline(slot, payload));
                    if (isFitting) {
                        model.put(slot, payload);
                    }
                }
                assertEquals(slots, page.getSlotCount());
                assertEquals(model.size(), page.getLiveRowCount());
            }
            for (int slot = 0; slot < slots; slot++) {
                byte[] expected = model.get(slot);
                assertEquals(expected != null, page.isSlotAlive(slot));
                if (expected != null && page.isOverflowSlot(slot)) {
                    ByteBuffer pointer = ByteBuffer.wrap(expected);
                    assertArrayEquals(new int[] {pointer.getInt(), pointer.getInt()}, page.readOverflowPointer(slot));
                } else {
                    assertArrayEquals(expected, page.readInline(slot));
                }
            }
            assertArrayEquals(template.bytes(), page.readTemplate().bytes());
        }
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

    private static byte[] row(int id, String text) {
        return RowCodec.encode(new Value[] {Value.ofInt(id), Value.ofVarchar(text)}, COLUMNS);
    }

    private static byte[] record(int length, char fill) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, (byte) fill);
        return bytes;
    }
}
