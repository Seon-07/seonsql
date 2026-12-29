package com.seon.seonsql.index;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/** Keys that are close together, far apart, equal in different spellings, and at the ends of their types. */
final class RandomKeys {
    enum Kind {
        INT, BIGINT, DOUBLE, DECIMAL, BOOLEAN, DATE, TIMESTAMP, UUID_TEXT, UPPER_HEX, NUMBERED, WORD, ANY_TEXT, TIME, UUID_BYTES, BYTES
    }

    private static final List<String> PIECES = List.of("a", "b", "ab", "0", "9", ":", "g", "A", "-", " ", "\0", "\u00ff", "\u0100",
            "\uac00", "\ub098", "\ud7a3", "\ue000", "\uffff", "\ud83d\ude00", "\ud83d\ude01", "abcdefgh", "\uac00\ub098\ub2e4\ub77c");

    private final Random random;
    private final Kind[] kinds;
    private final int nullPercent;
    /** Same start for all, so the first 16 hex digits do not tell every pair apart. */
    private final long uuidStart;
    /** Values that most keys share in the columns before the last, or null. */
    private Value[][] shared;

    RandomKeys(Random random, int width, int nullPercent) {
        this.random = random;
        this.kinds = new Kind[width];
        for (int i = 0; i < width; i++) {
            kinds[i] = Kind.values()[random.nextInt(Kind.values().length)];
        }
        this.nullPercent = nullPercent;
        this.uuidStart = random.nextLong();
    }

    /** @return keys with few different values in the columns before the last, as in an index on (member, time) */
    static RandomKeys withFewLeadingValues(Random random, int width, int nullPercent) {
        RandomKeys keys = new RandomKeys(random, width, nullPercent);
        Value[][] shared = new Value[width - 1][];
        for (int i = 0; i < shared.length; i++) {
            shared[i] = new Value[1 + random.nextInt(6)];
            for (int k = 0; k < shared[i].length; k++) {
                shared[i][k] = keys.value(keys.kinds[i], false);
            }
        }
        keys.shared = shared;
        return keys;
    }

    int width() {
        return kinds.length;
    }

    /** @param isConstant true for a key a query may look for but no row can hold, such as a TIMESTAMP with nanoseconds */
    IndexKey key(boolean isConstant) {
        Value[] values = new Value[kinds.length];
        for (int i = 0; i < values.length; i++) {
            boolean isShared = shared != null && i < shared.length && random.nextInt(20) > 0;
            values[i] = isShared ? shared[i][random.nextInt(shared[i].length)] : value(kinds[i], isConstant);
        }
        return new IndexKey(values);
    }

    private Value value(Kind kind, boolean isConstant) {
        if (random.nextInt(100) < nullPercent) {
            return random.nextBoolean() ? Value.NULL : Value.ofNull(typeOf(kind));
        }
        boolean isNear = random.nextInt(4) != 0;
        return switch (kind) {
            case INT -> {
                int v = isNear ? 1000 + random.nextInt(60) : pick(Integer.MIN_VALUE, Integer.MAX_VALUE, 0, random.nextInt());
                yield isConstant && random.nextBoolean() ? Value.ofBigInt(v) : Value.ofInt(v);
            }
            case BIGINT -> isConstant && random.nextBoolean() ? Value.ofInt(random.nextInt(2000)) : Value.ofBigInt(
                    isNear ? 1000 + random.nextInt(60) : pick(Long.MIN_VALUE, Long.MAX_VALUE, -1L, random.nextLong()));
            case DOUBLE -> Value.ofDouble(isNear ? random.nextInt(9) / 4.0 - 1 : pick(-0.0, Double.NaN, Double.NEGATIVE_INFINITY,
                    Double.POSITIVE_INFINITY, Double.MIN_VALUE, -Double.MAX_VALUE, random.nextGaussian() * 1e200));
            case DECIMAL -> Value.ofDecimal(isNear ? new BigDecimal(random.nextInt(60) - 20).movePointLeft(1).setScale(1 + random.nextInt(4))
                    : new BigDecimal(new BigInteger(random.nextInt(120), random), random.nextInt(40)).multiply(pick(BigDecimal.ONE.negate(), BigDecimal.ONE)));
            case BOOLEAN -> Value.ofBoolean(random.nextBoolean());
            case DATE -> Value.ofDate(LocalDate.ofEpochDay(isNear ? 20_000 + random.nextInt(60) : random.nextInt(2_000_000) - 1_000_000));
            case TIMESTAMP -> {
                LocalDateTime at = LocalDateTime.of(2026, 1, 1, 0, 0).plusNanos(1000L * random.nextInt(40));
                at = isNear ? at : at.plusSeconds(random.nextInt());
                yield Value.ofTimestamp(isConstant ? at.plusNanos(random.nextInt(3) * 499) : at);
            }
            case UUID_TEXT -> Value.ofVarchar(new UUID(isNear ? uuidStart + random.nextInt(4) : random.nextLong(), random.nextInt(50)).toString());
            case UPPER_HEX -> Value.ofVarchar(Integer.toHexString(isNear ? 0xABC000 + random.nextInt(300) : random.nextInt()).toUpperCase());
            case NUMBERED -> Value.ofVarchar("ORD-2026-" + String.format("%07d", isNear ? 500 + random.nextInt(900) : random.nextInt(9_999_999)));
            case WORD -> Value.ofVarchar(List.of("PAID", "READY", "CANCEL", "PAID ", "").get(random.nextInt(5)));
            case ANY_TEXT -> {
                StringBuilder text = new StringBuilder();
                for (int i = random.nextInt(4); i > 0; i--) {
                    text.append(PIECES.get(random.nextInt(PIECES.size())));
                }
                yield Value.ofVarchar(text.toString());
            }
            case TIME -> Value.ofTime(isNear ? LocalTime.of(9, 30).plusNanos(1000L * random.nextInt(60))
                    : pick(LocalTime.MIN, LocalTime.MAX, LocalTime.ofSecondOfDay(random.nextInt(86_400))));
            case UUID_BYTES -> Value.ofBinary(ByteBuffer.allocate(16).putLong(isNear ? uuidStart + random.nextInt(4) : random.nextLong())
                    .putLong(random.nextInt(50)).array());
            case BYTES -> {
                byte[] bytes = new byte[random.nextInt(12)];
                for (int i = isNear ? 6 : 0; i < bytes.length; i++) {
                    bytes[i] = pick((byte) 0, (byte) 1, (byte) 0x7F, (byte) 0x80, (byte) 0xFF);
                }
                yield Value.ofBinary(bytes);
            }
        };
    }

    private static DataType typeOf(Kind kind) {
        return switch (kind) {
            case INT -> DataType.INT;
            case BIGINT -> DataType.BIGINT;
            case DOUBLE -> DataType.DOUBLE;
            case DECIMAL -> DataType.DECIMAL;
            case BOOLEAN -> DataType.BOOLEAN;
            case DATE -> DataType.DATE;
            case TIMESTAMP -> DataType.TIMESTAMP;
            case TIME -> DataType.TIME;
            case UUID_BYTES, BYTES -> DataType.BINARY;
            default -> DataType.VARCHAR;
        };
    }

    @SafeVarargs
    private <T> T pick(T... values) {
        return values[random.nextInt(values.length)];
    }

    @Override
    public String toString() {
        return List.of(kinds).toString();
    }
}
