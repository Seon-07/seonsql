package com.seonsql.type;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.InputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Date;
import java.sql.Ref;
import java.sql.Struct;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntSupplier;
import java.util.function.LongSupplier;

public final class Value implements Comparable<Value> {
    public static final Value NULL = new Value(null, null);
    public static final int MAX_DECIMAL_EXPONENT = 1000;

    private final DataType type;
    private final Object raw;

    private Value(DataType type, Object raw) {
        this.type = type;
        this.raw = raw;
    }

    public static Value ofNull(DataType type) {
        return type == null ? NULL : new Value(type, null);
    }

    public static Value ofInt(int v) {
        return new Value(DataType.INT, v);
    }

    public static Value ofBigInt(long v) {
        return new Value(DataType.BIGINT, v);
    }

    public static Value ofDouble(double v) {
        return new Value(DataType.DOUBLE, v);
    }

    public static Value ofDecimal(BigDecimal v) {
        return v == null ? ofNull(DataType.DECIMAL) : new Value(DataType.DECIMAL, checkDecimalRange(v));
    }

    /** Stored DECIMAL; skips the range gate so rows an earlier version accepted stay readable. */
    static Value ofStoredDecimal(BigDecimal v) {
        return new Value(DataType.DECIMAL, v);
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

    private static BigDecimal parseDecimal(String s, String targetName) {
        try {
            return checkDecimalRange(new BigDecimal(s.trim()));
        } catch (NumberFormatException e) {
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to " + targetName, e);
        }
    }

    public static Value ofBoolean(boolean v) {
        return new Value(DataType.BOOLEAN, v);
    }

    public static Value ofVarchar(String v) {
        return v == null ? ofNull(DataType.VARCHAR) : new Value(DataType.VARCHAR, v);
    }

    public static Value ofTimestamp(Timestamp v) {
        return v == null ? ofNull(DataType.TIMESTAMP) : new Value(DataType.TIMESTAMP, v);
    }

    /** Drops the time of day a java.sql.Date may carry; it is not stored and must not reach an index key. */
    public static Value ofDate(Date v) {
        return v == null ? ofNull(DataType.DATE) : ofDate(v.toLocalDate());
    }

    public static Value ofDate(LocalDate v) {
        return v == null ? ofNull(DataType.DATE) : new Value(DataType.DATE, Date.valueOf(v));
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
            return ofTimestamp(Timestamp.valueOf(ldt));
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
            return ofVarchar(t.toString());
        }
        if (obj instanceof LocalTime lt) {
            return ofVarchar(Time.valueOf(lt).toString());
        }
        if (obj instanceof java.util.Date ud) {
            return ofTimestamp(new Timestamp(ud.getTime()));
        }
        if (obj instanceof Enum<?> e) {
            return ofVarchar(e.name());
        }
        if (obj instanceof byte[] bytes) {
            // 16 bytes keep the UUID text earlier versions stored, so existing rows still match
            if (bytes.length == 16) {
                ByteBuffer bb = ByteBuffer.wrap(bytes);
                long msb = bb.getLong();
                long lsb = bb.getLong();
                return ofVarchar(new UUID(msb, lsb).toString());
            }
            return ofVarchar(Base64.getEncoder().encodeToString(bytes));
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

    public static Value coerce(Value v, DataType target) {
        if (v == null || v.isNull()) {
            return ofNull(target);
        }
        if (v.type == target) {
            return v;
        }
        return switch (target) {
            case INT -> ofInt(v.asInt());
            case BIGINT -> ofBigInt(v.asLong());
            case DOUBLE -> ofDouble(v.asDouble());
            case DECIMAL -> ofDecimal(v.asBigDecimal());
            case BOOLEAN -> ofBoolean(v.asBoolean());
            case VARCHAR -> ofVarchar(v.asString());
            case TIMESTAMP -> ofTimestamp(v.asTimestamp());
            case DATE -> ofDate(v.asDate());
        };
    }

    public DataType getType() {
        return type;
    }

    public Object getRaw() {
        return raw;
    }

    public boolean isNull() {
        return raw == null;
    }

    public int asInt() {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Integer i) {
            return i;
        }
        if (raw instanceof Boolean b) {
            return b ? 1 : 0;
        }
        try {
            return roundedIntegral("INT").intValueExact();
        } catch (ArithmeticException e) {
            throw outOfRange("INT", e);
        }
    }

    public long asLong() {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Integer i) {
            return i;
        }
        if (raw instanceof Long l) {
            return l;
        }
        if (raw instanceof Boolean b) {
            return b ? 1L : 0L;
        }
        try {
            return roundedIntegral("BIGINT").longValueExact();
        } catch (ArithmeticException e) {
            throw outOfRange("BIGINT", e);
        }
    }

