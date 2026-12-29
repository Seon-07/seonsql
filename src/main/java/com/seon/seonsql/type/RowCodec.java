package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** A row that is read on its own: column count, a 4-bit code per column, all numbers, then all other contents. */
public final class RowCodec {
    // Recovery needs equal rows to have equal bytes: one code and length per value, texts try UUID, DIGITS, then TEXT.
    public static final int NULL = 0;
    /** The number 0 or FALSE. The codes up to MAX_NUMBER are little-endian numbers of one more byte each. */
    public static final int ZERO = 1;
    public static final int MAX_NUMBER = 9;
    public static final int TRUE = 10;
    /** A DECIMAL of another scale than its column or over 64 bits: length, scale, big-endian digits. */
    public static final int DECIMAL = 11;
    public static final int TEXT = 12;
    /** 16 bytes for a text that UUID.toString prints, or a BINARY of 16 bytes; BINARY of other lengths is TEXT. */
    public static final int UUID_TEXT = 13;
    /** Two or more digits, two in a byte; an odd last one is followed by the bits 1111. */
    public static final int DIGITS = 14;
    /** Set in the first byte of a row that needs the template of its page to be read. */
    public static final int PAGE_FORM = 0x80;

    private static final int LONG_COUNT = 127;
    /** Microseconds of a minute, a second, a millisecond and a microsecond, by the last 2 bits of a stored TIME. */
    private static final int[] TIME_UNITS = {60_000_000, 1_000_000, 1000, 1};
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    /** Bytes of numbers that a byte with the codes of two columns stands for. */
    private static final byte[] NUMBER_BYTES = new byte[256];
    /** The value of a lower-case hexadecimal digit, or -1. */
    private static final byte[] HEX = new byte[256];

    static {
        for (int i = 0; i < 256; i++) {
            NUMBER_BYTES[i] = (byte) (numberBytes(i & 15) + numberBytes(i >> 4));
            HEX[i] = (byte) (i >= '0' && i <= '9' ? i - '0' : i >= 'a' && i <= 'f' ? i - 'a' + 10 : -1);
        }
    }

    private RowCodec() {
    }

    public static byte[] encode(Value[] values, List<ColumnDefinition> columns) {
        int count = columns.size();
        int codesAt = headLength(count);
        int at = codesAt + (count + 1 >> 1);
        byte[] front = new byte[at + 8 * count];
        putHead(front, count);
        byte[][] contents = null;
        int contentBytes = 0;
        for (int i = 0; i < count; i++) {
            if (i >= values.length || values[i] == null || values[i].isNull()) {
                continue;
            }
            ColumnDefinition column = columns.get(i);
            DataType type = column.getType();
            Value v = Value.coerce(values[i], type);
            long raw = 0;
            int code = ZERO;
            switch (type) {
                case INT -> raw = zigzag(v.asInt());
                case BIGINT -> raw = zigzag(v.asLong());
                case DATE -> raw = zigzag(((Value.DateValue) v).days);
                case TIMESTAMP -> raw = zigzag(((Value.TimestampValue) v).micros);
                case TIME -> raw = timeRaw(((Value.TimeValue) v).micros);
                case DOUBLE -> raw = Long.reverseBytes(Double.doubleToRawLongBits(v.asDouble()));
                case BOOLEAN -> code = v.asBoolean() ? TRUE : ZERO;
                case DECIMAL -> {
                    if (v instanceof Value.DecimalValue d && d.scale == column.getScale()) {
                        raw = zigzag(d.unscaled);
                    } else {
                        code = DECIMAL;
                        contents = contents == null ? new byte[count][] : contents;
                        contents[i] = decimalContent(v);
                        contentBytes += contents[i].length;
                    }
                }
                case VARCHAR -> {
                    byte[] text = v.asString().getBytes(StandardCharsets.UTF_8);
                    code = pack(text);
                    contents = contents == null ? new byte[count][] : contents;
                    contents[i] = text;
                    int length = code == TEXT ? text.length : text.length + 1 >> 1;
                    contentBytes += code == UUID_TEXT ? 16 : varintLength(text.length) + length;
                }
                case BINARY -> {
                    byte[] bytes = ((Value.BinaryValue) v).v;
                    code = bytes.length == 16 ? UUID_TEXT : TEXT;
                    contents = contents == null ? new byte[count][] : contents;
                    contents[i] = bytes;
                    contentBytes += code == UUID_TEXT ? 16 : varintLength(bytes.length) + bytes.length;
                }
            }
            if (code == ZERO) {
                int length = numberLength(raw);
                LONG.set(front, at, raw);
                at += length;
                code += length;
            }
            putCode(front, codesAt, i, code);
        }
        byte[] row = Arrays.copyOf(front, at + contentBytes);
        for (int i = 0; contents != null && i < count; i++) {
            byte[] content = contents[i];
            if (content == null) {
                continue;
            }
            int code = code(row, codesAt, i);
            int length = content.length;
            if (code == UUID_TEXT) {
                length = 16;
            } else if (code != DECIMAL) {
                at = putVarint(row, at, length);
                length = code == TEXT ? length : length + 1 >> 1;
            }
            System.arraycopy(content, 0, row, at, length);
            at += length;
        }
        return row;
    }

