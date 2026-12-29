package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.PageTemplate;
import com.seon.seonsql.support.RandomRows;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowReaderTest {
    private static final String[] OTHER_TEXTS = {"", "7", "PAID", "ORD-2026-", "ORD-2026-1",
            "0d9f3c1e-5b7a-4c2d-8e6f-001122334455"};

    @Test
    @DisplayName("Every column reads like decode, in both forms, in any order and after ALTER TABLE")
    void readsLikeDecode() {
        Random random = new Random(11);
        int packedRows = 0;
        for (int round = 0; round < 1500; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, 2 + random.nextInt(random.nextInt(20) == 0 ? 300 : 12));
            List<Value> base = new ArrayList<>(Arrays.asList(RandomRows.row(random, columns)));
            List<byte[]> sample = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                sample.add(similarRow(random, base, columns));
            }
            PageTemplate template = random.nextInt(10) == 0 ? PageTemplate.EMPTY
                    : PageTemplate.create(sample.get(0), columns, PageTemplate.EMPTY, sample);
            List<ColumnDefinition> written = new ArrayList<>(columns);
            if (random.nextInt(3) == 0) {
                int dropped = random.nextInt(written.size());
                written.remove(dropped);
                base.remove(dropped);
            }
            List<ColumnDefinition> now = new ArrayList<>(written);
            now.addAll(RandomRows.columns(random, random.nextInt(3)));
            byte[] page = new byte[4096];
            random.nextBytes(page);
            System.arraycopy(template.bytes(), 0, page, 10, template.bytes().length);
            RowReader reader = new RowReader(now);
            reader.template(page, 10, template.bytes().length);

            for (int i = 0; i < 20; i++) {
                byte[] row = similarRow(random, base, written);
                byte[] stored = random.nextInt(4) == 0 ? row : template.toPage(row);
                packedRows += stored[0] < 0 ? 1 : 0;
                Value[] expected = RowCodec.decode(row, now);

                // when
                if (stored.length <= 3000 && random.nextInt(4) > 0) {
                    int at = page.length - stored.length - (random.nextBoolean() ? 0 : random.nextInt(500));
                    System.arraycopy(stored, 0, page, at, stored.length);
                    reader.row(page, at, stored.length);
                } else {
                    reader.row(stored, 0, stored.length);
                }

                // then
                for (int k = 0; k < 2 * now.size(); k++) {
                    int c = random.nextInt(now.size());
                    assertReads(expected[c], reader, c, now.get(c), random);
                }
                assertValues(expected, reader.values());
                int[] some = random.ints(0, now.size()).distinct().limit(1 + random.nextInt(now.size())).sorted().toArray();
                Value[] into = new Value[now.size() + 1];
                reader.values(some, into, 1);
                for (int c = 0; c < now.size(); c++) {
                    if (Arrays.binarySearch(some, c) >= 0) {
                        assertValue(expected[c], into[c + 1]);
                    } else {
                        assertNull(into[c + 1]);
                    }
                }
                assertArrayEquals(row, reader.standalone());
            }
        }
        assertTrue(packedRows > 10_000, "precondition: most rows are packed, not " + packedRows);
    }

    @Test
    @DisplayName("Reads the largest and smallest numbers of each type, packed against a base of the other sign or not")
    void limits() {
        // given
        List<ColumnDefinition> columns = List.of(RandomRows.column(DataType.INT, 0), RandomRows.column(DataType.BIGINT, 0),
                RandomRows.column(DataType.DECIMAL, 2), RandomRows.column(DataType.DATE, 0),
                RandomRows.column(DataType.TIMESTAMP, 0));
        long lastDay = Value.MAX_EPOCH_DAY;
        Value[] high = {Value.ofInt(Integer.MAX_VALUE), Value.ofBigInt(Long.MAX_VALUE), Value.ofStoredDecimal(Long.MAX_VALUE, 2),
                Value.ofEpochDay(lastDay), Value.ofEpochMicros(Long.MAX_VALUE, 0)};
        Value[] low = {Value.ofInt(Integer.MIN_VALUE), Value.ofBigInt(Long.MIN_VALUE), Value.ofStoredDecimal(Long.MIN_VALUE, 2),
                Value.ofEpochDay(-lastDay), Value.ofEpochMicros(-lastDay * Value.MICROS_PER_DAY, 0)};
        RowReader reader = new RowReader(columns);

        for (Value[] base : List.of(high, low)) {
            PageTemplate template = PageTemplate.create(RowCodec.encode(base, columns), columns, PageTemplate.EMPTY, List.of());
            reader.template(template.bytes(), 0, template.bytes().length);
            for (Value[] values : List.of(high, low)) {
                byte[] row = RowCodec.encode(values, columns);
                for (byte[] stored : List.of(row, template.toPage(row))) {
                    // when
                    reader.row(stored, 0, stored.length);

                    // then
                    assertValues(values, reader.values());
                    assertArrayEquals(row, reader.standalone());
                }
            }
        }
    }

    @Test
    @DisplayName("A row that lies alone in its array is given back itself, one inside of a page is copied")
    void standaloneOfPlainRow() {
        byte[] row = RandomRows.textRow(1, 40);
        byte[] page = new byte[100];
        System.arraycopy(row, 0, page, 7, row.length);
        RowReader reader = new RowReader();
        reader.row(row, 0, row.length);
        assertSame(row, reader.standalone());
        reader.row(page, 7, row.length);
        assertArrayEquals(row, reader.standalone());
    }

    @Test
    @DisplayName("Damaged rows and templates are an error or other values, never a read outside, and leave the reader usable")
    void damagedBytes() {
        Random random = new Random(12);
        for (int round = 0; round < 400; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, 1 + random.nextInt(10));
            List<Value> base = Arrays.asList(RandomRows.row(random, columns));
            List<byte[]> rows = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                rows.add(similarRow(random, base, columns));
            }
            PageTemplate template = PageTemplate.create(rows.get(0), columns, PageTemplate.EMPTY, rows);
            byte[] bytes = template.bytes();
            RowReader reader = new RowReader(columns);

            for (byte[] stored : List.of(rows.get(1), template.toPage(rows.get(1)))) {
                reader.template(bytes, 0, bytes.length);
                reader.row(stored, 0, stored.length);
                for (int i = 0; i < stored.length; i++) {
                    byte[] damaged = stored.clone();
                    damaged[i] ^= (byte) (1 + random.nextInt(255));

                    // when, then
                    reader.template(bytes, 0, bytes.length);
                    assertCorruptOrNothing(() -> reader.row(damaged, 0, damaged.length));
                    readAll(reader, columns, random);
                    int length = i;
                    assertCorruptOrNothing(() -> reader.row(Arrays.copyOf(stored, length), 0, length));
                    readAll(reader, columns, random);
                    reader.row(stored, 0, stored.length);
                    assertValues(RowCodec.decode(rows.get(1), columns), reader.values());
                }
                for (int i = 0; i < bytes.length; i++) {
                    byte[] damaged = bytes.clone();
                    damaged[i] ^= (byte) (1 + random.nextInt(255));
                    assertCorruptOrNothing(() -> reader.template(damaged, 0, damaged.length));
                    assertCorruptOrNothing(() -> reader.row(stored, 0, stored.length));
                    readAll(reader, columns, random);
                }
            }
        }
    }

    @Test
    @DisplayName("The beginning of a row gives the values that are within it, and damage there is an error or other values")
    void beginningOfRow() {
        Random random = new Random(13);
        int found = 0;
        for (int round = 0; round < 300; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, 1 + random.nextInt(10));
            byte[] row = RowCodec.encode(RandomRows.row(random, columns), columns);
            Value[] expected = RowCodec.decode(row, columns);
            RowReader reader = new RowReader(columns);
            for (int length = 2 + columns.size(); length <= row.length; length++) {
                byte[] damaged = Arrays.copyOf(row, length);
                damaged[random.nextInt(length)] ^= (byte) (1 + random.nextInt(255));
                int c = random.nextInt(columns.size());

                // when
                reader.row(Arrays.copyOf(row, length), 0, length);
                boolean isWithin = reader.isWithin(c);

                // then
                if (isWithin) {
                    assertValue(expected[c], reader.value(c));
                    found += length < row.length ? 1 : 0;
                }
                assertCorruptOrNothing(() -> {
                    reader.row(damaged, 0, damaged.length);
                    if (reader.isWithin(c)) {
                        reader.value(c);
                    }
                });
            }
        }
        assertTrue(found > 3000, "precondition: many values are found, not " + found);
    }

    @Test
    @DisplayName("Positions outside of the page and rows of too many columns are errors")
    void impossiblePositions() {
        RowReader reader = new RowReader(List.of(RandomRows.column(DataType.INT, 0)));
        byte[] page = {1, 2, 4, 2, 0x11};
        for (int[] position : new int[][] {{-1, 3}, {0, 0}, {0, -1}, {3, 3}, {5, 1}, {1, Integer.MAX_VALUE}, {3, 2}}) {
            assertCorrupt(() -> reader.row(page, position[0], position[1]));
        }
        for (int[] position : new int[][] {{-1, 3}, {0, -1}, {3, 3}, {1, Integer.MAX_VALUE}}) {
            assertCorrupt(() -> reader.template(page, position[0], position[1]));
        }
        reader.row(page, 0, 3);
        assertEquals(2, reader.longValue(0));
    }

    /** @return a row that has most values of base */
    private static byte[] similarRow(Random random, List<Value> base, List<ColumnDefinition> columns) {
        Value[] row = RandomRows.row(random, columns);
        for (int i = 0; i < row.length; i++) {
            row[i] = random.nextInt(3) > 0 ? base.get(i) : row[i];
        }
        return RowCodec.encode(row, columns);
    }

    private static void assertReads(Value expected, RowReader reader, int column, ColumnDefinition definition, Random random) {
        assertEquals(expected.isNull(), reader.isNull(column));
        assertValue(expected, reader.value(column));
        for (Value other : List.of(expected, Value.NULL, RandomRows.near(random, expected), RandomRows.near(random, expected),
                RandomRows.row(random, List.of(definition))[0])) {
            assertEquals(Integer.signum(expected.compareTo(other)), Integer.signum(reader.compare(column, other)),
                    () -> expected + " against " + other);
        }
        if (expected.isNull()) {
            assertFalse(definition.getType() == DataType.VARCHAR && reader.textEquals(column, RowCodec.textKey("")));
            return;
        }
        switch (definition.getType()) {
            case INT -> assertEquals(expected.asInt(), reader.longValue(column));
            case BIGINT -> assertEquals(expected.asLong(), reader.longValue(column));
            case DATE -> assertEquals(((Value.DateValue) expected).days, reader.longValue(column));
            case TIMESTAMP -> assertEquals(((Value.TimestampValue) expected).micros, reader.longValue(column));
            case DOUBLE -> assertEquals(Double.doubleToRawLongBits(expected.asDouble()),
                    Double.doubleToRawLongBits(reader.doubleValue(column)));
            case BOOLEAN -> assertEquals(expected.asBoolean(), reader.booleanValue(column));
            case DECIMAL -> {
                BigInteger digits = expected.asBigDecimal().unscaledValue();
                boolean isLong = expected.asBigDecimal().scale() == definition.getScale() && digits.bitLength() < Long.SIZE;
                assertEquals(isLong, reader.isLong(column), expected.toString());
                if (isLong) {
                    assertEquals(digits.longValueExact(), reader.longValue(column));
                } else {
                    assertCorrupt(() -> reader.longValue(column));
                }
            }
            case TIME -> assertEquals(((Value.TimeValue) expected).micros, reader.timeValue(column));
            case BINARY -> {
                assertTrue(reader.textEquals(column, RowCodec.binaryKey(expected)), expected.toString());
                Value other = RandomRows.near(random, expected);
                if (other.getType() == DataType.BINARY) {
                    assertEquals(expected.equals(other), reader.textEquals(column, RowCodec.binaryKey(other)), expected + " = " + other);
                }
            }
            case VARCHAR -> {
                String text = expected.asString();
                assertTrue(reader.textEquals(column, RowCodec.textKey(text)), text);
                String other = random.nextBoolean() || text.isEmpty() ? OTHER_TEXTS[random.nextInt(OTHER_TEXTS.length)]
                        : random.nextBoolean() ? text + "1" : text.substring(0, text.length() - 1);
                assertEquals(text.equals(other), reader.textEquals(column, RowCodec.textKey(other)), text + " = " + other);
            }
        }
    }

    private static void readAll(RowReader reader, List<ColumnDefinition> columns, Random random) {
        assertCorruptOrNothing(reader::standalone);
        assertCorruptOrNothing(reader::values);
        for (int k = 0; k < columns.size(); k++) {
            int c = random.nextInt(columns.size());
            assertCorruptOrNothing(() -> reader.value(c));
            assertCorruptOrNothing(() -> reader.compare(c, RandomRows.row(random, List.of(columns.get(c)))[0]));
            assertCorruptOrNothing(() -> {
                if (reader.isNull(c)) {
                    return;
                }
                switch (columns.get(c).getType()) {
                    case DOUBLE -> reader.doubleValue(c);
                    case BOOLEAN -> reader.booleanValue(c);
                    case VARCHAR -> reader.textEquals(c, RowCodec.textKey("ORD-2026-7"));
                    case BINARY -> reader.textEquals(c, RowCodec.binaryKey(Value.ofBinary(new byte[16])));
                    case TIME -> reader.timeValue(c);
                    default -> {
                        if (reader.isLong(c)) {
                            reader.longValue(c);
                        }
                    }
                }
            });
        }
    }

    private static void assertValues(Value[] expected, Value[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertValue(expected[i], actual[i]);
        }
    }

    private static void assertValue(Value expected, Value actual) {
        assertEquals(expected.getClass(), actual.getClass());
        assertEquals(expected.getType(), actual.getType());
        if (expected instanceof Value.DoubleValue d) {
            assertEquals(Double.doubleToRawLongBits(d.v), Double.doubleToRawLongBits(actual.asDouble()));
        } else {
            assertEquals(RandomRows.exact(expected), RandomRows.exact(actual));
        }
    }

    private static void assertCorrupt(Runnable action) {
        assertEquals(SqlState.INTERNAL_ERROR, assertThrows(SeonSqlException.class, action::run).getSqlState());
    }

    private static void assertCorruptOrNothing(Runnable action) {
        try {
            action.run();
        } catch (SeonSqlException e) {
            assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
        }
    }
}
