package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.RandomRows;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowCodecTest {
    private static void assertBytes(String hex, Value v, int scale) {
        List<ColumnDefinition> columns = List.of(RandomRows.column(v.getType(), scale));
        byte[] row = RowCodec.encode(new Value[]{v}, columns);
        assertEquals(hex, HexFormat.of().formatHex(row), v.toString());
        assertSame(new Value[]{v}, RowCodec.decode(row, columns));
    }

    private static void assertSame(Value[] expected, Value[] actual) {
        assertEquals(expected.length, actual.length);
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i].getType(), actual[i].getType());
            if (expected[i] instanceof Value.DoubleValue d) {
                assertEquals(Double.doubleToRawLongBits(d.v), Double.doubleToRawLongBits(actual[i].asDouble()));
            } else {
                assertEquals(RandomRows.exact(expected[i]), RandomRows.exact(actual[i]));
            }
        }
    }

    private static void assertCorrupt(byte[] row, List<ColumnDefinition> columns) {
        SeonSqlException e = assertThrows(SeonSqlException.class, () -> RowCodec.decode(row, columns));
        assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
    }

    @Test
    @DisplayName("every form has exactly these bytes; changing them needs a new file format")
    void fixedBytes() {
        assertBytes("0100", Value.ofNull(DataType.INT), 0);
        assertBytes("0101", Value.ofInt(0), 0);
        assertBytes("010201", Value.ofInt(-1), 0);
        assertBytes("01035802", Value.ofInt(300), 0);
        assertBytes("0109ffffffffffffffff", Value.ofBigInt(Long.MIN_VALUE), 0);
        assertBytes("0101", Value.ofBoolean(false), 0);
        assertBytes("010a", Value.ofBoolean(true), 0);
        assertBytes("01033ff0", Value.ofDouble(1.0), 0);
        assertBytes("010280", Value.ofDouble(-0.0), 0);
        assertBytes("010202", Value.ofDate(LocalDate.of(1970, 1, 2)), 0);
        assertBytes("010201", Value.ofTimestamp(LocalDateTime.of(1969, 12, 31, 23, 59, 59, 999_999_000)), 0);
        assertBytes("0102c8", Value.ofDecimal(new BigDecimal("1.00")), 2);
        assertBytes("010b01020f", Value.ofDecimal(new BigDecimal("1.5")), 2);
        assertBytes("010c00", Value.ofVarchar(""), 0);
        assertBytes("010c0137", Value.ofVarchar("7"), 0);
        assertBytes("010c026162", Value.ofVarchar("ab"), 0);
        assertBytes("010e0242", Value.ofVarchar("42"), 0);
        assertBytes("010e03007f", Value.ofVarchar("007"), 0);
        assertBytes("010d00112233445566778899aabbccddeeff", Value.ofVarchar("00112233-4455-6677-8899-aabbccddeeff"), 0);
        assertBytes("0101", Value.ofTime(LocalTime.MIDNIGHT), 6);
        assertBytes("0103e808", Value.ofTime(LocalTime.of(9, 30)), 6);
        assertBytes("01049d1602", Value.ofTime(LocalTime.of(9, 30, 15)), 6);
        assertBytes("01054e532808", Value.ofTime(LocalTime.parse("09:30:15.123")), 6);
        assertBytes("0106036885dd1f", Value.ofTime(LocalTime.parse("09:30:15.123456")), 6);
        assertBytes("010c00", Value.ofBinary(new byte[0]), 0);
        assertBytes("010c0300ff37", Value.ofBinary(new byte[] {0, -1, '7'}), 0);
        assertBytes("010d00112233445566778899aabbccddeeff", Value.ofBinary(HexFormat.of().parseHex("00112233445566778899aabbccddeeff")), 0);
    }

    @Test
    @DisplayName("the limits of every type come back unchanged")
    void limits() {
        List<Value> values = List.of(
                Value.ofInt(Integer.MIN_VALUE), Value.ofInt(Integer.MAX_VALUE), Value.ofBigInt(Long.MIN_VALUE), Value.ofBigInt(Long.MAX_VALUE),
                Value.ofDouble(Double.NaN), Value.ofDouble(Double.longBitsToDouble(0x7ff0000000000001L)), Value.ofDouble(Double.MIN_VALUE),
                Value.ofDouble(Double.MAX_VALUE), Value.ofDouble(Double.NEGATIVE_INFINITY), Value.ofEpochDay(Value.MAX_EPOCH_DAY),
                Value.ofEpochDay(-Value.MAX_EPOCH_DAY), Value.ofDate(LocalDate.of(1582, 10, 10)), Value.ofEpochMicros(Long.MAX_VALUE, 0),
                Value.ofEpochMicros(-Value.MAX_EPOCH_DAY * Value.MICROS_PER_DAY, 0), Value.ofDecimal(BigDecimal.valueOf(Long.MIN_VALUE)),
                Value.ofDecimal(new BigDecimal("9223372036854775808")), Value.ofDecimal(new BigDecimal("1E+999")),
                Value.ofDecimal(new BigDecimal("-" + "9".repeat(1000) + "." + "9".repeat(1000))),
                Value.ofVarchar("00112233-4455-6677-8899-AABBCCDDEEFF"), Value.ofVarchar("00112233-4455-6677-8899-aabbccddeefg"),
                Value.ofVarchar("9".repeat(127)), Value.ofVarchar("9".repeat(70_001)), Value.ofVarchar("x".repeat(128)),
                Value.ofVarchar("\ud55c\uae00 \ud83d\ude00 \0"), Value.ofVarchar("x".repeat(70_000)));
        for (Value v : values) {
            List<ColumnDefinition> columns = List.of(RandomRows.column(v.getType(), 0));
            assertSame(new Value[]{v}, RowCodec.decode(RowCodec.encode(new Value[]{v}, columns), columns));
        }
    }

    @Test
    @DisplayName("random rows come back unchanged, encode to the same bytes again, and damaged ones never read outside")
    void randomRows() {
        Random random = new Random(18);
        for (int round = 0; round < 3000; round++) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, 1 + random.nextInt(12));
            Value[] values = RandomRows.row(random, columns);

            // when
            byte[] row = RowCodec.encode(values, columns);
            Value[] decoded = RowCodec.decode(row, columns);

            // then
            assertSame(values, decoded);
            assertArrayEquals(row, RowCodec.encode(decoded, columns));
            assertCorrupt(Arrays.copyOf(row, random.nextInt(row.length)), columns);
            assertCorrupt(Arrays.copyOf(row, row.length + 1), columns);
            for (int i = 0; i < row.length; i++) {
                byte[] damaged = row.clone();
                damaged[i] ^= (byte) (1 + random.nextInt(255));
                try {
                    RowCodec.decode(damaged, columns);
                } catch (SeonSqlException e) {
                    assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
                }
            }
        }
    }

    @Test
    @DisplayName("code 15 is an error for every type")
    void unusedCode() {
        for (DataType type : DataType.values()) {
            assertCorrupt(new byte[]{1, 15, 2, 0x42}, List.of(RandomRows.column(type, 0)));
        }
    }

    @Test
    @DisplayName("127 columns and more take a longer head; missing columns are NULL and surplus ones an error")
    void columnCounts() {
        Random random = new Random(127);
        for (int count : new int[]{0, 1, 126, 127, 128, 700}) {
            // given
            List<ColumnDefinition> columns = RandomRows.columns(random, count);
            Value[] values = RandomRows.row(random, columns);
            List<ColumnDefinition> more = new ArrayList<>(columns);
            more.add(RandomRows.column(DataType.VARCHAR, 0));

            // when
            byte[] row = RowCodec.encode(values, columns);
            Value[] decoded = RowCodec.decode(row, more);

            // then
            assertSame(values, Arrays.copyOf(decoded, count));
            assertTrue(decoded[count].isNull());
            assertCorrupt(RowCodec.encode(decoded, more), columns);
        }
    }

    @Test
    @DisplayName("values are fitted to the column: nanoseconds are rounded and a lone surrogate becomes a question mark")
    void fittedValues() {
        // given
        List<ColumnDefinition> columns = List.of(RandomRows.column(DataType.TIMESTAMP, 0), RandomRows.column(DataType.VARCHAR, 0),
                RandomRows.column(DataType.BIGINT, 0));
        Value[] values = {Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0, 0, 1500)), Value.ofVarchar("a\ud800"), Value.ofInt(5)};

        // when
        Value[] decoded = RowCodec.decode(RowCodec.encode(values, columns), columns);

        // then
        assertEquals(LocalDateTime.of(2026, 1, 1, 0, 0, 0, 2000), decoded[0].asLocalDateTime());
        assertEquals("a?", decoded[1].asString());
        assertEquals(5L, decoded[2].getRaw());
    }
}
