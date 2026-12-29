package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

/**
 * Reads columns of a row where it lies, in its page or on its own, and makes no object for a row; for one thread.
 * @implNote damaged bytes are error HY000 or another value, never a read outside; only values and standalone see all of them
 */
public final class RowReader {
    /** Kinds of a column in the template of a page. */
    public static final int PLAIN = 0;
    public static final int INTEGER = 1;
    public static final int DOUBLE = 2;
    public static final int TIME = 3;
    public static final int TEXT = 4;

    /** Codes 1 to 3 of a packed text are TEXT, UUID_TEXT and DIGITS of RowCodec less this. */
    public static final int TEXT_CODES = RowCodec.TEXT - 1;
    public static final int SHARED_PREFIX = 4;
    public static final int FIRST_FREQUENT = 8;

    /** The code of a packed time is one of these plus the bytes of its number. */
    public static final int SECONDS = 1;
    public static final int MILLIS = 4;
    public static final int MICROS = 6;

    public static final int MAX_PREFIX = 32;
    public static final int MAX_FREQUENT = 8;
    public static final int MAX_FREQUENT_BYTES = 24;
    /** First byte of a frequent text: its length, plus one of these unless it has the code TEXT. */
    public static final int DIGITS_HEAD = 0x40;
    public static final int UUID_HEAD = 0x80;

    private static final byte[] NO_BYTES = {};
    private static final int[] NO_INTS = {};
    private static final int NO_NUMBER = Long.BYTES + 1;
    private static final int MAX_VARINT = 5;
    private static final String HEX_DIGITS = "0123456789abcdef";
    /** Of compareText: the texts are equal up to a character that is not ASCII in either. */
    private static final int UNDECIDED = Integer.MIN_VALUE;
    private static final byte[] TIME_BYTES = {0, 0, 1, 2, 3, 4, 2, 3, 4, 5, 4, 5, 6, 7, 8, NO_NUMBER};
    /** Microseconds that the number of a packed time counts, by its code. */
    private static final int[] TIME_UNITS = {1, 1, 1_000_000, 1_000_000, 1_000_000, 1_000_000,
            1000, 1000, 1000, 1000, 1, 1, 1, 1, 1, 1};
    /** Bytes of the numbers of two columns by their codes, 256 entries for each pair of number, time and text. */
    private static final byte[] NUMBER_BYTES = new byte[9 * 256];
    /** Where the entries for a byte with two kinds begin in NUMBER_BYTES; -1 when one of the kinds does not exist. */
    private static final int[] PAIRS = new int[256];

    static {
        for (int i = 0; i < NUMBER_BYTES.length; i++) {
            int types = i >> 8;
            NUMBER_BYTES[i] = (byte) (numberBytes(types % 3, i & 15) + numberBytes(types / 3, i >> 4 & 15));
        }
        for (int i = 0; i < PAIRS.length; i++) {
            int low = i & 15;
            int high = i >> 4;
            PAIRS[i] = low > TEXT || high > TEXT ? -1 : Math.max(0, low - DOUBLE) + 3 * Math.max(0, high - DOUBLE) << 8;
        }
    }

    /** Null when only standalone is used. */
    private final DataType[] types;
    private final int[] scales;
    private final long[] lowest;
    private final long[] highest;

    private byte[] template;
    private int templateEnd;
    private int templateCount;
    private int baseCodesAt;
    private int textsAt;
    private boolean isTextsRead;
    /** Of the columns of the template, PLAIN for those after them. */
    private byte[] kinds = NO_BYTES;
    private int[] pairs = NO_INTS;
    private long[] bases;
    /** Position of the length byte of the prefix, or -1. */
    private int[] prefixAt = NO_INTS;
    /** Position of the first byte of each frequent text, or -1. */
    private int[] frequentAt;
    /** Those of the template that were read, null when none was. */
    private Value[] frequentValues;