    /** @return count << 2 | unit, with the largest unit that divides the time: 0 for midnight, 5 bytes at most */
    static long timeRaw(long micros) {
        if (micros % 1000 != 0) {
            return micros << 2 | 3;
        }
        if (micros % 1_000_000 != 0) {
            return micros / 1000 << 2 | 2;
        }
        return micros % 60_000_000 != 0 ? micros / 1_000_000 << 2 | 1 : micros / 60_000_000 << 2;
    }

    /** @return microseconds since midnight, or -1 for a number that timeRaw does not give */
    static long timeMicros(long raw) {
        long micros = (raw >>> 2) * TIME_UNITS[(int) raw & 3];
        return micros >= 0 && micros < Value.MICROS_PER_DAY && timeRaw(micros) == raw ? micros : -1;
    }

    /** Packs a text into its own first bytes when it has a shorter form. */
    private static int pack(byte[] text) {
        int length = text.length;
        if (length == 36 && text[8] == '-' && text[13] == '-' && text[18] == '-' && text[23] == '-') {
            long timeLow = hex(text, 0, 8);
            long timeMid = hex(text, 9, 4);
            long timeHigh = hex(text, 14, 4);
            long clock = hex(text, 19, 4);
            long nodeHigh = hex(text, 24, 8);
            long nodeLow = hex(text, 32, 4);
            boolean isHex = (timeLow | timeMid | timeHigh | clock | nodeHigh | nodeLow) >= 0;
            if (isHex) {
                LONG.set(text, 0, Long.reverseBytes(timeLow << 32 | timeMid << 16 | timeHigh));
                LONG.set(text, 8, Long.reverseBytes(clock << 48 | nodeHigh << 16 | nodeLow));
                return UUID_TEXT;
            }
        }
        if (length < 2) {
            return TEXT;
        }
        for (byte b : text) {
            if (b < '0' || b > '9') {
                return TEXT;
            }
        }
        for (int i = 0; i < length; i += 2) {
            text[i >> 1] = (byte) (text[i] - '0' << 4 | (i + 1 < length ? text[i + 1] - '0' : 15));
        }
        return DIGITS;
    }

    /** @return negative when one of the characters is not a lower-case hexadecimal digit */
    private static long hex(byte[] text, int at, int digits) {
        long value = 0;
        long signs = 0;
        for (int i = at; i < at + digits; i++) {
            int digit = HEX[text[i] & 0xFF];
            signs |= digit;
            value = value << 4 | digit;
        }
        return signs < 0 ? -1 : value;
    }

