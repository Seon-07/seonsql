package com.seonsql.type;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Objects;
import java.util.UUID;

public final class Value implements Comparable<Value> {
    public static final Value NULL = new Value(null, null);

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
        return v == null ? ofNull(DataType.DECIMAL) : new Value(DataType.DECIMAL, v);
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

    public static Value ofDate(Date v) {
        return v == null ? ofNull(DataType.DATE) : new Value(DataType.DATE, v);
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
            return ofDate(Date.valueOf(ld));
        }
        if (obj instanceof java.util.Date ud) {
            return ofTimestamp(new Timestamp(ud.getTime()));
        }
        if (obj instanceof Enum<?> e) {
            return ofVarchar(e.name());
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
        if (raw instanceof Number n) {
            return n.intValue();
        }
        if (raw instanceof Boolean b) {
            return b ? 1 : 0;
        }
        if (raw instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to INT", e);
            }
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to INT");
    }

    public long asLong() {
        if (raw == null) {
            return 0L;
        }
        if (raw instanceof Number n) {
            return n.longValue();
        }
        if (raw instanceof Boolean b) {
            return b ? 1L : 0L;
        }
        if (raw instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException e) {
                throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to BIGINT", e);
            }
        }
        throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert " + type + " to BIGINT");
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
            return BigDecimal.valueOf(d);
        }
        if (raw instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException e) {
                throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot convert '" + s + "' to DECIMAL", e);
            }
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
        if (raw instanceof Number n) {
            return n.intValue() != 0;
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
        if (a.type == DataType.DECIMAL || b.type == DataType.DECIMAL) {
            return ofDecimal(a.asBigDecimal().add(b.asBigDecimal()));
        }
        if (a.type == DataType.DOUBLE || b.type == DataType.DOUBLE) {
            return ofDouble(a.asDouble() + b.asDouble());
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
            return ofBigInt(a.asLong() + b.asLong());
        }
        return ofInt(a.asInt() + b.asInt());
    }

    public static Value subtract(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        if (a.type == DataType.DECIMAL || b.type == DataType.DECIMAL) {
            return ofDecimal(a.asBigDecimal().subtract(b.asBigDecimal()));
        }
        if (a.type == DataType.DOUBLE || b.type == DataType.DOUBLE) {
            return ofDouble(a.asDouble() - b.asDouble());
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
            return ofBigInt(a.asLong() - b.asLong());
        }
        return ofInt(a.asInt() - b.asInt());
    }

    public static Value multiply(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        if (a.type == DataType.DECIMAL || b.type == DataType.DECIMAL) {
            return ofDecimal(a.asBigDecimal().multiply(b.asBigDecimal()));
        }
        if (a.type == DataType.DOUBLE || b.type == DataType.DOUBLE) {
            return ofDouble(a.asDouble() * b.asDouble());
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
            return ofBigInt(a.asLong() * b.asLong());
        }
        return ofInt(a.asInt() * b.asInt());
    }

    public static Value divide(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        if (a.type == DataType.DECIMAL || b.type == DataType.DECIMAL) {
            return ofDecimal(a.asBigDecimal().divide(b.asBigDecimal(), 10, RoundingMode.HALF_UP));
        }
        if (a.type == DataType.DOUBLE || b.type == DataType.DOUBLE) {
            return ofDouble(a.asDouble() / b.asDouble());
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
            return ofBigInt(a.asLong() / b.asLong());
        }
        return ofInt(a.asInt() / b.asInt());
    }

    public static Value modulo(Value a, Value b) {
        if (a.isNull() || b.isNull()) {
            return NULL;
        }
        if (a.type == DataType.BIGINT || b.type == DataType.BIGINT) {
            return ofBigInt(a.asLong() % b.asLong());
        }
        return ofInt(a.asInt() % b.asInt());
    }

    public static Value negate(Value a) {
        if (a.isNull()) {
            return NULL;
        }
        return switch (a.type) {
            case INT -> ofInt(-a.asInt());
            case BIGINT -> ofBigInt(-a.asLong());
            case DOUBLE -> ofDouble(-a.asDouble());
            case DECIMAL -> ofDecimal(a.asBigDecimal().negate());
            default -> throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Cannot negate " + a.type);
        };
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
        if (this.type == other.type) {
            return switch (this.type) {
                case INT -> Integer.compare((Integer) this.raw, (Integer) other.raw);
                case BIGINT -> Long.compare((Long) this.raw, (Long) other.raw);
                case DOUBLE -> Double.compare((Double) this.raw, (Double) other.raw);
                case DECIMAL -> ((BigDecimal) this.raw).compareTo((BigDecimal) other.raw);
                case BOOLEAN -> Boolean.compare((Boolean) this.raw, (Boolean) other.raw);
                case VARCHAR -> ((String) this.raw).compareTo((String) other.raw);
                case TIMESTAMP -> ((Timestamp) this.raw).compareTo((Timestamp) other.raw);
                case DATE -> ((Date) this.raw).compareTo((Date) other.raw);
            };
        }
        if (this.type.isNumeric() && other.type.isNumeric()) {
            if (this.type == DataType.DECIMAL || other.type == DataType.DECIMAL) {
                return this.asBigDecimal().compareTo(other.asBigDecimal());
            }
            if (this.type == DataType.DOUBLE || other.type == DataType.DOUBLE) {
                return Double.compare(this.asDouble(), other.asDouble());
            }
            return Long.compare(this.asLong(), other.asLong());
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
        return compareTo(other) == 0;
    }

    @Override
    public int hashCode() {
        if (raw == null) {
            return 0;
        }
        if (type == DataType.INT) {
            return Long.hashCode(((Integer) raw).longValue());
        }
        if (type == DataType.BIGINT) {
            return Long.hashCode((Long) raw);
        }
        if (type == DataType.DECIMAL) {
            return ((BigDecimal) raw).stripTrailingZeros().hashCode();
        }
        return Objects.hashCode(raw);
    }

    @Override
    public String toString() {
        return raw == null ? "NULL" : raw.toString();
    }
}