    private byte[] data;
    private int from;
    private int end;
    private int count;
    private boolean isPacked;
    private int codesAt;
    private int numbersAt;
    private byte[] rowKinds;
    private int[] rowPairs;
    private byte[] plainKinds = NO_BYTES;
    private int[] plainPairs = NO_INTS;
    /** The numbers of the columns from 2 * numberPair on begin at numberPairAt. */
    private int numberPair;
    private int numberPairAt;
    /** The other contents of the columns from contentColumn on begin at contentAt; -1 before the first is needed. */
    private int contentColumn;
    private int contentAt;
    private byte[] scratch = NO_BYTES;

    /** For rows of any columns, of which only standalone can be read. */
    public RowReader() {
        types = null;
        scales = null;
        lowest = null;
        highest = null;
    }

    public RowReader(List<ColumnDefinition> columns) {
        int size = columns.size();
        types = new DataType[size];
        scales = new int[size];
        lowest = new long[size];
        highest = new long[size];
        for (int i = 0; i < size; i++) {
            ColumnDefinition column = columns.get(i);
            types[i] = column.getType();
            scales[i] = column.getScale();
            lowest[i] = switch (types[i]) {
                case INT -> Integer.MIN_VALUE;
                case DATE -> -Value.MAX_EPOCH_DAY;
                case TIMESTAMP -> -Value.MAX_EPOCH_DAY * Value.MICROS_PER_DAY;
                default -> Long.MIN_VALUE;
            };
            highest[i] = switch (types[i]) {
                case INT -> Integer.MAX_VALUE;
                case DATE -> Value.MAX_EPOCH_DAY;
                default -> Long.MAX_VALUE;
            };
        }
    }

    /** @return whether these columns have the types and scales of those this was made for */
    public boolean isFor(List<ColumnDefinition> columns) {
        boolean isSame = columns.size() == types.length;
        for (int i = 0; isSame && i < types.length; i++) {
            ColumnDefinition column = columns.get(i);
            isSame = column.getType() == types[i] && column.getScale() == scales[i];
        }
        return isSame;
    }

    /** Lets go of the page and the row; both are given anew before the next read. */
    public void clear() {
        template(NO_BYTES, 0, 0);
        template = null;
        data = null;
    }

    private static int numberBytes(int type, int code) {
        return type == 0 ? (code > RowCodec.ZERO && code <= RowCodec.MAX_NUMBER ? code - RowCodec.ZERO : 0)
                : type == 1 ? TIME_BYTES[code] : 0;
    }

    /** Sets the template of the page that the next rows lie in; its bytes are read again later and must not change. */
    public void template(byte[] page, int from, int length) {
        if (from < 0 || length < 0 || length > page.length - from) {
            throw RowCodec.corrupt();
        }
        templateCount = 0;
        isTextsRead = false;
        frequentValues = null;
        Arrays.fill(kinds, (byte) PLAIN);
        Arrays.fill(pairs, 0);
        if (length == 0) {
            return;
        }
        int end = from + length;
        int columns = RowCodec.columnCount(page, from, end);
        int columnPairs = columns + 1 >> 1;
        int kindsAt = from + RowCodec.headLength(columns);
        baseCodesAt = kindsAt + columnPairs;
        int at = baseCodesAt + columnPairs;
        if (page[from] < 0 || at > end) {
            throw RowCodec.corrupt();
        }
        reserve(columns);
        template = page;
        templateEnd = end;
        for (int i = 0; i < columnPairs; i++) {
            int pair = PAIRS[page[kindsAt + i] & 0xFF];
            if (pair < 0) {
                throw RowCodec.corrupt();
            }
            pairs[i] = pair;
        }
        for (int i = 0; i < columns; i++) {
            int kind = RowCodec.code(page, kindsAt, i);
            int code = RowCodec.code(page, baseCodesAt, i);
            bases[i] = 0;
            if (code == RowCodec.NULL || (kind == TEXT && code == RowCodec.TEXT)) {
                continue;
            }
            int bytes = code - RowCodec.ZERO;
            if ((kind != INTEGER && kind != TIME) || bytes > Long.BYTES || bytes > end - at) {
                throw RowCodec.corrupt();
            }
            bases[i] = RowCodec.unzigzag(RowCodec.number(page, at, bytes));
            at += bytes;
        }
        for (int i = 0; i < columns; i++) {
            kinds[i] = (byte) RowCodec.code(page, kindsAt, i);
        }
        textsAt = at;
        templateCount = columns;
    }

