package com.seon.seonsql.type;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.RandomRows;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ValueCodecTest {
    private static byte[] encode(Value v) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ValueCodec.write(new DataOutputStream(bytes), v);
        return bytes.toByteArray();
    }

    private static void assertState(SqlState expected, byte[] encoded, boolean isDecimalChecked) {
        SeonSqlException ex = assertThrows(SeonSqlException.class, () -> ValueCodec.read(ByteBuffer.wrap(encoded), isDecimalChecked));
        assertEquals(expected, ex.getSqlState());
    }

    private static byte[] bytes(int... bytes) {
        byte[] result = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            result[i] = (byte) bytes[i];
        }
        return result;
    }

    /** @return the tag, then every number as a zigzag varint */
    private static byte[] numbers(int tag, long... numbers) {
        ByteBuffer buffer = ByteBuffer.allocate(64).put((byte) tag);
        for (long n : numbers) {
            BigInteger rest = BigInteger.valueOf(n).shiftLeft(1);
            rest = n < 0 ? rest.negate().subtract(BigInteger.ONE) : rest;
            while (rest.bitLength() > 7) {
                buffer.put((byte) (rest.intValue() | 0x80));
                rest = rest.shiftRight(7);
            }
            buffer.put(rest.byteValue());
        }
        return Arrays.copyOf(buffer.array(), buffer.position());
    }

    @Test
    @DisplayName("every type comes back with the same type and the same raw value")
    void roundTrip() throws IOException {
        // given
        List<Value> values = List.of(
                Value.ofInt(0), Value.ofInt(Integer.MIN_VALUE), Value.ofInt(Integer.MAX_VALUE),
                Value.ofBigInt(Long.MIN_VALUE), Value.ofBigInt(Long.MAX_VALUE),
                Value.ofDouble(-0.0), Value.ofDouble(Double.MIN_VALUE), Value.ofDouble(Double.NaN), Value.ofDouble(Double.NEGATIVE_INFINITY),
                Value.ofBoolean(true), Value.ofBoolean(false),
                Value.ofVarchar(""), Value.ofVarchar("\ud55c\uae00 \ud83d\ude00 \0 'quoted'"), Value.ofVarchar("x".repeat(70_000)),
                Value.ofDecimal(new BigDecimal("0.00")), Value.ofDecimal(new BigDecimal("-12345678901234567890.1200")),
                Value.ofDecimal(new BigDecimal("1E+999")), Value.ofDecimal(new BigDecimal("-" + "9".repeat(1000) + "." + "9".repeat(1000))),
                Value.ofDate(Date.valueOf("1969-12-31")), Value.ofDate(Date.valueOf("9999-12-31")),
                Value.ofTimestamp(Timestamp.valueOf("1969-12-31 23:59:59.999999999")),
                Value.ofTimestamp(Timestamp.valueOf("2026-03-01 00:30:15.123456789")),
                Value.ofTime(LocalTime.MIDNIGHT), Value.ofTime(LocalTime.of(9, 30)), Value.ofTime(LocalTime.MAX),
                Value.ofBinary(new byte[0]), Value.ofBinary(new byte[] {0, -1}), Value.ofBinary(new byte[16]), Value.ofBinary(new byte[70_000]));

        for (Value v : values) {
            for (boolean isDecimalChecked : new boolean[]{true, false}) {
                // when
                ByteBuffer in = ByteBuffer.wrap(encode(v));
                Value read = ValueCodec.read(in, isDecimalChecked);

                // then
                assertEquals(v.getType(), read.getType());
                assertEquals(RandomRows.exact(v), RandomRows.exact(read));
                assertFalse(in.hasRemaining());
            }
        }
    }

    @Test
    @DisplayName("NULL keeps its type, and an untyped NULL stays untyped")
    void nulls() throws IOException {
        assertNull(ValueCodec.read(ByteBuffer.wrap(encode(Value.NULL)), true).getType());
        for (DataType type : DataType.values()) {
            Value read = ValueCodec.read(ByteBuffer.wrap(encode(Value.ofNull(type))), true);
            assertTrue(read.isNull());
            assertEquals(type, read.getType());
        }
    }

    @Test
    @DisplayName("consecutive values are read one after another from the same buffer")
    void consecutiveValues() throws IOException {
        // given
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        for (Value v : List.of(Value.ofVarchar("a"), Value.NULL, Value.ofInt(7))) {
            ValueCodec.write(out, v);
        }

        // when
        ByteBuffer in = ByteBuffer.wrap(bytes.toByteArray());
        List<String> read = new ArrayList<>();
        while (in.hasRemaining()) {
            read.add(ValueCodec.read(in, true).toString());
        }

        // then
        assertEquals(List.of("a", "NULL", "7"), read);
    }

    @Test
    @DisplayName("an extreme DECIMAL is 22003 as engine input, quickly even when it fills a frame, and readable as stored data")
    void extremeDecimals() throws IOException {
        // given
        BigDecimal huge = new BigDecimal("1E+999999999");
        BigDecimal tiny = new BigDecimal("1E-999999999");
        BigDecimal longDigits = new BigDecimal("1".repeat(2001));

        // when / then
        for (BigDecimal d : List.of(huge, tiny, longDigits)) {
            byte[] encoded = encode(Value.ofStoredDecimal(d));
            assertState(SqlState.NUMERIC_OUT_OF_RANGE, encoded, true);
            assertEquals(d, ValueCodec.read(ByteBuffer.wrap(encoded), false).getRaw());
        }
        byte[] frameSized = encode(Value.ofStoredDecimal(new BigDecimal(BigInteger.ONE.shiftLeft(15 * 8 * 1024 * 1024))));
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertState(SqlState.NUMERIC_OUT_OF_RANGE, frameSized, true));
    }

    @Test
    @DisplayName("a value cut off at any byte is 08P01")
    void truncated() throws IOException {
        for (Value v : List.of(Value.ofInt(1), Value.ofBigInt(1), Value.ofDouble(1), Value.ofBoolean(true), Value.ofVarchar("abc"),
                Value.ofDecimal(new BigDecimal("1.5")), Value.ofDate(Date.valueOf("2026-03-01")),
                Value.ofTimestamp(Timestamp.valueOf("2026-03-01 00:00:00")), Value.ofTime(LocalTime.of(9, 30)),
                Value.ofBinary(new byte[] {1, 2}))) {
            byte[] encoded = encode(v);
            for (int length = 0; length < encoded.length; length++) {
                assertState(SqlState.PROTOCOL_VIOLATION, Arrays.copyOf(encoded, length), true);
            }
        }
    }

    @Test
    @DisplayName("bad tags, lengths, booleans and date fields are 08P01")
    void malformed() {
        int varchar = DataType.VARCHAR.getCode();
        int decimal = DataType.DECIMAL.getCode();
        int timestamp = DataType.TIMESTAMP.getCode();
        int time = DataType.TIME.getCode();
        int binary = DataType.BINARY.getCode();
        for (byte[] encoded : List.of(
                bytes(11), bytes(0x7F), bytes(0x80), bytes(0x8B), bytes(0xFF), bytes(0x40), numbers(0x41, 1, 1), numbers(0xC7, 1, 1),
                numbers(varchar, -1), numbers(varchar, Integer.MIN_VALUE), numbers(varchar, Integer.MAX_VALUE),
                numbers(varchar, Long.MAX_VALUE), numbers(varchar, 2, 3),
                numbers(decimal, 0, 0), numbers(decimal, 0, -1), numbers(decimal, 0, Integer.MAX_VALUE, 1), numbers(decimal, 1L << 31, 1, 1),
                bytes(DataType.BOOLEAN.getCode(), 2),
                numbers(DataType.INT.getCode(), 1L << 31), numbers(DataType.INT.getCode(), Integer.MIN_VALUE - 1L),
                numbers(DataType.DATE.getCode(), Long.MAX_VALUE), numbers(DataType.DATE.getCode(), 106_751_992),
                numbers(timestamp, Long.MIN_VALUE), numbers(timestamp | 0x40, 0, 0), numbers(timestamp | 0x40, 0, -1),
                numbers(timestamp | 0x40, 0, 1000),
                // 60 seconds instead of a minute, 24 hours, more than 64 bits hold
                bytes(time, 0xF1, 1), bytes(time, 0x80, 0x2D), bytes(time, 0xFC, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1),
                bytes(binary, 2, 0), bytes(binary, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 1))) {
            assertState(SqlState.PROTOCOL_VIOLATION, encoded, true);
            assertState(SqlState.PROTOCOL_VIOLATION, encoded, false);
        }
    }

    @Test
    @DisplayName("a number is written in its shortest form; more than 64 bits or a needless last byte is 08P01")
    void varints() throws IOException {
        int bigint = DataType.BIGINT.getCode();
        for (long n : new long[]{0, -1, 63, 64, -64, -65, 1L << 31, Long.MAX_VALUE, Long.MIN_VALUE}) {
            assertArrayEquals(numbers(bigint, n), encode(Value.ofBigInt(n)));
        }
        assertEquals(2, encode(Value.ofInt(-64)).length);
        assertEquals(4, encode(Value.ofDate(Date.valueOf("2026-03-01"))).length);

        for (byte[] encoded : List.of(bytes(bigint, 0x80, 0), bytes(bigint, 0x81, 0x80, 0),
                bytes(bigint, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 2),
                bytes(bigint, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x81, 1),
                bytes(bigint, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF))) {
            assertState(SqlState.PROTOCOL_VIOLATION, encoded, true);
        }
    }

    @Test
    @DisplayName("a TIMESTAMP and a DATE written by a JVM in Seoul show the same wall clock in a JVM in UTC")
    void timeZonesOfTwoJvms() throws Exception {
        // given
        String wallClock = "2026-03-01 00:30:15.123456789";

        // when
        String encoded = ZoneChild.run("Asia/Seoul", "write", wallClock);
        String read = ZoneChild.run("UTC", "read", encoded);

        // then
        assertEquals(wallClock + "|2026-03-01", read);
    }

    /** Runs one side of the codec in a JVM with its own default time zone. */
    static final class ZoneChild {
        private static String run(String zone, String... args) throws Exception {
            List<String> command = new ArrayList<>(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Duser.timezone=" + zone, "-cp", System.getProperty("java.class.path"), ZoneChild.class.getName()));
            command.addAll(List.of(args));
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "child JVM did not exit in time");
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
                assertEquals(0, process.exitValue(), output);
                return output;
            } finally {
                process.destroyForcibly();
            }
        }

        public static void main(String[] args) throws IOException {
            if ("write".equals(args[0])) {
                Timestamp ts = Timestamp.valueOf(args[1]);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                DataOutputStream out = new DataOutputStream(bytes);
                ValueCodec.write(out, Value.ofTimestamp(ts));
                ValueCodec.write(out, Value.ofDate(Date.valueOf(ts.toLocalDateTime().toLocalDate())));
                System.out.println(HexFormat.of().formatHex(bytes.toByteArray()));
            } else {
                ByteBuffer in = ByteBuffer.wrap(HexFormat.of().parseHex(args[1]));
                System.out.println(ValueCodec.read(in, true) + "|" + ValueCodec.read(in, true));
            }
        }
    }
}
