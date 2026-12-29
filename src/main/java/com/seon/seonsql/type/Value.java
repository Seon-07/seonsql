package com.seon.seonsql.type;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.Ref;
import java.sql.Struct;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;
import java.util.stream.LongStream;

/** One SQL value. Every type has its own class that holds nothing but the primitive, to keep a value at 16 or 24 bytes. */
public abstract sealed class Value implements Comparable<Value> {
    public static final Value NULL = new NullValue(null);
    public static final int MAX_DECIMAL_EXPONENT = 1000;
    /** Largest distance of a DATE or TIMESTAMP from 1970-01-01; its microseconds still fit a long. */
    static final int MAX_EPOCH_DAY = 106_751_991;

    static final long MICROS_PER_DAY = 86_400_000_000L;
    private static final Value TRUE = new BooleanValue(true);
    private static final Value FALSE = new BooleanValue(false);
    private static final Value[] TYPED_NULLS = Arrays.stream(DataType.values()).map(NullValue::new).toArray(Value[]::new);
    private static final long[] POWERS_OF_TEN = LongStream.iterate(1, p -> p * 10).limit(19).toArray();

    private Value() {
    }

    public static Value ofNull(DataType type) {
        return type == null ? NULL : TYPED_NULLS[type.ordinal()];
    }

    public static Value ofInt(int v) {
        return new IntValue(v);
    }

    public static Value ofBigInt(long v) {
        return new BigIntValue(v);
    }

    public static Value ofDouble(double v) {
        return new DoubleValue(v);
    }

    public static Value ofDecimal(BigDecimal v) {
        return v == null ? ofNull(DataType.DECIMAL) : ofStoredDecimal(checkDecimalRange(v));
    }

    /** Stored DECIMAL; skips the range gate so that whatever was accepted once stays readable. */
    static Value ofStoredDecimal(BigDecimal v) {
        // 18 digits always fit a long; moving the point first spares the BigInteger of unscaledValue
        if (v.precision() <= 18) {
            return new DecimalValue(v.scaleByPowerOfTen(v.scale()).longValue(), v.scale());
        }
        BigInteger unscaled = v.unscaledValue();
        return unscaled.bitLength() <= 63 ? new DecimalValue(unscaled.longValue(), v.scale()) : new BigDecimalValue(v);
    }

    static Value ofStoredDecimal(long unscaled, int scale) {
        return new DecimalValue(unscaled, scale);
    }

    /** @param unscaled big-endian two's complement, at least one byte */
    static Value ofStoredDecimal(byte[] unscaled, int scale) {
        if (unscaled.length > 8) {
            return ofStoredDecimal(new BigDecimal(new BigInteger(unscaled), scale));
        }
        long digits = unscaled[0];
        for (int i = 1; i < unscaled.length; i++) {
            digits = digits << 8 | unscaled[i] & 0xFF;
        }
        return new DecimalValue(digits, scale);
    }