    private static byte[] decimalContent(Value v) {
        byte[] digits;
        int scale;
        if (v instanceof Value.DecimalValue d) {
            scale = d.scale;
            digits = new byte[72 - Long.numberOfLeadingZeros(d.unscaled ^ d.unscaled >> 63) >> 3];
            long rest = d.unscaled;
            for (int i = digits.length - 1; i >= 0; i--) {
                digits[i] = (byte) rest;
                rest >>= 8;
            }
        } else {
            BigDecimal d = v.asBigDecimal();
            scale = d.scale();
            digits = d.unscaledValue().toByteArray();
        }
        int scaleBits = scale << 1 ^ scale >> 31;
        byte[] content = new byte[varintLength(digits.length) + varintLength(scaleBits) + digits.length];
        int at = putVarint(content, putVarint(content, 0, digits.length), scaleBits);
        System.arraycopy(digits, 0, content, at, digits.length);
        return content;
    }

    /**
     * Columns the row does not have yet are NULL.
     * @throws SeonSqlException HY000 for bytes that encode cannot have made for these columns
     */
    public static Value[] decode(byte[] row, List<ColumnDefinition> columns) {
        int size = columns.size();
        Value[] values = new Value[size];
        int count = columnCount(row, 0, row.length);
        if (count > size || row[0] < 0) {
            throw corrupt();
        }
        int codesAt = headLength(count);
        int numberAt = codesAt + (count + 1 >> 1);
        int at = contentsAt(row, codesAt, numberAt, row.length);
        for (int i = 0; i < size; i++) {
            ColumnDefinition column = columns.get(i);
            DataType type = column.getType();
            int code = i < count ? code(row, codesAt, i) : NULL;
            if (code == NULL) {
                values[i] = Value.ofNull(type);
            } else if (code <= MAX_NUMBER) {
                int length = code - ZERO;
                values[i] = numberValue(number(row, numberAt, length), length, column);
                numberAt += length;
            } else if (type == DataType.VARCHAR && code >= TEXT && code <= DIGITS) {
                int length = 0;
                if (code != UUID_TEXT) {
                    length = varint(row, at, row.length);
                    at += varintLength(length);
                }
                int bytes = code == TEXT ? length : code == UUID_TEXT ? 16 : (length >>> 1) + (length & 1);
                if (bytes < 0 || bytes > row.length - at) {
                    throw corrupt();
                }
                values[i] = text(row, at, code, length);
                at += bytes;
            } else if (type == DataType.DECIMAL && code == DECIMAL) {
                int length = contentLength(row, at, row.length, code);
                values[i] = decimal(row, at);
                at += length;
            } else if (type == DataType.BOOLEAN && code == TRUE) {
                values[i] = Value.ofBoolean(true);
            } else if (type == DataType.BINARY) {
                int length = contentLength(row, at, row.length, code);
                values[i] = binary(row, at, code);
                at += length;
            } else {
                throw corrupt();
            }
        }
        if (at != row.length) {
            throw corrupt();
        }
        return values;
    }

    private static Value numberValue(long raw, int length, ColumnDefinition column) {
        long n = unzigzag(raw);
        return switch (column.getType()) {
            case INT -> {
                if ((int) n != n) {
                    throw corrupt();
                }
                yield Value.ofInt((int) n);
            }
            case BIGINT -> Value.ofBigInt(n);
            case DATE -> {
                if (n < -Value.MAX_EPOCH_DAY || n > Value.MAX_EPOCH_DAY) {
                    throw corrupt();
                }
                yield Value.ofEpochDay(n);
            }
            case TIMESTAMP -> {
                if (n < -Value.MAX_EPOCH_DAY * Value.MICROS_PER_DAY) {
                    throw corrupt();
                }
                yield Value.ofEpochMicros(n, 0);
            }
            case TIME -> {
                long micros = timeMicros(raw);
                if (micros < 0) {
                    throw corrupt();
                }
                yield Value.ofMicroOfDay(micros);
            }
            case DECIMAL -> Value.ofStoredDecimal(n, column.getScale());
            case DOUBLE -> Value.ofDouble(Double.longBitsToDouble(Long.reverseBytes(raw)));
            case BOOLEAN -> {
                if (length > 0) {
                    throw corrupt();
                }
                yield Value.ofBoolean(false);
            }
            case VARCHAR, BINARY -> throw corrupt();
        };
    }