    private void reserve(int columns) {
        if (columns > kinds.length) {
            kinds = Arrays.copyOf(kinds, columns);
            plainKinds = new byte[columns];
            pairs = Arrays.copyOf(pairs, columns + 1 >> 1);
            plainPairs = new int[pairs.length];
            bases = bases == null ? new long[columns] : Arrays.copyOf(bases, columns);
        }
    }

    private void readTexts() {
        if (prefixAt.length < templateCount) {
            prefixAt = new int[templateCount];
            frequentAt = new int[MAX_FREQUENT * templateCount];
        }
        int at = textsAt;
        for (int i = 0; i < templateCount; i++) {
            prefixAt[i] = -1;
            if (kinds[i] == TEXT && RowCodec.code(template, baseCodesAt, i) == RowCodec.TEXT) {
                int length = at < templateEnd ? template[at] : -1;
                if (length < 0 || length > MAX_PREFIX || length >= templateEnd - at) {
                    throw RowCodec.corrupt();
                }
                prefixAt[i] = at;
                at += 1 + length;
            }
        }
        Arrays.fill(frequentAt, -1);
        for (int i = 0; i < templateCount; i++) {
            if (kinds[i] != TEXT) {
                continue;
            }
            int texts = at < templateEnd ? template[at++] : -1;
            if (texts < 0 || texts > MAX_FREQUENT) {
                throw RowCodec.corrupt();
            }
            for (int k = 0; k < texts; k++) {
                int head = at < templateEnd ? template[at] & 0xFF : 0xFF;
                int length = frequentBytes(head);
                if (head > UUID_HEAD || length > MAX_FREQUENT_BYTES || length >= templateEnd - at) {
                    throw RowCodec.corrupt();
                }
                frequentAt[MAX_FREQUENT * i + k] = at;
                at += 1 + length;
            }
        }
        if (at != templateEnd) {
            throw RowCodec.corrupt();
        }
        isTextsRead = true;
    }

    private static int frequentBytes(int head) {
        int characters = head & 63;
        return head < DIGITS_HEAD ? characters : head < UUID_HEAD ? characters + 1 >> 1 : 16;
    }

    private static int frequentCode(int head) {
        return head < DIGITS_HEAD ? RowCodec.TEXT : head < UUID_HEAD ? RowCodec.DIGITS : RowCodec.UUID_TEXT;
    }

    private int prefixLength(int column) {
        if (!isTextsRead) {
            readTexts();
        }
        return prefixAt[column] < 0 ? 0 : template[prefixAt[column]];
    }

    private int frequentAt(int column, int code) {
        if (!isTextsRead) {
            readTexts();
        }
        int at = frequentAt[MAX_FREQUENT * column + code - FIRST_FREQUENT];
        if (at < 0) {
            throw RowCodec.corrupt();
        }
        return at;
    }

    /** Goes to a row of either form; one that is packed lies in the page of the last template. */
    public void row(byte[] bytes, int from, int length) {
        if (from < 0 || length <= 0 || length > bytes.length - from) {
            throw RowCodec.corrupt();
        }
        int columns = RowCodec.columnCount(bytes, from, from + length);
        if (types != null && columns > types.length) {
            throw RowCodec.corrupt();
        }
        reserve(columns);
        data = bytes;
        this.from = from;
        end = from + length;
        count = columns;
        isPacked = bytes[from] < 0;
        rowKinds = isPacked ? kinds : plainKinds;
        rowPairs = isPacked ? pairs : plainPairs;
        codesAt = from + RowCodec.headLength(count);
        numbersAt = codesAt + (count + 1 >> 1);
        numberPair = 0;
        numberPairAt = numbersAt;
        contentColumn = -1;
    }

