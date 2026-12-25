package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.RandomRows;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageTemplateTest {
    private static byte[] row(DataType type, Value v) {
        return RowCodec.encode(new Value[]{v}, List.of(RandomRows.column(type, 0)));
    }

    private static PageTemplate template(DataType type, Value first, List<byte[]> previousRows) {
        return PageTemplate.create(row(type, first), List.of(RandomRows.column(type, 0)), PageTemplate.EMPTY, previousRows);
    }

    /** Reads a row out of a page the way a cursor does. */
    private static byte[] standalone(PageTemplate template, byte[] page, int offset, int length) {
        RowReader reader = new RowReader();
        reader.template(template.bytes(), 0, template.bytes().length);
        reader.row(page, offset, length);
        return reader.standalone();
    }

    private static byte[] standalone(PageTemplate template, byte[] stored) {
        return standalone(template, stored, 0, stored.length);
    }

    private static byte[] assertConverts(PageTemplate template, byte[] row) {
        byte[] stored = template.toPage(row);
        assertTrue(stored.length <= row.length);
        assertArrayEquals(row, standalone(template, stored));
        assertArrayEquals(stored, PageTemplate.read(template.bytes(), 0, template.bytes().length).toPage(row));
        byte[] page = new byte[stored.length + 9];
        System.arraycopy(stored, 0, page, 5, stored.length);
        assertArrayEquals(row, standalone(template, page, 5, stored.length));
        return stored;
    }

    @Test
    @DisplayName("a time takes the shortest unit; changing these sizes needs a new file format")
    void timeSizes() {
        // given
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0);
        PageTemplate template = template(DataType.TIMESTAMP, Value.ofTimestamp(base), List.of());
        long second = 1_000_000_000L;
        long[][] sizesByNanos = {{0, 2}, {second, 3}, {-second, 3}, {100 * second, 3}, {86_400 * second, 5}, {1_000_000, 4},
                {3_600_001_000_000L, 5}, {1000, 6}, {86_400 * second + 1000, 7}};

        for (long[] expected : sizesByNanos) {
            // when
            byte[] stored = assertConverts(template, row(DataType.TIMESTAMP, Value.ofTimestamp(base.plusNanos(expected[0]))));

            // then
            assertEquals(expected[1], stored.length, "nanoseconds " + expected[0]);
        }
    }

    @Test
    @DisplayName("a text is frequent, shares the prefix or stays as it is; changing these sizes needs a new file format")
    void textSizes() {
        // given
        String uuid = "00112233-4455-6677-8899-aabbccddeeff";
        List<byte[]> previousRows = new ArrayList<>();
        for (String text : List.of("PAID", "01012345678", uuid, "ORD-2026-1", "ORD-2026-2")) {
            for (int i = 0; i < 4; i++) {
                previousRows.add(row(DataType.VARCHAR, Value.ofVarchar(text.startsWith("ORD") ? text + i : text)));
            }
        }
        PageTemplate template = template(DataType.VARCHAR, Value.ofVarchar("ORD-2026-10"), previousRows);
        Object[][] sizes = {{"PAID", 2}, {"01012345678", 2}, {uuid, 2}, {"ORD-2026-77", 6}, {"ORD-2027-77", 8}, {"SHIPPED", 10}, {"42", 4}};

        for (Object[] expected : sizes) {
            // when
            byte[] stored = assertConverts(template, row(DataType.VARCHAR, Value.ofVarchar((String) expected[0])));

            // then
            assertEquals(expected[1], stored.length, (String) expected[0]);
        }
    }

    @Test
    @DisplayName("any row converts back to the same bytes and never grows, also with the template of other columns")
    void randomTemplates() {
        Random random = new Random(3);
        int saved = 0;
        for (int round = 0; round < 1500; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, random.nextInt(random.nextInt(20) == 0 ? 300 : 12));
            PageTemplate template = PageTemplate.EMPTY;
            List<byte[]> storedRows = new ArrayList<>();
            for (int page = 0; page < 3; page++) {
                byte[] first = RowCodec.encode(RandomRows.row(random, columns), columns);
                template = PageTemplate.create(first, columns, template, storedRows);
                int payload = first.length > SlottedPage.MAX_INLINE_SIZE ? SlottedPage.OVERFLOW_POINTER_SIZE : first.length;
                assertTrue(template.bytes().length <= 512);
                assertTrue(SlottedPage.HEADER_SIZE + template.bytes().length + SlottedPage.SLOT_SIZE + payload <= DiskManager.PAGE_SIZE);
                storedRows = new ArrayList<>();
                for (int i = 0; i < random.nextInt(60); i++) {
                    storedRows.add(assertConverts(template, RowCodec.encode(RandomRows.row(random, columns), columns)));
                }
            }

            // when
            List<ColumnDefinition> altered = new ArrayList<>(columns);
            if (!altered.isEmpty() && random.nextBoolean()) {
                altered.remove(random.nextInt(altered.size()));
            } else {
                altered.addAll(RandomRows.columns(random, 1 + random.nextInt(3)));
            }
            List<ColumnDefinition> other = RandomRows.columns(random, random.nextInt(12));

            // then
            for (List<ColumnDefinition> now : List.of(altered, other)) {
                for (int i = 0; i < 5; i++) {
                    byte[] row = RowCodec.encode(RandomRows.row(random, now), now);
                    saved += row.length - assertConverts(template, row).length;
                }
            }
        }
        assertTrue(saved > 0);
    }

    @Test
    @DisplayName("damaged rows and templates are an error or another row, never a read outside")
    void damagedBytes() {
        Random random = new Random(4);
        for (int round = 0; round < 400; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, 1 + random.nextInt(10));
            List<byte[]> rows = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                rows.add(RowCodec.encode(RandomRows.row(random, columns), columns));
            }
            PageTemplate template = PageTemplate.create(rows.get(0), columns, PageTemplate.EMPTY, rows);
            byte[] stored = template.toPage(rows.get(1));

            // when, then
            for (int i = 0; i < stored.length; i++) {
                byte[] damaged = stored.clone();
                damaged[i] ^= (byte) (1 + random.nextInt(255));
                assertCorruptOrNothing(() -> RowCodec.decode(standalone(template, damaged), columns));
            }
            for (int i = 0; i < template.bytes().length; i++) {
                byte[] damaged = template.bytes().clone();
                damaged[i] ^= (byte) (1 + random.nextInt(255));
                assertCorruptOrNothing(() -> {
                    PageTemplate read = PageTemplate.read(damaged, 0, damaged.length);
                    assertArrayEquals(rows.get(1), standalone(read, read.toPage(rows.get(1))));
                    standalone(read, stored);
                });
            }
        }
    }

    private static void assertCorruptOrNothing(Runnable action) {
        try {
            action.run();
        } catch (SeonSqlException e) {
            assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
        }
    }

    @Test
    @DisplayName("the empty template stores rows as they are")
    void emptyTemplate() {
        byte[] row = row(DataType.INT, Value.ofInt(5));
        assertSame(PageTemplate.EMPTY, PageTemplate.read(new byte[4], 2, 0));
        assertSame(row, PageTemplate.EMPTY.toPage(row));
        assertSame(row, standalone(PageTemplate.EMPTY, row));
    }
}
