package com.seon.seonsql.type;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

/** Store assignment (INSERT/UPDATE/DEFAULT/backfill): stricter than CAST, which rounds. */
public final class ColumnAssignment {
    private ColumnAssignment() {
    }

    /**
     * Converts v for storage in col.
     * @throws SeonSqlException 22003 fractional or out-of-range number, 22001 VARCHAR(n) or VARBINARY(n) overflow
     */
    public static Value assign(Value v, ColumnDefinition col) {
        DataType target = col.getType();
        if (v == null || v.isNull()) {
            return Value.ofNull(target);
        }
        return switch (target) {
            case INT, BIGINT -> {
                DataType source = v.getType();
                if (source == DataType.DECIMAL || source == DataType.DOUBLE || source == DataType.VARCHAR) {
                    BigDecimal exact = v.asBigDecimal();
                    if (exact.signum() != 0 && exact.stripTrailingZeros().scale() > 0) {
                        throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE,
                                "Value " + v + " has a fractional part and cannot be stored in " + target + " column " + col.getName());
                    }
                }
                yield Value.coerce(v, target);
            }
            case VARCHAR -> {
                String s = asStored(Value.coerce(v, DataType.VARCHAR).asString());
                int max = col.getLength();
                if (max <= 0 || s.length() <= max || s.codePointCount(0, s.length()) <= max) {
                    yield Value.ofVarchar(s);
                }
                int cut = s.offsetByCodePoints(0, max);
                // SQL standard: trailing blanks beyond the length are truncated silently
                if (s.substring(cut).chars().allMatch(c -> c == ' ')) {
                    yield Value.ofVarchar(s.substring(0, cut));
                }
                throw new SeonSqlException(SqlState.VALUE_TOO_LONG,
                        "Value too long for column " + col.getName() + " VARCHAR(" + max + ")");
            }
            case DECIMAL -> {
                BigDecimal d = Value.coerce(v, DataType.DECIMAL).asBigDecimal();
                int precision = col.getPrecision();
                if (precision <= 0) {
                    yield Value.ofDecimal(d);
                }
                BigDecimal scaled = Value.rounded(d, col.getScale());
                if (scaled.precision() - scaled.scale() > precision - col.getScale()) {
                    throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Value " + v + " out of range for column "
                            + col.getName() + " DECIMAL(" + precision + "," + col.getScale() + ")");
                }
                yield Value.ofDecimal(scaled);
            }
            case TIME -> Value.coerce(v, target).roundedTime(col.getScale());
            case BINARY -> {
                Value bytes = Value.coerce(v, target);
                int max = col.getLength();
                if (max > 0 && ((Value.BinaryValue) bytes).v.length > max) {
                    throw new SeonSqlException(SqlState.VALUE_TOO_LONG,
                            "Value too long for column " + col.getName() + " VARBINARY(" + max + ")");
                }
                yield bytes;
            }
            default -> Value.coerce(v, target);
        };
    }

    /** @return the text a row gives back, in which '?' replaces each half of a surrogate pair; index keys must equal it */
    private static String asStored(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isSurrogate(s.charAt(i))) {
                return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
            }
        }
        return s;
    }
}