    /** @return whether a column can be read when row got only the beginning of a row that lies on its own */
    public boolean isWithin(int column) {
        if (isNull(column) || isNumber(column)) {
            return isNull(column) || numberAt(column) <= end - Long.BYTES;
        }
        int at = contentAt(0);
        for (int i = 0; i <= column; i++) {
            int code = code(i);
            if (code >= RowCodec.DECIMAL) {
                if (at > end - 2 * MAX_VARINT) {
                    return false;
                }
                at += RowCodec.contentLength(data, at, Integer.MAX_VALUE, code);
            }
        }
        return at <= end;
    }

    private int code(int column) {
        return RowCodec.code(data, codesAt, column);
    }

    private int numberAt(int column) {
        int pair = column >> 1;
        if (pair < numberPair) {
            numberPair = 0;
            numberPairAt = numbersAt;
        }
        for (; numberPair < pair; numberPair++) {
            numberPairAt += NUMBER_BYTES[rowPairs[numberPair] + (data[codesAt + numberPair] & 0xFF)];
        }
        return (column & 1) == 0 ? numberPairAt : numberPairAt + NUMBER_BYTES[rowPairs[pair] + (data[codesAt + pair] & 15)];
    }

    private long number(int column) {
        int code = column < count ? code(column) : RowCodec.NULL;
        return number(column, code, numberBytesOf(column, code), numberAt(column));
    }

    private int numberBytesOf(int column, int code) {
        int kind = code == RowCodec.NULL ? TEXT : rowKinds[column];
        return kind == TIME ? TIME_BYTES[code] : kind == TEXT ? NO_NUMBER : code - RowCodec.ZERO;
    }

    private long number(int column, int code, int bytes, int at) {
        if (bytes > Long.BYTES || bytes > end - at) {
            throw RowCodec.corrupt();
        }
        long n = RowCodec.unzigzag(RowCodec.number(data, at, bytes));
        int kind = rowKinds[column];
        return kind == INTEGER ? bases[column] + n : kind == TIME ? bases[column] + n * TIME_UNITS[code] : n;
    }

    private int contentAt(int column) {
        if (contentColumn < 0 || contentColumn > column) {
            int at = numberPairAt;
            for (int i = numberPair; i < count + 1 >> 1; i++) {
                at += NUMBER_BYTES[rowPairs[i] + (data[codesAt + i] & 0xFF)];
            }
            contentAt = at;
            contentColumn = 0;
        }
        for (; contentColumn < column; contentColumn++) {
            contentAt += contentBytes(contentColumn, contentAt);
        }
        return contentAt;
    }

    /** @return 0 for a column without a content behind the numbers, else all of its bytes, which lie before end */
    private int contentBytes(int column, int at) {
        int code = code(column);
        int kind = rowKinds[column];
        if (kind == TEXT) {
            if (code == RowCodec.NULL || code >= FIRST_FREQUENT) {
                return 0;
            }
            if (code == SHARED_PREFIX) {
                int rest = RowCodec.varint(data, at + 1, end);
                int own = 1 + RowCodec.varintLength(rest);
                if (rest < 0 || rest > end - at - own) {
                    throw RowCodec.corrupt();
                }
                return own + rest;
            }
            code += TEXT_CODES;
        } else if (code < RowCodec.DECIMAL || kind == TIME) {
            return 0;
        }
        return RowCodec.contentLength(data, at, end, code);
    }

    /** @return true also for a column that was added after the row was written */
    public boolean isNull(int column) {
        return column >= count || code(column) == RowCodec.NULL;
    }

    /** @return whether longValue can read this number that is not NULL: no DECIMAL of another scale or over 64 bits */
    public boolean isLong(int column) {
        return code(column) != RowCodec.DECIMAL || rowKinds[column] == TIME;
    }

    /** @return a number that is not NULL: INT, BIGINT, days since 1970, microseconds since 1970, or digits of a DECIMAL */
    public long longValue(int column) {
        return checkRange(column, number(column));
    }

    private long checkRange(int column, long n) {
        if (n < lowest[column] || n > highest[column]) {
            throw RowCodec.corrupt();
        }
        return n;
    }

    /** @return the microseconds since midnight of a TIME that is not NULL */
    public long timeValue(int column) {
        return microOfDay(number(column));
    }