    /**
     * Gate for every DECIMAL that enters the engine; rescaling a value such as 1e999999999 builds a huge BigInteger.
     * @throws SeonSqlException 22003 magnitude beyond 10^+-MAX_DECIMAL_EXPONENT or more than 2x that many digits
     */
    public static BigDecimal checkDecimalRange(BigDecimal d) {
        if (d.signum() == 0) {
            return d.scale() < 0 || d.scale() > MAX_DECIMAL_EXPONENT ? BigDecimal.ZERO : d;
        }
        long exponent = (long) d.precision() - d.scale();
        if (exponent > MAX_DECIMAL_EXPONENT || exponent < -MAX_DECIMAL_EXPONENT || d.precision() > 2 * MAX_DECIMAL_EXPONENT) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE,
                    "DECIMAL value out of range (limit 10^" + MAX_DECIMAL_EXPONENT + " and " + 2 * MAX_DECIMAL_EXPONENT + " digits)");
        }
        return d;
    }

    /**
     * Rounds half up to scale decimal places.
     * @throws SeonSqlException 22003 before it computes more digits than a DECIMAL can have
     */
    public static BigDecimal rounded(BigDecimal d, int scale) {
        if (scale > MAX_DECIMAL_EXPONENT && d.signum() != 0 && (long) d.precision() - d.scale() + scale > 2 * MAX_DECIMAL_EXPONENT) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "A DECIMAL cannot have " + scale + " decimal places");
        }
        return d.setScale(scale, RoundingMode.HALF_UP);
    }

    private static BigDecimal parseDecimal(String s, String targetName) {
        try {
            return checkDecimalRange(new BigDecimal(s.trim()));
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to " + targetName, e);
        }
    }

    public static Value ofBoolean(boolean v) {
        return v ? TRUE : FALSE;
    }

    public static Value ofVarchar(String v) {
        return v == null ? ofNull(DataType.VARCHAR) : new VarcharValue(v);
    }

    /** The date and time v shows in the time zone of the JVM. */
    public static Value ofTimestamp(Timestamp v) {
        return v == null ? ofNull(DataType.TIMESTAMP) : timestamp(Temporal.wallClock(v, v.getNanos()));
    }

    /**
     * Keeps nanoseconds for comparisons; {@link #coerce} rounds to the microseconds a TIMESTAMP stores.
     * @throws SeonSqlException 22003 more than about 292000 years away from 1970
     */
    public static Value ofTimestamp(LocalDateTime v) {
        return v == null ? ofNull(DataType.TIMESTAMP) : timestamp(v);
    }

    private static TimestampValue timestamp(LocalDateTime v) {
        long nanoOfDay = v.toLocalTime().toNanoOfDay();
        try {
            long micros = Math.addExact(Math.multiplyExact(v.toLocalDate().toEpochDay(), MICROS_PER_DAY), nanoOfDay / 1000);
            return new TimestampValue(micros, (int) (nanoOfDay % 1000));
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "TIMESTAMP out of range", e);
        }
    }

    /** @param rest nanoseconds after the microsecond, 0 to 999 */
    static Value ofEpochMicros(long micros, int rest) {
        return new TimestampValue(micros, rest);
    }

    /** Drops the time of day a java.sql.Date may carry; it is not stored and must not reach an index key. */
    public static Value ofDate(Date v) {
        return v == null ? ofNull(DataType.DATE) : ofDate(Temporal.wallClock(v, 0).toLocalDate());
    }

    /** @throws SeonSqlException 22003 more than about 292000 years away from 1970 */
    public static Value ofDate(LocalDate v) {
        return v == null ? ofNull(DataType.DATE) : ofEpochDay(v.toEpochDay());
    }

    static Value ofEpochDay(long day) {
        if (day < -MAX_EPOCH_DAY || day > MAX_EPOCH_DAY) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "DATE out of range");
        }
        return new DateValue((int) day);
    }

    /** Rounds to microseconds, but never past the end of the day. */
    public static Value ofTime(LocalTime v) {
        return v == null ? ofNull(DataType.TIME) : ofMicroOfDay(Math.min((v.toNanoOfDay() + 500) / 1000, MICROS_PER_DAY - 1));
    }

    /** @param micros since midnight, less than MICROS_PER_DAY */
    static Value ofMicroOfDay(long micros) {
        return new TimeValue(micros);
    }

    /** @param v is copied, for its owner may change it later */
    public static Value ofBinary(byte[] v) {
        return v == null ? ofNull(DataType.BINARY) : new BinaryValue(v.clone());
    }

    /** @param v is not copied and must never change again */
    public static Value ofOwnBytes(byte[] v) {
        return new BinaryValue(v);
    }

    /** @return the BINARY that a comparison finds equal to this text, or null when there is none */
    public static Value binaryEqualTo(String text) {
        byte[] uuid = uuidBytes(text);
        if (uuid != null) {
            return new BinaryValue(uuid);
        }
        try {
            Value v = new BinaryValue(Base64.getDecoder().decode(text));
            return v.asString().equals(text) ? v : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** @return a BINARY in place of the text that a comparison finds equal to it, any other value as it is */
    public final Value textAsBytes() {
        Value bytes = this instanceof VarcharValue text ? binaryEqualTo(text.v) : null;
        return bytes == null ? this : bytes;
    }

    /** @return 16 bytes for the text of a UUID in upper or lower case, else null */
    private static byte[] uuidBytes(String text) {
        byte[] key = text.length() == 36 ? RowCodec.textKey(text) : null;
        if (key != null && key[0] != RowCodec.UUID_TEXT) {
            key = RowCodec.textKey(text.toLowerCase(Locale.ROOT));
        }
        return key != null && key[0] == RowCodec.UUID_TEXT ? Arrays.copyOfRange(key, 1, key.length) : null;
    }

    public static Value fromJavaObject(Object obj) {
        if (obj == null) {
            return NULL;
        }
        if (obj instanceof Value v) {
            return v;
        }
        if (obj instanceof Integer i) {
            return ofInt(i);
        }
        if (obj instanceof Short s) {
            return ofInt(s.intValue());
        }
        if (obj instanceof Byte b) {
            return ofInt(b.intValue());
        }
        if (obj instanceof Long l) {
            return ofBigInt(l);
        }
        if (obj instanceof Double d) {
            return ofDouble(d);
        }
        if (obj instanceof Float f) {
            return ofDouble(f.doubleValue());
        }
        if (obj instanceof BigDecimal bd) {
            return ofDecimal(bd);
        }
        if (obj instanceof Boolean b) {
            return ofBoolean(b);
        }
        if (obj instanceof String s) {
            return ofVarchar(s);
        }
        if (obj instanceof Character c) {
            return ofVarchar(c.toString());
        }
        if (obj instanceof UUID u) {
            return ofVarchar(u.toString());
        }
        if (obj instanceof Timestamp ts) {
            return ofTimestamp(ts);
        }
        if (obj instanceof LocalDateTime ldt) {
            return ofTimestamp(ldt);
        }
        if (obj instanceof Instant inst) {
            return ofTimestamp(Timestamp.from(inst));
        }
        if (obj instanceof OffsetDateTime odt) {
            return ofTimestamp(Timestamp.from(odt.toInstant()));
        }
        if (obj instanceof ZonedDateTime zdt) {
            return ofTimestamp(Timestamp.from(zdt.toInstant()));
        }
        if (obj instanceof Date d) {
            return ofDate(d);
        }
        if (obj instanceof LocalDate ld) {
            return ofDate(ld);
        }
        if (obj instanceof Time t) {
            return ofTime(Temporal.wallClock(t, Math.floorMod(t.getTime(), 1000) * 1_000_000).toLocalTime());
        }
        if (obj instanceof LocalTime lt) {
            return ofTime(lt);
        }
        if (obj instanceof java.util.Date ud) {
            return ofTimestamp(new Timestamp(ud.getTime()));
        }
        if (obj instanceof Enum<?> e) {
            return ofVarchar(e.name());
        }
        if (obj instanceof byte[] bytes) {
            return ofBinary(bytes);
        }
        if (obj instanceof BigInteger bi) {
            return ofDecimal(new BigDecimal(bi));
        }
        if (obj instanceof Number n) {
            return ofDecimal(parseDecimal(n.toString(), "DECIMAL"));
        }
        boolean noTextForm = obj.getClass().isArray() || obj instanceof Collection<?> || obj instanceof Map<?, ?>
                || obj instanceof InputStream || obj instanceof Reader || obj instanceof Blob || obj instanceof Clob
                || obj instanceof Array || obj instanceof Struct || obj instanceof Ref;
        if (noTextForm) {
            throw new SeonSqlException(SqlState.INVALID_CAST, "Unsupported parameter type " + obj.getClass().getName());
        }
        return ofVarchar(obj.toString());
    }

    /** Converts like CAST; a TIMESTAMP is rounded to microseconds even when the type stays the same. */
    public static Value coerce(Value v, DataType target) {
        if (v == null || v.isNull()) {
            return ofNull(target);
        }
        if (v.getType() == target) {
            return v instanceof TimestampValue t ? t.rounded() : v;
        }
        return switch (target) {
            case INT -> ofInt(v.asInt());
            case BIGINT -> ofBigInt(v.asLong());
            case DOUBLE -> ofDouble(v.asDouble());
            case DECIMAL -> ofDecimal(v.asBigDecimal());
            case BOOLEAN -> ofBoolean(v.asBoolean());
            case VARCHAR -> ofVarchar(v.asString());
            case TIMESTAMP -> v.exactTimestamp().rounded();
            case DATE -> ofDate(v.asLocalDate());
            case TIME -> v.exactTime();
            case BINARY -> v.toBinary();
        };
    }

    public abstract DataType getType();

    /** @return estimated memory of the characters or bytes, 0 for other types */
    public long contentBytes() {
        return 0;
    }

    /** The Java object JDBC hands out, or null. */
    public abstract Object getRaw();

    @Override
    public abstract String toString();

    public final boolean isNull() {
        return this instanceof NullValue;
    }

    public int asInt() {
        try {
            return roundedIntegral("INT").intValueExact();
        } catch (ArithmeticException e) {
            throw outOfRange("INT", e);
        }
    }

    public long asLong() {
        try {
            return roundedIntegral("BIGINT").longValueExact();
        } catch (ArithmeticException e) {
            throw outOfRange("BIGINT", e);
        }
    }

    /** CAST semantics: HALF_UP to an integral BigDecimal; NaN/Infinity and absurd magnitudes are 22003. */
    private BigDecimal roundedIntegral(String targetName) {
        BigDecimal exact = exact(targetName);
        if (exact.precision() - exact.scale() > 20) {
            throw outOfRange(targetName, null);
        }
        return exact.setScale(0, RoundingMode.HALF_UP);
    }

    /** @param targetName type to name in the message of a failure */
    BigDecimal exact(String targetName) {
        throw cannotConvert(targetName);
    }

    final SeonSqlException cannotConvert(String targetName) {
        return new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + getType() + " to " + targetName);
    }

    final SeonSqlException outOfRange(String targetName, Throwable cause) {
        return new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Value " + this + " out of range for " + targetName, cause);
    }

    public double asDouble() {
        throw cannotConvert("DOUBLE");
    }

    public BigDecimal asBigDecimal() {
        return exact("DECIMAL");
    }

    public boolean asBoolean() {
        throw cannotConvert("BOOLEAN");
    }

    public String asString() {
        return toString();
    }

    public final Timestamp asTimestamp() {
        LocalDateTime at = asLocalDateTime();
        return at == null ? null : Timestamp.valueOf(at);
    }

    public final Date asDate() {
        LocalDate day = asLocalDate();
        return day == null ? null : Date.valueOf(day);
    }

    public final LocalDateTime asLocalDateTime() {
        return isNull() ? null : exactTimestamp().toLocalDateTime();
    }

    public LocalDate asLocalDate() {
        throw cannotConvert("DATE");
    }

    /** Keeps milliseconds, all that a java.sql.Time can hold. */
    public Time asTime() {
        return time(asLocalTime());
    }

    private static Time time(LocalTime at) {
        if (at == null) {
            return null;
        }
        Time time = Time.valueOf(at);
        time.setTime(time.getTime() + at.getNano() / 1_000_000);
        return time;
    }

    public final LocalTime asLocalTime() {
        return isNull() ? null : exactTime().toLocalTime();
    }

    TimeValue exactTime() {
        throw cannotConvert("TIME");
    }

    /**
     * Rounds a TIME as a TIME(digits) column does; other values stay as they are.
     * @param digits after the seconds, 0 to 6; the last one of the day is not rounded up to midnight
     */
    public final Value roundedTime(int digits) {
        if (!(this instanceof TimeValue t)) {
            return this;
        }
        long unit = POWERS_OF_TEN[6 - digits];
        long rounded = Math.min((t.micros + unit / 2) / unit * unit, MICROS_PER_DAY - unit);
        return rounded == t.micros ? this : new TimeValue(rounded);
    }

    BinaryValue toBinary() {
        throw cannotConvert("BINARY");
    }

    /**
     * The bytes of a BINARY, shared and not to be changed, or those that a text stands for.
     * @return for a text that 3.1.0 stored for bytes, a UUID or exact Base64, those bytes; for any other its UTF-8
     */
    public byte[] asBytes() {
        String s = asString();
        byte[] uuid = uuidBytes(s);
        if (uuid != null) {
            return uuid;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(s);
            // text such as "abc" also decodes but is not what 3.1.0 wrote
            if (Base64.getEncoder().encodeToString(decoded).equals(s)) {
                return decoded;
            }
        } catch (IllegalArgumentException notBase64) {
            // plain text
        }
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** The TIMESTAMP that comparisons with a TIMESTAMP or DATE use, nanoseconds included. */
    public final Value asExactTimestamp() {
        return exactTimestamp();
    }

    TimestampValue exactTimestamp() {
        throw cannotConvert("TIMESTAMP");
    }

    /** Numbers are milliseconds since 1970 in UTC, shown in the time zone of the JVM. */
    private static TimestampValue ofEpochMillis(long millis) {
        return (TimestampValue) ofTimestamp(new Timestamp(millis));
    }

    public static Value add(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        return switch (arithmeticType(a, b)) {
            case DECIMAL -> {
                if (a instanceof DecimalValue x && b instanceof DecimalValue y && x.scale == y.scale && isPlainScale(x.scale)) {
                    long sum = x.unscaled + y.unscaled;
                    if (((x.unscaled ^ sum) & (y.unscaled ^ sum)) >= 0) {
                        yield new DecimalValue(sum, x.scale);
                    }
                }
                yield ofDecimal(a.asBigDecimal().add(b.asBigDecimal()));
            }
            case DOUBLE -> ofDouble(a.asDouble() + b.asDouble());
            case BIGINT -> ofBigInt(checkedLong(() -> Math.addExact(a.asLong(), b.asLong())));
            default -> ofInt(checkedInt(() -> Math.addExact(a.asInt(), b.asInt())));
        };
    }

    public static Value subtract(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        return switch (arithmeticType(a, b)) {
            case DECIMAL -> {
                if (a instanceof DecimalValue x && b instanceof DecimalValue y && x.scale == y.scale && isPlainScale(x.scale)) {
                    long difference = x.unscaled - y.unscaled;
                    if (((x.unscaled ^ y.unscaled) & (x.unscaled ^ difference)) >= 0) {
                        yield new DecimalValue(difference, x.scale);
                    }
                }
                yield ofDecimal(a.asBigDecimal().subtract(b.asBigDecimal()));
            }
            case DOUBLE -> ofDouble(a.asDouble() - b.asDouble());
            case BIGINT -> ofBigInt(checkedLong(() -> Math.subtractExact(a.asLong(), b.asLong())));
            default -> ofInt(checkedInt(() -> Math.subtractExact(a.asInt(), b.asInt())));
        };
    }

    public static Value multiply(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        return switch (arithmeticType(a, b)) {
            case DECIMAL -> {
                DecimalValue x = compact(a);
                DecimalValue y = compact(b);
                if (x != null && y != null && isPlainScale(x.scale) && isPlainScale(y.scale) && isPlainScale(x.scale + y.scale)) {
                    long product = x.unscaled * y.unscaled;
                    if (Math.multiplyHigh(x.unscaled, y.unscaled) == product >> 63) {
                        yield new DecimalValue(product, x.scale + y.scale);
                    }
                }
                yield ofDecimal(a.asBigDecimal().multiply(b.asBigDecimal()));
            }
            case DOUBLE -> ofDouble(a.asDouble() * b.asDouble());
            case BIGINT -> ofBigInt(checkedLong(() -> Math.multiplyExact(a.asLong(), b.asLong())));
            default -> ofInt(checkedInt(() -> Math.multiplyExact(a.asInt(), b.asInt())));
        };
    }

    public static Value divide(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        DataType t = arithmeticType(a, b);
        requireNonZeroDivisor(b, t);
        return switch (t) {
            case DECIMAL -> ofDecimal(a.asBigDecimal().divide(b.asBigDecimal(), 10, RoundingMode.HALF_UP));
            case DOUBLE -> ofDouble(a.asDouble() / b.asDouble());
            case BIGINT -> ofBigInt(checkedLong(() -> Math.divideExact(a.asLong(), b.asLong())));
            default -> ofInt(checkedInt(() -> Math.divideExact(a.asInt(), b.asInt())));
        };
    }

    public static Value modulo(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        DataType t = arithmeticType(a, b);
        requireNonZeroDivisor(b, t);
        return switch (t) {
            case DECIMAL -> ofDecimal(a.asBigDecimal().remainder(b.asBigDecimal()));
            case DOUBLE -> ofDouble(a.asDouble() % b.asDouble());
            case BIGINT -> ofBigInt(a.asLong() % b.asLong());
            default -> ofInt(a.asInt() % b.asInt());
        };
    }

    public static Value negate(Value a) {
        if (a.isNull()) {
            return NULL;
        }
        return switch (a.getType()) {
            case INT -> ofInt(checkedInt(() -> Math.negateExact(a.asInt())));
            case BIGINT -> ofBigInt(checkedLong(() -> Math.negateExact(a.asLong())));
            case DOUBLE -> ofDouble(-a.asDouble());
            case DECIMAL -> ofDecimal(a.asBigDecimal().negate());
            default -> throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot negate " + a.getType());
        };
    }

    /** @return v as digits in a long, or null for a longer DECIMAL and for other types than INT, BIGINT and DECIMAL */
    private static DecimalValue compact(Value v) {
        if (v instanceof IntValue || v instanceof BigIntValue) {
            return new DecimalValue(v.asLong(), 0);
        }
        return v instanceof DecimalValue d ? d : null;
    }

    /** @return true for a scale at which no digits in a long can leave the range of checkDecimalRange */
    private static boolean isPlainScale(int scale) {
        return scale >= 0 && scale <= MAX_DECIMAL_EXPONENT;
    }

    private static DataType arithmeticType(Value a, Value b) {
        DataType x = a.getType();
        DataType y = b.getType();
        if (x == DataType.DECIMAL || y == DataType.DECIMAL) {
            return DataType.DECIMAL;
        }
        if (x == DataType.DOUBLE || y == DataType.DOUBLE) {
            return DataType.DOUBLE;
        }
        if (x == DataType.BIGINT || y == DataType.BIGINT) {
            return DataType.BIGINT;
        }
        return DataType.INT;
    }

    private static void requireNonZeroDivisor(Value divisor, DataType arithmeticType) {
        boolean zero = switch (arithmeticType) {
            case DECIMAL -> divisor.asBigDecimal().signum() == 0;
            case DOUBLE -> divisor.asDouble() == 0.0;
            case BIGINT -> divisor.asLong() == 0L;
            default -> divisor.asInt() == 0;
        };
        if (zero) {
            throw new SeonSqlException(SqlState.DIVISION_BY_ZERO, "Division by zero");
        }
    }

    private static int checkedInt(IntSupplier op) {
        try {
            return op.getAsInt();
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "INT out of range", e);
        }
    }

    private static long checkedLong(LongSupplier op) {
        try {
            return op.getAsLong();
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "BIGINT out of range", e);
        }
    }

    private enum Family {
        NUMERIC,
        TEMPORAL,
        STRING,
        BOOLEAN,
        TIME,
        BINARY
    }

    private static Family family(DataType t) {
        return switch (t) {
            case INT, BIGINT, DOUBLE, DECIMAL -> Family.NUMERIC;
            case TIMESTAMP, DATE -> Family.TEMPORAL;
            case VARCHAR -> Family.STRING;
            case BOOLEAN -> Family.BOOLEAN;
            case TIME -> Family.TIME;
            case BINARY -> Family.BINARY;
        };
    }

    /** @return true when values of the two types can be equal under {@link #equals} (hash-compatible) */
    public static boolean sameFamily(DataType a, DataType b) {
        if (a == null || b == null) {
            return a == b;
        }
        return family(a) == family(b);
    }

    /**
     * A long in the order of {@link #compareTo} among values of one type; not for NULL, VARCHAR and BINARY.
     * @param scale digits a DECIMAL keeps after the point, rounded down; one beyond a long becomes the nearest long
     */
    public final long toOrderedLong(int scale) {
        return switch (this) {
            case IntValue i -> i.v;
            case BigIntValue i -> i.v;
            case BooleanValue b -> b.v ? 1 : 0;
            case DateValue d -> d.days;
            case TimestampValue t -> t.micros;
            case TimeValue t -> t.micros;
            case DoubleValue d -> {
                long bits = Double.doubleToLongBits(d.v == 0 ? 0.0 : d.v);
                yield bits ^ (bits >> 63 & Long.MAX_VALUE);
            }
            case DecimalValue d when d.scale == scale -> d.unscaled;
            case DecimalValue d -> orderedLong(BigDecimal.valueOf(d.unscaled, d.scale), scale);
            case BigDecimalValue d -> orderedLong(d.v, scale);
            case VarcharValue v -> throw v.cannotConvert("BIGINT");
            case BinaryValue v -> throw v.cannotConvert("BIGINT");
            case NullValue v -> throw v.cannotConvert("BIGINT");
        };
    }

    /** @return a text in the order of {@link #compareTo} among values of one type: of a BINARY, a character per byte */
    public final String toOrderedText() {
        return this instanceof BinaryValue b ? new String(b.v, StandardCharsets.ISO_8859_1) : asString();
    }

    private static long orderedLong(BigDecimal d, int scale) {
        BigInteger digits = d.setScale(scale, RoundingMode.FLOOR).unscaledValue();
        if (digits.bitLength() > 63) {
            return digits.signum() < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return digits.longValue();
    }

    /** Compares values that are not both of the same class. */
    private static int compareMixed(Value x, Value y) {
        if (x.isNull() || y.isNull()) {
            return x.isNull() ? (y.isNull() ? 0 : -1) : 1;
        }
        Family fx = family(x.getType());
        Family fy = family(y.getType());
        if (fx == Family.NUMERIC && fy == Family.NUMERIC) {
            return compareNumeric(x, y);
        }
        if ((fx == Family.TEMPORAL && (fy == Family.TEMPORAL || fy == Family.STRING)) || (fx == Family.STRING && fy == Family.TEMPORAL)) {
            return x.exactTimestamp().compareTo(y.exactTimestamp());
        }
        if ((fx == Family.NUMERIC && fy == Family.STRING) || (fx == Family.STRING && fy == Family.NUMERIC)) {
            return x.asBigDecimal().compareTo(y.asBigDecimal());
        }
        if ((fx == Family.TIME && fy == Family.STRING) || (fx == Family.STRING && fy == Family.TIME)) {
            return x.exactTime().compareTo(y.exactTime());
        }
        String left = x.asString();
        String right = y.asString();
        int order = left.compareTo(right);
        // a UUID in upper case is the text of the same 16 bytes
        return order != 0 && (isUuid(x) || isUuid(y)) && left.equalsIgnoreCase(right) ? 0 : order;
    }

    private static boolean isUuid(Value v) {
        return v instanceof BinaryValue b && b.v.length == 16;
    }

    private static int compareNumeric(Value x, Value y) {
        boolean xInteger = x instanceof IntValue || x instanceof BigIntValue;
        boolean yInteger = y instanceof IntValue || y instanceof BigIntValue;
        if (xInteger && yInteger) {
            return Long.compare(x.asLong(), y.asLong());
        }
        DecimalValue left = compact(x);
        DecimalValue right = compact(y);
        if (left != null && right != null) {
            return compareScaled(left.unscaled, left.scale, right.unscaled, right.scale);
        }
        if (isNonFinite(x) || isNonFinite(y)) {
            return Double.compare(x.asDouble(), y.asDouble());
        }
        return x.asBigDecimal().compareTo(y.asBigDecimal());
    }

    private static int compareScaled(long a, int aScale, long b, int bScale) {
        if (aScale == bScale) {
            return Long.compare(a, b);
        }
        if (aScale > bScale) {
            return -compareScaled(b, bScale, a, aScale);
        }
        long shift = (long) bScale - aScale;
        if (shift >= POWERS_OF_TEN.length) {
            return BigDecimal.valueOf(a, aScale).compareTo(BigDecimal.valueOf(b, bScale));
        }
        long power = POWERS_OF_TEN[(int) shift];
        long scaled = a * power;
        // when a does not fit a long at the scale of b, it is farther from zero than any b
        return Math.multiplyHigh(a, power) == scaled >> 63 ? Long.compare(scaled, b) : Long.signum(a);
    }

    private static boolean isNonFinite(Value v) {
        return v instanceof DoubleValue d && !Double.isFinite(d.v);
    }

    /** Equal when both NULL, or same type family and compareTo == 0. Never throws for mixed families. */
    @Override
    public final boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Value other)) {
            return false;
        }
        if (getClass() != o.getClass() && (isNull() || other.isNull() || family(getType()) != family(other.getType()))) {
            return false;
        }
        return compareTo(other) == 0;
    }

    @Override
    public abstract int hashCode();

    /** Equal numbers of different types have the same hash. */
    private static int numericHash(BigDecimal d) {
        BigDecimal normalized = d.stripTrailingZeros();
        if (normalized.signum() == 0) {
            return Long.hashCode(0L);
        }
        if (normalized.scale() <= 0 && normalized.precision() - normalized.scale() <= 19) {
            try {
                return Long.hashCode(normalized.longValueExact());
            } catch (ArithmeticException ignored) {
                // beyond long range: fall through to the BigDecimal hash
            }
        }
        return normalized.hashCode();
    }

    static final class NullValue extends Value {
        private final DataType type;

        private NullValue(DataType type) {
            this.type = type;
        }

        @Override
        public DataType getType() {
            return type;
        }

        @Override
        public Object getRaw() {
            return null;
        }

        @Override
        public int asInt() {
            return 0;
        }

        @Override
        public long asLong() {
            return 0L;
        }

        @Override
        public double asDouble() {
            return 0.0;
        }

        @Override
        public BigDecimal asBigDecimal() {
            return null;
        }

        @Override
        public boolean asBoolean() {
            return false;
        }

        @Override
        public String asString() {
            return null;
        }

        @Override
        public LocalDate asLocalDate() {
            return null;
        }

        @Override
        public int compareTo(Value other) {
            return other.isNull() ? 0 : -1;
        }

        @Override
        public int hashCode() {
            return 0;
        }

        @Override
        public String toString() {
            return "NULL";
        }
    }

    static final class IntValue extends Value {
        final int v;

        private IntValue(int v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.INT;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public int asInt() {
            return v;
        }

        @Override
        public long asLong() {
            return v;
        }

        @Override
        public double asDouble() {
            return v;
        }

        @Override
        BigDecimal exact(String targetName) {
            return BigDecimal.valueOf(v);
        }

        @Override
        public boolean asBoolean() {
            return v != 0;
        }

        @Override
        TimestampValue exactTimestamp() {
            return ofEpochMillis(v);
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof IntValue o ? Integer.compare(v, o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(v);
        }

        @Override
        public String toString() {
            return Integer.toString(v);
        }
    }

    static final class BigIntValue extends Value {
        final long v;

        private BigIntValue(long v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.BIGINT;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public int asInt() {
            if ((int) v != v) {
                throw outOfRange("INT", null);
            }
            return (int) v;
        }

        @Override
        public long asLong() {
            return v;
        }

        @Override
        public double asDouble() {
            return v;
        }

        @Override
        BigDecimal exact(String targetName) {
            return BigDecimal.valueOf(v);
        }

        @Override
        public boolean asBoolean() {
            return v != 0;
        }

        @Override
        TimestampValue exactTimestamp() {
            return ofEpochMillis(v);
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof BigIntValue o ? Long.compare(v, o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(v);
        }

        @Override
        public String toString() {
            return Long.toString(v);
        }
    }

    static final class DoubleValue extends Value {
        final double v;

        private DoubleValue(double v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.DOUBLE;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public double asDouble() {
            return v;
        }

        @Override
        BigDecimal exact(String targetName) {
            if (!Double.isFinite(v)) {
                throw outOfRange(targetName, null);
            }
            return BigDecimal.valueOf(v);
        }

        @Override
        public boolean asBoolean() {
            return v != 0.0;
        }

        @Override
        TimestampValue exactTimestamp() {
            return ofEpochMillis((long) v);
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof DoubleValue o ? (v == o.v ? 0 : Double.compare(v, o.v)) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Double.isFinite(v) ? numericHash(BigDecimal.valueOf(v)) : Double.hashCode(v);
        }

        @Override
        public String toString() {
            return Double.toString(v);
        }
    }

    /** DECIMAL whose digits fit a long. */
    static final class DecimalValue extends Value {
        final long unscaled;
        final int scale;

        private DecimalValue(long unscaled, int scale) {
            this.unscaled = unscaled;
            this.scale = scale;
        }

        @Override
        public DataType getType() {
            return DataType.DECIMAL;
        }

        @Override
        public Object getRaw() {
            return asBigDecimal();
        }

        @Override
        public double asDouble() {
            return asBigDecimal().doubleValue();
        }

        @Override
        BigDecimal exact(String targetName) {
            return BigDecimal.valueOf(unscaled, scale);
        }

        @Override
        public boolean asBoolean() {
            return unscaled != 0;
        }

        @Override
        TimestampValue exactTimestamp() {
            return ofEpochMillis(asBigDecimal().longValue());
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof DecimalValue o ? compareScaled(unscaled, scale, o.unscaled, o.scale) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            long digits = unscaled;
            int fraction = scale;
            while (fraction > 0 && digits % 10 == 0) {
                if (digits == 0) {
                    return Long.hashCode(0L);
                }
                digits /= 10;
                fraction--;
            }
            return fraction == 0 ? Long.hashCode(digits) : numericHash(BigDecimal.valueOf(digits, fraction));
        }

        @Override
        public String toString() {
            return asBigDecimal().toString();
        }
    }

    /** DECIMAL with more digits than a long holds. */
    static final class BigDecimalValue extends Value {
        final BigDecimal v;

        private BigDecimalValue(BigDecimal v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.DECIMAL;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public double asDouble() {
            return v.doubleValue();
        }

        @Override
        BigDecimal exact(String targetName) {
            return v;
        }

        @Override
        public boolean asBoolean() {
            return v.signum() != 0;
        }

        @Override
        TimestampValue exactTimestamp() {
            return ofEpochMillis(v.longValue());
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof BigDecimalValue o ? v.compareTo(o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return numericHash(v);
        }

        @Override
        public String toString() {
            return v.toString();
        }
    }

    static final class BooleanValue extends Value {
        final boolean v;

        private BooleanValue(boolean v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.BOOLEAN;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public int asInt() {
            return v ? 1 : 0;
        }

        @Override
        public long asLong() {
            return v ? 1L : 0L;
        }

        @Override
        public boolean asBoolean() {
            return v;
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof BooleanValue o ? Boolean.compare(v, o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Boolean.hashCode(v);
        }

        @Override
        public String toString() {
            return Boolean.toString(v);
        }
    }

    static final class VarcharValue extends Value {
        final String v;

        private VarcharValue(String v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.VARCHAR;
        }

        @Override
        public Object getRaw() {
            return v;
        }

        @Override
        public long contentBytes() {
            return 2L * v.length();
        }

        private SeonSqlException unreadable(String targetName, Throwable cause) {
            return new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + v + "' to " + targetName, cause);
        }

        @Override
        public double asDouble() {
            try {
                return Double.parseDouble(v.trim());
            } catch (NumberFormatException e) {
                throw unreadable("DOUBLE", e);
            }
        }

        @Override
        BigDecimal exact(String targetName) {
            return parseDecimal(v, targetName);
        }

        @Override
        public boolean asBoolean() {
            return switch (v.trim().toLowerCase()) {
                case "true", "1", "t", "yes" -> true;
                case "false", "0", "f", "no" -> false;
                default -> throw unreadable("BOOLEAN", null);
            };
        }

        @Override
        public LocalDate asLocalDate() {
            String trimmed = v.trim();
            try {
                return Temporal.parseDate(trimmed.length() > 10 ? trimmed.substring(0, 10) : trimmed);
            } catch (IllegalArgumentException e) {
                throw unreadable("DATE", e);
            }
        }

        /** A time with an offset, such as OffsetTime prints, becomes the local time of the JVM. */
        @Override
        TimeValue exactTime() {
            try {
                return (TimeValue) ofTime(Temporal.parseTime(v.trim()));
            } catch (IllegalArgumentException e) {
                try {
                    return (TimeValue) ofTime(OffsetTime.parse(v.trim())
                            .withOffsetSameInstant(OffsetTime.now().getOffset()).toLocalTime());
                } catch (DateTimeException noOffset) {
                    throw unreadable("TIME", e);
                }
            }
        }

        @Override
        BinaryValue toBinary() {
            byte[] uuid = uuidBytes(v);
            return new BinaryValue(uuid == null ? v.getBytes(StandardCharsets.UTF_8) : uuid);
        }

        @Override
        TimestampValue exactTimestamp() {
            String trimmed = v.trim().replace('T', ' ');
            try {
                return timestamp(trimmed.length() == 10 ? Temporal.parseDate(trimmed).atStartOfDay() : Temporal.parseTimestamp(trimmed));
            } catch (IllegalArgumentException e) {
                Timestamp instant;
                try {
                    instant = Timestamp.from(Instant.parse(v.trim()));
                } catch (DateTimeException | IllegalArgumentException ex) {
                    throw unreadable("TIMESTAMP", e);
                }
                return (TimestampValue) ofTimestamp(instant);
            }
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof VarcharValue o ? v.compareTo(o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return v.hashCode();
        }

        @Override
        public String toString() {
            return v;
        }
    }

    static final class TimestampValue extends Value {
        final long micros;
        /** Nanoseconds after the microsecond; 0 in every stored value. */
        final int rest;

        private TimestampValue(long micros, int rest) {
            this.micros = micros;
            this.rest = rest;
        }

        private TimestampValue rounded() {
            if (rest == 0) {
                return this;
            }
            if (rest >= 500 && micros == Long.MAX_VALUE) {
                throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "TIMESTAMP out of range");
            }
            return new TimestampValue(rest >= 500 ? micros + 1 : micros, 0);
        }

        private LocalDateTime toLocalDateTime() {
            return LocalDateTime.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                    (int) Math.floorMod(micros, 1_000_000L) * 1000 + rest, ZoneOffset.UTC);
        }

        @Override
        public DataType getType() {
            return DataType.TIMESTAMP;
        }

        @Override
        public Object getRaw() {
            return asTimestamp();
        }

        @Override
        public LocalDate asLocalDate() {
            return LocalDate.ofEpochDay(Math.floorDiv(micros, MICROS_PER_DAY));
        }

        @Override
        public Time asTime() {
            return time(toLocalDateTime().toLocalTime());
        }

        @Override
        TimeValue exactTime() {
            return (TimeValue) ofTime(toLocalDateTime().toLocalTime());
        }

        @Override
        TimestampValue exactTimestamp() {
            return this;
        }

        @Override
        public int compareTo(Value other) {
            if (other instanceof TimestampValue o) {
                return micros == o.micros ? Integer.compare(rest, o.rest) : Long.compare(micros, o.micros);
            }
            return compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(micros);
        }

        @Override
        public String toString() {
            return Temporal.text(toLocalDateTime());
        }
    }

    static final class DateValue extends Value {
        final int days;

        private DateValue(int days) {
            this.days = days;
        }

        @Override
        public DataType getType() {
            return DataType.DATE;
        }

        @Override
        public Object getRaw() {
            return asDate();
        }

        @Override
        public LocalDate asLocalDate() {
            return LocalDate.ofEpochDay(days);
        }

        @Override
        TimestampValue exactTimestamp() {
            return new TimestampValue(days * MICROS_PER_DAY, 0);
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof DateValue o ? Integer.compare(days, o.days) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            // the hash of the TIMESTAMP at midnight, which is equal
            return Long.hashCode(days * MICROS_PER_DAY);
        }

        @Override
        public String toString() {
            return Temporal.text(asLocalDate());
        }
    }

    static final class TimeValue extends Value {
        /** Since midnight, less than MICROS_PER_DAY. */
        final long micros;

        private TimeValue(long micros) {
            this.micros = micros;
        }

        private LocalTime toLocalTime() {
            return LocalTime.ofNanoOfDay(micros * 1000);
        }

        @Override
        public DataType getType() {
            return DataType.TIME;
        }

        @Override
        public Object getRaw() {
            return asTime();
        }

        @Override
        TimeValue exactTime() {
            return this;
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof TimeValue o ? Long.compare(micros, o.micros) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Long.hashCode(micros);
        }

        @Override
        public String toString() {
            return Temporal.text(toLocalTime());
        }
    }

    static final class BinaryValue extends Value {
        /** Never changes: ofBinary and getRaw copy, as JDBC callers may write into their arrays; asBytes shares it. */
        final byte[] v;

        private BinaryValue(byte[] v) {
            this.v = v;
        }

        @Override
        public DataType getType() {
            return DataType.BINARY;
        }

        @Override
        public Object getRaw() {
            return v.clone();
        }

        @Override
        public long contentBytes() {
            return v.length;
        }

        @Override
        BinaryValue toBinary() {
            return this;
        }

        @Override
        public byte[] asBytes() {
            return v;
        }

        @Override
        public int compareTo(Value other) {
            return other instanceof BinaryValue o ? Arrays.compareUnsigned(v, o.v) : compareMixed(this, other);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(v);
        }

        /** The text that a VARCHAR column holds for these bytes, unchanged since 3.1.0 so that its rows still match. */
        @Override
        public String toString() {
            return v.length == 16 ? RowCodec.uuid(v, 0) : Base64.getEncoder().encodeToString(v);
        }
    }
}