    /** @param at where a content begins that contentLength accepts */
    static Value decimal(byte[] row, int at) {
        int length = varint(row, at, row.length);
        at += varintLength(length);
        int scaleBits = varint(row, at, row.length);
        at += varintLength(scaleBits);
        int scale = scaleBits >>> 1 ^ -(scaleBits & 1);
        if (length > 8) {
            return Value.ofStoredDecimal(new BigDecimal(new BigInteger(row, at, length), scale));
        }
        long digits = row[at];
        for (int i = 1; i < length; i++) {
            digits = digits << 8 | row[at + i] & 0xFF;
        }
        return Value.ofStoredDecimal(digits, scale);
    }

    /** @param length characters of DIGITS or bytes of TEXT, which begin at at and lie within data */
    static Value text(byte[] data, int at, int code, int length) {
        return Value.ofVarchar(code == TEXT ? new String(data, at, length, StandardCharsets.UTF_8)
                : code == UUID_TEXT ? uuid(data, at) : digits(data, at, length));
    }

    /** @param at where a content begins that contentLength accepts for this code */
    static Value binary(byte[] data, int at, int code) {
        if (code == UUID_TEXT) {
            return Value.ofOwnBytes(Arrays.copyOfRange(data, at, at + 16));
        }
        int length = code == TEXT ? varint(data, at, data.length) : 16;
        if (length == 16) {
            throw corrupt();
        }
        at += varintLength(length);
        return Value.ofOwnBytes(Arrays.copyOfRange(data, at, at + length));
    }

    /** @return the code and the content a row has for this text, to be given to RowReader.textEquals */
    public static byte[] textKey(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int length = bytes.length;
        return contentKey(pack(bytes), bytes, length);
    }

    /** @return the same for a BINARY */
    public static byte[] binaryKey(Value v) {
        byte[] bytes = ((Value.BinaryValue) v).v;
        return contentKey(bytes.length == 16 ? UUID_TEXT : TEXT, bytes, bytes.length);
    }

    private static byte[] contentKey(int code, byte[] bytes, int length) {
        int own = code == UUID_TEXT ? 0 : varintLength(length);
        byte[] key = new byte[1 + own + (code == UUID_TEXT ? 16 : code == TEXT ? length : length + 1 >> 1)];
        key[0] = (byte) code;
        if (own > 0) {
            putVarint(key, 1, length);
        }
        System.arraycopy(bytes, 0, key, 1 + own, key.length - 1 - own);
        return key;
    }

    static String uuid(byte[] row, int at) {
        return new UUID(Long.reverseBytes((long) LONG.get(row, at)), Long.reverseBytes((long) LONG.get(row, at + 8))).toString();
    }

    private static String digits(byte[] row, int at, int count) {
        byte[] chars = new byte[count];
        for (int i = 0; i < count; i++) {
            int digit = row[at + (i >> 1)] >> ((~i & 1) << 2) & 15;
            if (digit > 9) {
                throw corrupt();
            }
            chars[i] = (byte) ('0' + digit);
        }
        return new String(chars, StandardCharsets.ISO_8859_1);
    }

    /** @throws SeonSqlException HY000 when the head or the codes do not end before end */
    public static int columnCount(byte[] data, int at, int end) {
        int count = at < end ? data[at] & LONG_COUNT : LONG_COUNT;
        if (count == LONG_COUNT) {
            count = end - at < 3 ? 0 : data[at + 1] & 0xFF | (data[at + 2] & 0xFF) << 8;
            if (count < LONG_COUNT) {
                throw corrupt();
            }
        }
        if (headLength(count) + (count + 1 >> 1) > end - at) {
            throw corrupt();
        }
        return count;
    }

    /** @return bytes before the codes of the columns */
    public static int headLength(int count) {
        return count < LONG_COUNT ? 1 : 3;
    }

    public static void putHead(byte[] row, int count) {
        if (count < LONG_COUNT) {
            row[0] = (byte) count;
        } else if (count <= 0xFFFF) {
            row[0] = LONG_COUNT;
            row[1] = (byte) count;
            row[2] = (byte) (count >> 8);
        } else {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Too many columns in a row: " + count);
        }
    }