    private static long microOfDay(long n) {
        long micros = RowCodec.timeMicros(RowCodec.zigzag(n));
        if (micros < 0) {
            throw RowCodec.corrupt();
        }
        return micros;
    }

    /** @return a DOUBLE that is not NULL */
    public double doubleValue(int column) {
        return toDouble(number(column));
    }

    private static double toDouble(long n) {
        return Double.longBitsToDouble(Long.reverseBytes(RowCodec.zigzag(n)));
    }

    /** @return a BOOLEAN that is not NULL */
    public boolean booleanValue(int column) {
        if (column < count && code(column) == RowCodec.TRUE && (rowKinds[column] == PLAIN || rowKinds[column] == DOUBLE)) {
            return true;
        }
        if (number(column) != 0) {
            throw RowCodec.corrupt();
        }
        return false;
    }

    /** @param key RowCodec.textKey of the text, or binaryKey of the BINARY, to compare with; a NULL equals none */
    public boolean textEquals(int column, byte[] key) {
        if (isNull(column)) {
            return false;
        }
        int code = code(column);
        if (rowKinds[column] == TEXT) {
            if (code >= FIRST_FREQUENT) {
                int at = frequentAt(column, code);
                int head = template[at] & 0xFF;
                int length = frequentBytes(head);
                int own = head == UUID_HEAD ? 1 : 2;
                return key[0] == frequentCode(head) && key.length == own + length && (own == 1 || key[1] == (head & 63))
                        && Arrays.equals(template, at + 1, at + 1 + length, key, own, key.length);
            }
            if (code == SHARED_PREFIX) {
                if (key[0] != RowCodec.TEXT) {
                    return false;
                }
                int at = contentAt(column);
                int bytes = contentBytes(column, at);
                int shared = sharedLength(column, at);
                int rest = RowCodec.varint(data, at + 1, end);
                int textAt = 1 + RowCodec.varintLength(RowCodec.varint(key, 1, key.length));
                int prefix = prefixAt[column] + 1;
                return key.length - textAt == shared + rest
                        && Arrays.equals(data, at + bytes - rest, at + bytes, key, textAt + shared, key.length)
                        && Arrays.equals(template, prefix, prefix + shared, key, textAt, textAt + shared);
            }
            code += TEXT_CODES;
        }
        if (key[0] != code) {
            return false;
        }
        int at = contentAt(column);
        return Arrays.equals(data, at, at + contentBytes(column, at), key, 1, key.length);
    }

    /** @return a number with the sign of value(column).compareTo(other), mostly without making that value */
    public int compare(int column, Value other) {
        if (isNull(column)) {
            return other.isNull() ? 0 : -1;
        }
        switch (types[column]) {
            case INT, BIGINT -> {
                if (other instanceof Value.BigIntValue o) {
                    return Long.compare(longValue(column), o.v);
                }
                if (other instanceof Value.IntValue o) {
                    return Long.compare(longValue(column), o.v);
                }
            }
            case DATE -> {
                if (other instanceof Value.DateValue o) {
                    return Long.compare(longValue(column), o.days);
                }
            }
            case TIMESTAMP -> {
                if (other instanceof Value.TimestampValue o) {
                    int cmp = Long.compare(longValue(column), o.micros);
                    return cmp == 0 ? -o.rest : cmp;
                }
            }
            case DECIMAL -> {
                if (other instanceof Value.DecimalValue o && o.scale == scales[column] && isLong(column)) {
                    return Long.compare(longValue(column), o.unscaled);
                }
            }
            case DOUBLE -> {
                if (other instanceof Value.DoubleValue o) {
                    double d = doubleValue(column);
                    return d == o.v ? 0 : Double.compare(d, o.v);
                }
            }
            case VARCHAR -> {
                int cmp = other instanceof Value.VarcharValue o ? compareText(column, o.v) : UNDECIDED;
                if (cmp != UNDECIDED) {
                    return cmp;
                }
            }
            case TIME -> {
                if (other instanceof Value.TimeValue o) {
                    return Long.compare(timeValue(column), o.micros);
                }
            }
            case BINARY -> {
                if (other instanceof Value.BinaryValue o && rowKinds[column] != TEXT) {
                    return compareBinary(column, o.v);
                }
            }
            default -> {
            }
        }
        return value(column).compareTo(other);
    }