    /** CAST semantics: HALF_UP to an integral BigDecimal; NaN/Infinity and absurd magnitudes are 22003. */
    private BigDecimal roundedIntegral(String targetName) {
        BigDecimal exact;
        if (raw instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) {
                throw outOfRange(targetName, null);
            }
            exact = BigDecimal.valueOf(d);
        } else if (raw instanceof BigDecimal bd) {
            exact = bd;
        } else if (raw instanceof Long l) {
            exact = BigDecimal.valueOf(l);
        } else if (raw instanceof String s) {
            exact = parseDecimal(s, targetName);
        } else {
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to " + targetName);
        }
        if (exact.precision() - exact.scale() > 20) {
            throw outOfRange(targetName, null);
        }
        return exact.setScale(0, RoundingMode.HALF_UP);
    }

    private SeonSqlException outOfRange(String targetName, Throwable cause) {
        return new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Value " + raw + " out of range for " + targetName, cause);
    }

    public double asDouble() {
        if (raw == null) {
            return 0.0;
        }
        if (raw instanceof Number n) {
            return n.doubleValue();
        }
        if (raw instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to DOUBLE", e);
            }
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to DOUBLE");
    }

    public BigDecimal asBigDecimal() {
        if (raw == null) {
            return null;
        }
        if (raw instanceof BigDecimal bd) {
            return bd;
        }
        if (raw instanceof Integer i) {
            return BigDecimal.valueOf(i);
        }
        if (raw instanceof Long l) {
            return BigDecimal.valueOf(l);
        }
        if (raw instanceof Double d) {
            if (d.isNaN() || d.isInfinite()) {
                throw outOfRange("DECIMAL", null);
            }
            return BigDecimal.valueOf(d);
        }
        if (raw instanceof String s) {
            return parseDecimal(s, "DECIMAL");
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to DECIMAL");
    }

    public boolean asBoolean() {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof BigDecimal bd) {
            return bd.signum() != 0;
        }
        if (raw instanceof Double d) {
            return d != 0.0;
        }
        if (raw instanceof Number n) {
            return n.longValue() != 0;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim().toLowerCase();
            if ("true".equals(trimmed) || "1".equals(trimmed) || "t".equals(trimmed) || "yes".equals(trimmed)) {
                return true;
            }
            if ("false".equals(trimmed) || "0".equals(trimmed) || "f".equals(trimmed) || "no".equals(trimmed)) {
                return false;
            }
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to BOOLEAN");
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to BOOLEAN");
    }

    public String asString() {
        if (raw == null) {
            return null;
        }
        return raw.toString();
    }

    public Timestamp asTimestamp() {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Timestamp ts) {
            return ts;
        }
        if (raw instanceof Date d) {
            return new Timestamp(d.getTime());
        }
        if (raw instanceof String s) {
            String trimmed = s.trim().replace('T', ' ');
            try {
                if (trimmed.length() == 10) {
                    return Timestamp.valueOf(trimmed + " 00:00:00");
                }
                return Timestamp.valueOf(trimmed);
            } catch (IllegalArgumentException e) {
                try {
                    return Timestamp.from(Instant.parse(s.trim()));
                } catch (Exception ex) {
                    throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to TIMESTAMP", e);
                }
            }
        }
        if (raw instanceof Number n) {
            return new Timestamp(n.longValue());
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to TIMESTAMP");
    }

    public Date asDate() {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Date d) {
            return d;
        }
        if (raw instanceof Timestamp ts) {
            return Date.valueOf(ts.toLocalDateTime().toLocalDate());
        }
        if (raw instanceof String s) {
            String trimmed = s.trim();
            try {
                if (trimmed.length() > 10) {
                    trimmed = trimmed.substring(0, 10);
                }
                return Date.valueOf(trimmed);
            } catch (IllegalArgumentException e) {
                throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to DATE", e);
            }
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to DATE");
    }

    public Time asTime() {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Timestamp ts) {
            return Time.valueOf(ts.toLocalDateTime().toLocalTime());
        }
        if (raw instanceof String s) {
            return Time.valueOf(s.trim());
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to TIME");
    }

    public static Value add(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        return switch (arithmeticType(a, b)) {
            case DECIMAL -> ofDecimal(a.asBigDecimal().add(b.asBigDecimal()));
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
            case DECIMAL -> ofDecimal(a.asBigDecimal().subtract(b.asBigDecimal()));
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
            case DECIMAL -> ofDecimal(a.asBigDecimal().multiply(b.asBigDecimal()));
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
        return switch (a.type) {
            case INT -> ofInt(checkedInt(() -> Math.negateExact(a.asInt())));
            case BIGINT -> ofBigInt(checkedLong(() -> Math.negateExact(a.asLong())));
            case DOUBLE -> ofDouble(-a.asDouble());
            case DECIMAL -> ofDecimal(a.asBigDecimal().negate());
            default -> throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot negate " + a.type);
        };
    }

    private static DataType arithmeticType(Value a, Value b) {
        if (a.type == DataType.DECIMAL || b.type == DataType.DECIMAL) {
            return DataType.DECIMAL;
        }
        if (a.type == DataType.DOUBLE || b.type == DataType.DOUBLE) {
            return DataType.DOUBLE;
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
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
        BOOLEAN
    }

    private static Family family(DataType t) {
        return switch (t) {
            case INT, BIGINT, DOUBLE, DECIMAL -> Family.NUMERIC;
            case TIMESTAMP, DATE -> Family.TEMPORAL;
            case VARCHAR -> Family.STRING;
            case BOOLEAN -> Family.BOOLEAN;
        };
    }

    /** @return true when values of the two types can be equal under {@link #equals} (hash-compatible) */
    public static boolean sameFamily(DataType a, DataType b) {
        if (a == null || b == null) {
            return a == b;
        }
        return family(a) == family(b);
    }

    private static int compareNumeric(Value x, Value y) {
        if (x.type == DataType.DOUBLE && y.type == DataType.DOUBLE) {
            double d1 = (Double) x.raw;
            double d2 = (Double) y.raw;
            return d1 == d2 ? 0 : Double.compare(d1, d2);
        }
        if (x.type == y.type && x.type == DataType.INT) {
            return Integer.compare((Integer) x.raw, (Integer) y.raw);
        }
        boolean xFloat = x.type == DataType.DOUBLE || x.type == DataType.DECIMAL;
        boolean yFloat = y.type == DataType.DOUBLE || y.type == DataType.DECIMAL;
        if (!xFloat && !yFloat) {
            return Long.compare(x.asLong(), y.asLong());
        }
        if (isNonFinite(x) || isNonFinite(y)) {
            return Double.compare(x.asDouble(), y.asDouble());
        }
        return x.asBigDecimal().compareTo(y.asBigDecimal());
    }

    private static boolean isNonFinite(Value v) {
        return v.raw instanceof Double d && (d.isNaN() || d.isInfinite());
    }

    @Override
    public int compareTo(Value other) {
        if (this.isNull() && other.isNull()) {
            return 0;
        }
        if (this.isNull()) {
            return -1;
        }
        if (other.isNull()) {
            return 1;
        }
        if (this.type.isNumeric() && other.type.isNumeric()) {
            return compareNumeric(this, other);
        }
        if (this.type == other.type) {
            return switch (this.type) {
                case BOOLEAN -> Boolean.compare((Boolean) this.raw, (Boolean) other.raw);
                case VARCHAR -> ((String) this.raw).compareTo((String) other.raw);
                case TIMESTAMP -> ((Timestamp) this.raw).compareTo((Timestamp) other.raw);
                case DATE -> ((Date) this.raw).compareTo((Date) other.raw);
                default -> throw new IllegalStateException("numeric handled above: " + this.type);
            };
        }
        if ((this.type == DataType.TIMESTAMP || this.type == DataType.DATE)
                && (other.type == DataType.TIMESTAMP || other.type == DataType.DATE || other.type == DataType.VARCHAR)) {
            return this.asTimestamp().compareTo(other.asTimestamp());
        }
        if (this.type == DataType.VARCHAR && (other.type == DataType.TIMESTAMP || other.type == DataType.DATE)) {
            return this.asTimestamp().compareTo(other.asTimestamp());
        }
        if (this.type.isNumeric() && other.type == DataType.VARCHAR) {
            return this.asBigDecimal().compareTo(other.asBigDecimal());
        }
        if (this.type == DataType.VARCHAR && other.type.isNumeric()) {
            return this.asBigDecimal().compareTo(other.asBigDecimal());
        }
        return this.asString().compareTo(other.asString());
    }

    /** Equal when both NULL, or same type family and compareTo == 0. Never throws for mixed families. */
    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Value other)) {
            return false;
        }
        if (this.isNull() || other.isNull()) {
            return this.isNull() && other.isNull();
        }
        if (family(this.type) != family(other.type)) {
            return false;
        }
        return compareTo(other) == 0;
    }

    @Override
    public int hashCode() {
        if (raw == null) {
            return 0;
        }
        return switch (family(type)) {
            case NUMERIC -> numericHash();
            case TEMPORAL -> Long.hashCode(asTimestamp().getTime());
            default -> raw.hashCode();
        };
    }

    private int numericHash() {
        if (raw instanceof Integer i) {
            return Long.hashCode(i);
        }
        if (raw instanceof Long l) {
            return Long.hashCode(l);
        }
        if (isNonFinite(this)) {
            return Double.hashCode((Double) raw);
        }
        BigDecimal normalized = asBigDecimal().stripTrailingZeros();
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

    @Override
    public String toString() {
        return raw == null ? "NULL" : raw.toString();
    }
}
