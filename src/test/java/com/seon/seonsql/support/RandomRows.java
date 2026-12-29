package com.seon.seonsql.support;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.UUID;

public final class RandomRows {
    private static final String[] TEXTS = {"", "7", "42", "007", "PAID", "SHIPPED", "ORD-2026-", "\ud55c\uae00", "\ud83d\ude00",
            "0d9f3c1e-5b7a-4c2d-8e6f-001122334455", "0D9F3C1E-5B7A-4C2D-8E6F-001122334455"};

    private RandomRows() {
    }

    public static ColumnDefinition column(DataType type, int scale) {
        return new ColumnDefinition("c", type, true, false, false, false, null, 0, scale == 0 ? 0 : 12, scale);
    }

    public static List<ColumnDefinition> columns(Random random, int count) {
        List<ColumnDefinition> columns = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            DataType type = DataType.values()[random.nextInt(DataType.values().length)];
            columns.add(column(type, type == DataType.DECIMAL ? random.nextInt(3) : type == DataType.TIME ? 6 : 0));
        }
        return columns;
    }

    /** @return the same columns with a name of their own each, as a table needs them */
    public static List<ColumnDefinition> named(List<ColumnDefinition> columns) {
        List<ColumnDefinition> named = new ArrayList<>();
        for (ColumnDefinition c : columns) {
            named.add(new ColumnDefinition("c" + named.size(), c.getType(), true, false, false, false, null, 0, c.getPrecision(), c.getScale()));
        }
        return named;
    }

    public static Value[] row(Random random, List<ColumnDefinition> columns) {
        return columns.stream().map(c -> random.nextInt(8) == 0 ? Value.ofNull(c.getType()) : value(random, c)).toArray(Value[]::new);
    }

    /** @return what equals has to compare to tell every difference: a java.sql.Time lacks microseconds, an array has no equals */
    public static Object exact(Value v) {
        return v.getType() == DataType.TIME || v.getType() == DataType.BINARY ? v.toString() : v.getRaw();
    }

    /** @return the same letters for the same seed; rows made of them share nothing a page could leave out */
    public static String text(long seed, int length) {
        return new Random(seed * 1_000_003 + length).ints(length, 'a', 'z' + 1)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    /** @return a row of exactly this many bytes, 4 at least, for one VARCHAR column */
    public static byte[] textRow(long seed, int bytes) {
        List<ColumnDefinition> columns = List.of(column(DataType.VARCHAR, 0));
        for (int length = bytes - 1; length >= 0; length--) {
            byte[] row = RowCodec.encode(new Value[] {Value.ofVarchar(text(seed, length))}, columns);
            if (row.length == bytes) {
                return row;
            }
        }
        throw new IllegalArgumentException("No row has " + bytes + " bytes");
    }

    /** @return a value that is a little different from v, or the same in another type or with another scale */
    public static Value near(Random random, Value v) {
        if (v.isNull()) {
            return v;
        }
        return switch (v.getType()) {
            case INT, BIGINT -> switch (random.nextInt(4)) {
                case 0 -> Value.ofBigInt(v.asLong());
                case 1 -> Value.ofBigInt(v.asLong() + random.nextInt(3) - 1);
                case 2 -> Value.ofDecimal(BigDecimal.valueOf(v.asLong(), random.nextInt(2)));
                default -> Value.ofInt((int) v.asLong());
            };
            case DECIMAL -> {
                BigDecimal d = v.asBigDecimal();
                yield Value.ofDecimal(random.nextBoolean() ? d.setScale(d.scale() + random.nextInt(3)) : d.add(BigDecimal.valueOf(random.nextInt(3) - 1, 3)));
            }
            case DOUBLE -> random.nextBoolean() ? Value.ofDouble(-v.asDouble()) : Value.ofDouble(Math.nextUp(v.asDouble()));
            case VARCHAR -> {
                String s = v.asString();
                int at = random.nextInt(s.length() + 1);
                String[] pieces = {"", "0", "9", "a", "f", "A", "-", "\0", "\u007f", "\u0080", "\u00e9", "\ud55c", "\ud83d\ude00", "\uffff"};
                String piece = pieces[random.nextInt(pieces.length)];
                yield Value.ofVarchar(s.substring(0, at) + piece + (random.nextBoolean() ? s.substring(at) : ""));
            }
            case TIME -> random.nextInt(4) == 0 ? Value.ofVarchar(v.asString())
                    : Value.ofTime(v.asLocalTime().plusNanos(1000L * (random.nextInt(3) - 1)));
            case BINARY -> {
                byte[] bytes = (byte[]) v.getRaw();
                if (random.nextInt(4) == 0) {
                    yield Value.ofVarchar(v.asString());
                }
                if (bytes.length > 0 && random.nextBoolean()) {
                    bytes[random.nextInt(bytes.length)] ^= (byte) (1 << random.nextInt(8));
                    yield Value.ofBinary(bytes);
                }
                yield Value.ofBinary(Arrays.copyOf(bytes, Math.max(0, bytes.length + random.nextInt(3) - 1)));
            }
            default -> v;
        };
    }

    private static Value value(Random random, ColumnDefinition column) {
        long any = random.nextLong() >> random.nextInt(64);
        return switch (column.getType()) {
            case INT -> Value.ofInt((int) any);
            case BIGINT -> Value.ofBigInt(any);
            case DOUBLE -> Value.ofDouble(random.nextBoolean() ? any / 4.0 : Double.longBitsToDouble(random.nextLong()));
            case BOOLEAN -> Value.ofBoolean(random.nextBoolean());
            case DATE -> Value.ofDate(LocalDate.ofEpochDay(any % 100_000_000));
            case TIMESTAMP -> {
                long[] units = {1_000_000_000L, 1_000_000L, 1000L};
                LocalDateTime base = LocalDateTime.of(random.nextInt(8) == 0 ? 1931 : 2026, 1, 1, 0, 0);
                yield Value.ofTimestamp(base.plusNanos(random.nextInt() * units[random.nextInt(3)]));
            }
            case TIME -> {
                long[] units = {60_000_000_000L, 1_000_000_000L, 1_000_000L, 1000L};
                long unit = units[random.nextInt(4)];
                yield Value.ofTime(LocalTime.ofNanoOfDay(random.nextLong(86_400_000_000_000L / unit) * unit));
            }
            case BINARY -> {
                byte[] bytes = new byte[random.nextInt(3) == 0 ? 16 : random.nextInt(random.nextInt(8) == 0 ? 300 : 20)];
                random.nextBytes(bytes);
                yield Value.ofBinary(random.nextInt(4) > 0 ? bytes : TEXTS[random.nextInt(TEXTS.length)].getBytes(StandardCharsets.UTF_8));
            }
            case DECIMAL -> Value.ofDecimal(random.nextInt(4) == 0
                    ? new BigDecimal(new BigInteger(random.nextInt(200), random), random.nextInt(9))
                    : BigDecimal.valueOf(any, column.getScale()));
            case VARCHAR -> Value.ofVarchar(switch (random.nextInt(5)) {
                case 0 -> "ORD-2026-" + random.nextInt(1000);
                case 1 -> String.valueOf(random.nextInt(100_000));
                case 2 -> new UUID(random.nextLong(), random.nextLong()).toString();
                case 3 -> "ORD-2026-".repeat(random.nextInt(20));
                default -> TEXTS[random.nextInt(TEXTS.length)];
            });
        };
    }
}