    private int compareBinary(int column, byte[] other) {
        int code = code(column);
        int at = contentAt(column);
        int to = at + contentBytes(column, at);
        if (code == RowCodec.TEXT) {
            at += RowCodec.varintLength(RowCodec.varint(data, at, end));
        } else if (code != RowCodec.UUID_TEXT) {
            throw RowCodec.corrupt();
        }
        return Arrays.compareUnsigned(data, at, to, other, 0, other.length);
    }

    private int compareText(int column, String other) {
        int code = code(column);
        byte[] bytes = data;
        int shared = 0;
        int at;
        int length;
        if (rowKinds[column] == TEXT && code >= FIRST_FREQUENT) {
            bytes = template;
            at = frequentAt(column, code);
            int head = template[at++] & 0xFF;
            code = frequentCode(head);
            length = head & 63;
        } else {
            at = contentAt(column);
            int ownBytes = contentBytes(column, at);
            if (rowKinds[column] == TEXT && code == SHARED_PREFIX) {
                shared = sharedLength(column, at);
                int cmp = compareAscii(template, prefixAt[column] + 1, shared, other, 0);
                if (cmp != 0) {
                    return cmp;
                }
                length = RowCodec.varint(data, at + 1, end);
                at += ownBytes - length;
                code = RowCodec.TEXT;
            } else {
                code += rowKinds[column] == TEXT ? TEXT_CODES : 0;
                if (code < RowCodec.TEXT) {
                    throw RowCodec.corrupt();
                }
                length = code == RowCodec.UUID_TEXT ? 0 : RowCodec.varint(data, at, end);
                at += code == RowCodec.UUID_TEXT ? 0 : RowCodec.varintLength(length);
            }
        }
        if (code != RowCodec.TEXT) {
            boolean isUuid = code == RowCodec.UUID_TEXT;
            return comparePacked(bytes, at, isUuid, isUuid ? 36 : length, other);
        }
        int cmp = compareAscii(bytes, at, length, other, shared);
        return cmp != 0 ? cmp : shared + length - other.length();
    }

    /** @return 0 when other goes on with these bytes from its character at from; anything after them does not count */
    private static int compareAscii(byte[] bytes, int at, int length, String other, int from) {
        int common = Math.min(length, other.length() - from);
        for (int i = 0; i < common; i++) {
            int a = bytes[at + i];
            char b = other.charAt(from + i);
            if (a != b) {
                return a >= 0 ? a - b : b < 0x80 ? 1 : UNDECIDED;
            }
        }
        return common < length ? 1 : 0;
    }

    /** Compares a text of UUID_TEXT or DIGITS. */
    private static int comparePacked(byte[] bytes, int at, boolean isUuid, int length, String other) {
        int common = Math.min(length, other.length());
        int digits = 0;
        for (int i = 0; i < common; i++) {
            char a = '-';
            if (!isUuid || (i != 8 && i != 13 && i != 18 && i != 23)) {
                int digit = bytes[at + (digits >> 1)] >> ((~digits & 1) << 2) & 15;
                if (!isUuid && digit > 9) {
                    throw RowCodec.corrupt();
                }
                a = HEX_DIGITS.charAt(digit);
                digits++;
            }
            if (a != other.charAt(i)) {
                return a - other.charAt(i);
            }
        }
        return length - other.length();
    }

    private int sharedLength(int column, int at) {
        int shared = data[at];
        if (shared < 0 || shared > prefixLength(column)) {
            throw RowCodec.corrupt();
        }
        return shared;
    }

    public Value value(int column) {
        if (isNull(column)) {
            return Value.ofNull(types[column]);
        }
        return isNumber(column) ? numberValue(column, number(column)) : contentValue(column);
    }

    private boolean isNumber(int column) {
        int kind = rowKinds[column];
        return kind == TIME || (kind != TEXT && code(column) <= RowCodec.MAX_NUMBER);
    }

