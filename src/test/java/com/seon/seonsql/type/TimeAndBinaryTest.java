package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.PageTemplate;
import com.seon.seonsql.support.RandomRows;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.Time;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimeAndBinaryTest {
    private static final List<ColumnDefinition> TIME = List.of(RandomRows.column(DataType.TIME, 6));
    private static final List<ColumnDefinition> BINARY = List.of(RandomRows.column(DataType.BINARY, 0));
    private static final long MICROS_PER_DAY = 86_400_000_000L;

    private static byte[] row(Value v) {
        return RowCodec.encode(new Value[] {v}, v.getType() == DataType.TIME ? TIME : BINARY);
    }

    private static Value read(PageTemplate template, byte[] stored, List<ColumnDefinition> columns) {
        RowReader reader = new RowReader(columns);
        reader.template(template.bytes(), 0, template.bytes().length);
        reader.row(stored, 0, stored.length);
        return reader.value(0);
    }

    private static void assertState(SqlState expected, Runnable action) {
        assertEquals(expected, assertThrows(SeonSqlException.class, action::run).getSqlState());
    }

    private static byte[] blob(int length) {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    @ParameterizedTest
    @CsvSource({"00:00,0", "00:01,1", "01:03,1", "01:04,2", "09:30,2", "23:59,2", "00:00:01,1", "09:30:15,3", "23:59:59,3",
            "00:00:00.001,1", "09:30:15.123,4", "23:59:59.999,4", "00:00:00.000001,1", "09:30:15.123456,5", "23:59:59.999999,5"})
    @DisplayName("A TIME takes only the bytes of its largest unit, in a row and in a page")
    void timeSizes(String time, int bytes) {
        byte[] row = row(Value.ofTime(LocalTime.parse(time)));
        PageTemplate template = PageTemplate.create(row, TIME, PageTemplate.EMPTY, List.of(row));
        assertEquals(2 + bytes, row.length);
        assertEquals(2 + bytes, template.toPage(row).length);
    }

    @ParameterizedTest
    @CsvSource({"0,1", "1,2", "15,16", "16,16", "17,18", "127,128", "128,130", "300,302"})
    @DisplayName("A BINARY takes its bytes and their count, and no count for 16 bytes, in a row and in a page")
    void binarySizes(int length, int bytes) {
        byte[] row = row(Value.ofBinary(blob(length)));
        PageTemplate template = PageTemplate.create(row, BINARY, PageTemplate.EMPTY, List.of(row));
        assertEquals(2 + bytes, row.length);
        assertEquals(2 + bytes, template.toPage(row).length);
        assertArrayEquals(blob(length), (byte[]) read(template, template.toPage(row), BINARY).getRaw());
    }

    @Test
    @DisplayName("Every second of the day and random microseconds come back, in the order of the clock, from a row and from a page")
    void timeRoundTrip() {
        // given
        List<Long> times = new ArrayList<>();
        for (long second = 0; second < 86_400; second++) {
            times.add(second * 1_000_000);
        }
        Random random = new Random(9);
        for (int i = 0; i < 50_000; i++) {
            times.add(random.nextLong(MICROS_PER_DAY));
            times.add(random.nextLong(MICROS_PER_DAY / 1000) * 1000);
        }
        byte[] first = row(Value.ofTime(LocalTime.NOON));
        PageTemplate template = PageTemplate.create(first, TIME, PageTemplate.EMPTY, List.of(first));
        RowReader reader = new RowReader(TIME);
        reader.template(template.bytes(), 0, template.bytes().length);
        long last = 0;

        for (long micros : times) {
            // when
            byte[] row = row(Value.ofMicroOfDay(micros));
            byte[] stored = template.toPage(row);
            reader.row(stored, 0, stored.length);

            // then
            assertEquals(micros, ((Value.TimeValue) RowCodec.decode(row, TIME)[0]).micros);
            assertEquals(micros, reader.timeValue(0));
            assertEquals(Long.signum(Long.compare(micros, last)), Integer.signum(reader.compare(0, Value.ofMicroOfDay(last))));
            assertArrayEquals(row, reader.standalone());
            last = micros;
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {
            60L << 2 | 1, 0 | 1, 0 | 2, 0 | 3, 1000L << 2 | 2, 1000L << 2 | 3, 1440L << 2, 86_400L << 2 | 1, 86_400_001L << 2 | 2, 86_400_000_001L << 2 | 3,
            -1, Long.MIN_VALUE, 1L << 61, 153_722_867_281L << 2, (1L << 62) - 4})
    @DisplayName("A stored TIME of another unit than the largest, or of 24 hours and more, is an error")
    void damagedTime(long raw) {
        assertEquals(-1, RowCodec.timeMicros(raw));
        int length = 8 - Long.numberOfLeadingZeros(raw) / 8;
        byte[] row = new byte[2 + length];
        row[0] = 1;
        row[1] = (byte) (RowCodec.ZERO + length);
        for (int i = 0; i < length; i++) {
            row[2 + i] = (byte) (raw >>> 8 * i);
        }
        assertState(SqlState.INTERNAL_ERROR, () -> RowCodec.decode(row, TIME));
        assertState(SqlState.INTERNAL_ERROR, () -> read(PageTemplate.EMPTY, row, TIME));
    }

    @ParameterizedTest
    @ValueSource(strings = {"010c10000102030405060708090a0b0c0d0e0f", "010e0242", "010b01020f", "010a", "010201", "0101", "010c0461", "010d00"})
    @DisplayName("A stored BINARY of 16 bytes with a count, of another code, or cut off is an error")
    void damagedBinary(String hex) {
        byte[] row = HexFormat.of().parseHex(hex);
        assertState(SqlState.INTERNAL_ERROR, () -> RowCodec.decode(row, BINARY));
        assertState(SqlState.INTERNAL_ERROR, () -> read(PageTemplate.EMPTY, row, BINARY));
    }

    @Test
    @DisplayName("BINARY values are ordered by unsigned bytes and equal by content, and an array changed outside changes no value")
    void binaryValues() {
        // given
        byte[] mine = {1, 2};
        Value v = Value.fromJavaObject(mine);

        // when
        mine[0] = 9;
        ((byte[]) v.getRaw())[1] = 9;

        // then
        assertArrayEquals(new byte[] {1, 2}, (byte[]) v.getRaw());
        assertEquals(Value.ofBinary(new byte[] {1, 2}), v);
        assertEquals(Value.ofBinary(new byte[] {1, 2}).hashCode(), v.hashCode());
        assertNotEquals(Value.ofBinary(new byte[] {1, 3}), v);
        List<String> ordered = List.of("", "00", "01", "0100", "7f", "80", "ff", "ff00");
        for (int i = 0; i < ordered.size(); i++) {
            for (int k = 0; k < ordered.size(); k++) {
                Value a = Value.ofBinary(HexFormat.of().parseHex(ordered.get(i)));
                Value b = Value.ofBinary(HexFormat.of().parseHex(ordered.get(k)));
                assertEquals(Integer.compare(i, k), Integer.signum(a.compareTo(b)));
            }
        }
    }

    @Test
    @DisplayName("BINARY becomes the text that 3.1.0 stored, and a UUID text becomes 16 bytes, any other text its UTF-8 bytes")
    void binaryAndText() {
        String uuid = "0d9f3c1e-5b7a-4c2d-8e6f-001122334455";
        Value bytes = Value.coerce(Value.ofVarchar(uuid), DataType.BINARY);
        assertArrayEquals(HexFormat.of().parseHex("0d9f3c1e5b7a4c2d8e6f001122334455"), (byte[]) bytes.getRaw());
        assertEquals(uuid, Value.coerce(bytes, DataType.VARCHAR).getRaw());
        assertEquals(bytes, Value.coerce(Value.fromJavaObject(UUID.fromString(uuid)), DataType.BINARY));
        assertEquals("AAE=", Value.coerce(Value.ofBinary(new byte[] {0, 1}), DataType.VARCHAR).getRaw());
        for (String text : List.of(uuid.toUpperCase(), "0d9F3c1E-5b7A-4c2D-8e6F-001122334455")) {
            assertEquals(bytes, Value.coerce(Value.ofVarchar(text), DataType.BINARY));
            assertEquals(bytes, Value.binaryEqualTo(text));
            assertArrayEquals((byte[]) bytes.getRaw(), Value.ofVarchar(text).asBytes());
            assertEquals(0, Value.ofVarchar(text).compareTo(bytes));
            assertEquals(0, bytes.compareTo(Value.ofVarchar(text)));
            assertNotEquals(0, Value.ofVarchar(text).compareTo(Value.ofVarchar(uuid)));
        }
        assertEquals(36, ((byte[]) Value.coerce(Value.ofVarchar(uuid.replace('d', 'g')), DataType.BINARY).getRaw()).length);
        assertArrayEquals(new byte[] {(byte) 0xEA, (byte) 0xB0, (byte) 0x80}, (byte[]) Value.coerce(Value.ofVarchar("\uac00"), DataType.BINARY).getRaw());

        assertEquals(0, Value.ofVarchar("AAE=").compareTo(Value.ofBinary(new byte[] {0, 1})));
        assertEquals(bytes, Value.binaryEqualTo(uuid));
        assertEquals(Value.ofBinary(new byte[] {0, 1}), Value.binaryEqualTo("AAE="));
        // AAF= has bits that no encoder writes, 24 letters would be 16 bytes, which are shown as a UUID
        for (String none : List.of("AAF=", "AAE", "abc", "AAAAAAAAAAAAAAAAAAAAAA==", "aae=")) {
            assertNull(Value.binaryEqualTo(none), none);
        }
        Random random = new Random(16);
        for (int i = 0; i < 5000; i++) {
            Value v = Value.ofBinary(blob(random.nextInt(40)));
            assertEquals(v, Value.binaryEqualTo(v.asString()));
            // the case of Base64 matters
            Value upper = Value.ofVarchar(v.asString().toUpperCase());
            assertEquals(v.equals(Value.binaryEqualTo(upper.asString())), upper.compareTo(v) == 0);
        }
    }

    @ParameterizedTest
    @CsvSource({"12:30,12:30:00", "9:5,09:05:00", "' 12:30:15 ',12:30:15", "12:30:15.5,12:30:15.5", "12:30:15.1234567,12:30:15.123457",
            "23:59:59.9999999,23:59:59.999999", "00:00:00.000001,00:00:00.000001"})
    @DisplayName("Text becomes a TIME of microseconds")
    void timeFromText(String text, String expected) {
        assertEquals(expected, Value.coerce(Value.ofVarchar(text), DataType.TIME).asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"24:00:00", "10", "12:30:60", "12:30:15.", "", "abc", "12:60", "-1:00", "2026-01-01 12:30:15", "12:30:15.1234567890"})
    @DisplayName("Text that is no time of day is the error of an unreadable date")
    void unreadableTime(String text) {
        assertState(SqlState.DATA_TYPE_MISMATCH, () -> Value.coerce(Value.ofVarchar(text), DataType.TIME));
    }

    @ParameterizedTest
    @CsvSource({"23:59:59.9,0,23:59:59", "00:00:00.5,0,00:00:01", "00:00:00.499999,0,00:00:00", "12:30:15.999999,0,12:30:16",
            "23:59:59.999999,3,23:59:59.999", "12:30:15.123456,3,12:30:15.123", "12:30:15.1235,3,12:30:15.124", "12:30:15.123456,6,12:30:15.123456"})
    @DisplayName("TIME(n) rounds to n digits but never to the next day, as H2 does")
    void timeDigits(String text, int digits, String expected) {
        ColumnDefinition column = RandomRows.column(DataType.TIME, digits);
        assertEquals(expected, ColumnAssignment.assign(Value.ofVarchar(text), column).asString());
        assertEquals(expected, ColumnAssignment.assign(Value.ofTime(LocalTime.parse(text)), column).asString());
        assertEquals(expected, ColumnAssignment.assign(Value.ofTimestamp(LocalDateTime.parse("2026-03-01T" + text)), column).asString());
    }

    @Test
    @DisplayName("java.sql.Time keeps milliseconds in both directions, also before 1970")
    void sqlTime() {
        Time time = new Time(Time.valueOf("09:30:15").getTime() + 123);
        assertEquals("09:30:15.123", Value.fromJavaObject(time).asString());
        assertEquals(time, Value.fromJavaObject(time).getRaw());
        Time before = new Time(Time.valueOf("09:30:15").getTime() - 86_400_000L + 7);
        assertEquals("09:30:15.007", Value.fromJavaObject(before).asString());
        assertEquals(LocalTime.of(9, 30, 15, 7_000_000), Value.fromJavaObject(before).asLocalTime());
    }

    @Test
    @DisplayName("Numbers, booleans and dates are neither TIME nor BINARY")
    void otherTypes() {
        for (Value v : List.of(Value.ofInt(1), Value.ofDouble(1), Value.ofBoolean(true), Value.ofEpochDay(1))) {
            assertState(SqlState.DATA_TYPE_MISMATCH, () -> Value.coerce(v, DataType.TIME));
            assertState(SqlState.DATA_TYPE_MISMATCH, () -> Value.coerce(v, DataType.BINARY));
        }
        assertState(SqlState.DATA_TYPE_MISMATCH, () -> Value.coerce(Value.ofTime(LocalTime.NOON), DataType.TIMESTAMP));
        assertFalse(Value.coerce(Value.ofNull(DataType.BINARY), DataType.TIME).getType() == DataType.BINARY);
        assertTrue(Value.coerce(Value.ofNull(DataType.TIME), DataType.BINARY).isNull());
    }
}