    public static int code(byte[] data, int codesAt, int column) {
        return data[codesAt + (column >> 1)] >> ((column & 1) << 2) & 15;
    }

    /** Sets the code of a column that has none yet. */
    public static void putCode(byte[] data, int codesAt, int column, int code) {
        data[codesAt + (column >> 1)] |= (byte) (code << ((column & 1) << 2));
    }

    private static int numberBytes(int code) {
        return code > ZERO && code <= MAX_NUMBER ? code - ZERO : 0;
    }

    /**
     * Skips the numbers of a row.
     * @throws SeonSqlException HY000 when they do not end before end
     */
    public static int contentsAt(byte[] data, int codesAt, int numbersAt, int end) {
        int at = numbersAt;
        for (int i = codesAt; i < numbersAt; i++) {
            at += NUMBER_BYTES[data[i] & 0xFF];
        }
        if (at > end) {
            throw corrupt();
        }
        return at;
    }

    /** Reads a number of 0 to 8 bytes that lies within data. */
    public static long number(byte[] data, int at, int length) {
        long mask = (1L << 4 * length << 4 * length) - 1;
        int left = data.length - at;
        if (left >= 8) {
            return (long) LONG.get(data, at) & mask;
        }
        if (data.length >= 8) {
            return (long) LONG.get(data, data.length - 8) >>> 8 * (8 - left) & mask;
        }
        long raw = 0;
        for (int i = length - 1; i >= 0; i--) {
            raw = raw << 8 | data[at + i] & 0xFF;
        }
        return raw;
    }

    /** Writes 8 bytes; those after the length of the number are 0. */
    public static void putNumber(byte[] data, int at, long raw) {
        LONG.set(data, at, raw);
    }

    /** @return bytes of a number without its leading zeros, 0 to 8 */
    public static int numberLength(long raw) {
        return 71 - Long.numberOfLeadingZeros(raw) >> 3;
    }

    public static long zigzag(long n) {
        return n << 1 ^ n >> 63;
    }

    public static long unzigzag(long raw) {
        return raw >>> 1 ^ -(raw & 1);
    }

    /**
     * @return all 32 bits, so a length over Integer.MAX_VALUE is negative
     * @throws SeonSqlException HY000 when it does not end before end, has over 32 bits or is not in its shortest form
     */
    public static int varint(byte[] data, int at, int end) {
        if (at < end && data[at] >= 0) {
            return data[at];
        }
        int n = 0;
        for (int shift = 0; at < end && shift < 35; shift += 7) {
            byte b = data[at++];
            n |= (b & 0x7F) << shift;
            if (b >= 0) {
                if (b == 0 || (shift == 28 && b > 15)) {
                    break;
                }
                return n;
            }
        }
        throw corrupt();
    }

    public static int varintLength(int n) {
        return (n & ~0x7F) == 0 ? 1 : (38 - Integer.numberOfLeadingZeros(n)) / 7;
    }

    /** @return the position after it */
    public static int putVarint(byte[] data, int at, int n) {
        while ((n & ~0x7F) != 0) {
            data[at++] = (byte) (n | 0x80);
            n >>>= 7;
        }
        data[at++] = (byte) n;
        return at;
    }

    /**
     * @param code DECIMAL, TEXT, UUID_TEXT or DIGITS
     * @return bytes of the whole content, its own length included
     * @throws SeonSqlException HY000 when it does not end before end
     */
    public static int contentLength(byte[] data, int at, int end, int code) {
        if (code > DIGITS) {
            throw corrupt();
        }
        long bytes = 16;
        if (code != UUID_TEXT) {
            int length = varint(data, at, end);
            int own = varintLength(length);
            bytes = Integer.toUnsignedLong(length);
            if (code == DIGITS) {
                bytes = bytes + 1 >> 1;
            } else if (code == DECIMAL) {
                own += varintLength(varint(data, at + own, end));
                bytes = length == 0 ? Long.MAX_VALUE >> 1 : bytes;
            }
            bytes += own;
        }
        if (bytes > end - at) {
            throw corrupt();
        }
        return (int) bytes;
    }

    public static SeonSqlException corrupt() {
        return new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupted row");
    }
}