    private Value numberValue(int column, long n) {
        return switch (types[column]) {
            case INT -> Value.ofInt((int) checkRange(column, n));
            case BIGINT -> Value.ofBigInt(n);
            case DATE -> Value.ofEpochDay(checkRange(column, n));
            case TIMESTAMP -> Value.ofEpochMicros(checkRange(column, n), 0);
            case DECIMAL -> Value.ofStoredDecimal(n, scales[column]);
            case DOUBLE -> Value.ofDouble(toDouble(n));
            case BOOLEAN -> Value.ofBoolean(booleanValue(column));
            case TIME -> Value.ofMicroOfDay(microOfDay(n));
            case VARCHAR, BINARY -> throw RowCodec.corrupt();
        };
    }

    private Value contentValue(int column) {
        return switch (types[column]) {
            case VARCHAR -> text(column);
            case BINARY -> binary(column);
            case BOOLEAN -> Value.ofBoolean(booleanValue(column));
            case DECIMAL -> {
                int at = contentAt(column);
                if (code(column) != RowCodec.DECIMAL || contentBytes(column, at) == 0) {
                    throw RowCodec.corrupt();
                }
                yield RowCodec.decimal(data, at);
            }
            default -> throw RowCodec.corrupt();
        };
    }

    private Value text(int column) {
        int code = code(column);
        if (rowKinds[column] == TEXT) {
            if (code >= FIRST_FREQUENT) {
                int textAt = frequentAt(column, code);
                int slot = MAX_FREQUENT * column + code - FIRST_FREQUENT;
                if (frequentValues == null) {
                    frequentValues = new Value[MAX_FREQUENT * templateCount];
                }
                if (frequentValues[slot] == null) {
                    int head = template[textAt] & 0xFF;
                    frequentValues[slot] = RowCodec.text(template, textAt + 1, frequentCode(head), head & 63);
                }
                return frequentValues[slot];
            }
            if (code == SHARED_PREFIX) {
                int length = joinText(column);
                return Value.ofVarchar(new String(scratch, 0, length, StandardCharsets.UTF_8));
            }
            code += TEXT_CODES;
        }
        if (code < RowCodec.TEXT) {
            throw RowCodec.corrupt();
        }
        int at = contentAt(column);
        contentBytes(column, at);
        int length = code == RowCodec.UUID_TEXT ? 0 : RowCodec.varint(data, at, end);
        return RowCodec.text(data, code == RowCodec.UUID_TEXT ? at : at + RowCodec.varintLength(length), code, length);
    }

    /** Puts a text with SHARED_PREFIX into scratch and returns its length. */
    private int joinText(int column) {
        int at = contentAt(column);
        int bytes = contentBytes(column, at);
        int shared = sharedLength(column, at);
        int rest = RowCodec.varint(data, at + 1, end);
        byte[] text = scratch(shared + rest);
        System.arraycopy(template, prefixAt[column] + 1, text, 0, shared);
        System.arraycopy(data, at + bytes - rest, text, shared, rest);
        return shared + rest;
    }

    private Value binary(int column) {
        int code = code(column);
        // a page keeps its template when the VARCHAR column that stood here is dropped
        if (rowKinds[column] == TEXT) {
            if (code >= FIRST_FREQUENT) {
                int at = frequentAt(column, code);
                int head = template[at] & 0xFF;
                return RowCodec.binary(template, head == UUID_HEAD ? at + 1 : at, frequentCode(head));
            }
            if (code == SHARED_PREFIX) {
                int length = joinText(column);
                if (length == 16) {
                    throw RowCodec.corrupt();
                }
                return Value.ofOwnBytes(Arrays.copyOf(scratch, length));
            }
            code += TEXT_CODES;
        }
        int at = contentAt(column);
        contentBytes(column, at);
        return RowCodec.binary(data, at, code);
    }

    private byte[] scratch(int size) {
        if (scratch.length < size) {
            scratch = new byte[size + (size >> 1)];
        }
        return scratch;
    }

    /** @return all columns; damage in any of them is an error */
    public Value[] values() {
        Value[] values = new Value[types.length];
        int at = numbersAt;
        for (int i = 0; i < values.length; i++) {
            if (isNull(i)) {
                values[i] = Value.ofNull(types[i]);
            } else if (isNumber(i)) {
                int code = code(i);
                int bytes = numberBytesOf(i, code);
                values[i] = numberValue(i, number(i, code, bytes, at));
                at += bytes;
            } else {
                values[i] = contentValue(i);
            }
        }
        if (contentAt(count) != end) {
            throw RowCodec.corrupt();
        }
        return values;
    }

    /**
     * Reads only some columns, fastest in ascending order.
     * @param into gets column c at offset + c; the elements of other columns stay as they are
     */
    public void values(int[] columns, Value[] into, int offset) {
        for (int column : columns) {
            into[offset + column] = value(column);
        }
    }

    /** @return the row as RowCodec.encode made it; the very array given to row when it has that form and nothing else */
    public byte[] standalone() {
        if (!isPacked) {
            return from == 0 && end == data.length ? data : Arrays.copyOfRange(data, from, end);
        }
        int head = RowCodec.headLength(count);
        int to = head + (count + 1 >> 1);
        byte[] out = scratch(end - from + count * (MAX_PREFIX + 1) + Long.BYTES);
        RowCodec.putHead(out, count);
        Arrays.fill(out, head, to, (byte) 0);
        int at = numbersAt;
        boolean hasContents = false;
        for (int i = 0; i < count; i++) {
            int code = code(i);
            int kind = kinds[i];
            if (code == RowCodec.NULL) {
                continue;
            }
            if (kind == TEXT) {
                hasContents = true;
                continue;
            }
            if (code > RowCodec.MAX_NUMBER && kind != TIME) {
                if (code > RowCodec.DIGITS || (kind == INTEGER && code != RowCodec.DECIMAL)) {
                    throw RowCodec.corrupt();
                }
                hasContents |= code != RowCodec.TRUE;
                RowCodec.putCode(out, head, i, code);
                continue;
            }
            int bytes = kind == TIME ? TIME_BYTES[code] : code - RowCodec.ZERO;
            if (bytes > Long.BYTES || bytes > end - at) {
                throw RowCodec.corrupt();
            }
            long raw = RowCodec.number(data, at, bytes);
            at += bytes;
            if (kind == INTEGER || kind == TIME) {
                long n = RowCodec.unzigzag(raw);
                raw = RowCodec.zigzag(bases[i] + (kind == TIME ? n * TIME_UNITS[code] : n));
                bytes = RowCodec.numberLength(raw);
            }
            RowCodec.putCode(out, head, i, RowCodec.ZERO + bytes);
            RowCodec.putNumber(out, to, raw);
            to += bytes;
        }
        for (int i = 0; hasContents && i < count; i++) {
            int code = code(i);
            boolean isText = kinds[i] == TEXT;
            if (isText && code >= FIRST_FREQUENT) {
                int textAt = frequentAt(i, code);
                int textHead = template[textAt] & 0xFF;
                int length = frequentBytes(textHead);
                RowCodec.putCode(out, head, i, frequentCode(textHead));
                if (textHead != UUID_HEAD) {
                    out[to++] = (byte) (textHead & 63);
                }
                System.arraycopy(template, textAt + 1, out, to, length);
                to += length;
                continue;
            }
            int bytes = contentBytes(i, at);
            if (isText && code == SHARED_PREFIX) {
                int shared = sharedLength(i, at);
                int rest = RowCodec.varint(data, at + 1, end);
                RowCodec.putCode(out, head, i, RowCodec.TEXT);
                to = RowCodec.putVarint(out, to, shared + rest);
                System.arraycopy(template, prefixAt[i] + 1, out, to, shared);
                System.arraycopy(data, at + bytes - rest, out, to + shared, rest);
                to += shared + rest;
            } else if (bytes > 0) {
                if (isText) {
                    RowCodec.putCode(out, head, i, code + TEXT_CODES);
                }
                System.arraycopy(data, at, out, to, bytes);
                to += bytes;
            }
            at += bytes;
        }
        if (at != end) {
            throw RowCodec.corrupt();
        }
        return Arrays.copyOf(out, to);
    }
}
