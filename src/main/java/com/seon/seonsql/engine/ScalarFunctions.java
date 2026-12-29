package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.sql.ast.Expr;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.WeekFields;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.function.LongBinaryOperator;

/**
 * The scalar functions by name: number of arguments, type of the result and body.
 * @implNote a switch and no table, so that only the functions a program calls cost anything
 */
final class ScalarFunctions {
    /** Characters that LPAD, RPAD, REPEAT, SPACE and REPLACE may return. */
    private static final int MAX_LENGTH = 1 << 24;
    private static final int MANY = Integer.MAX_VALUE;
    private static final int EVERY = -1;

    /**
     * @param type of the result, or null when it follows from argument typedBy or from EVERY argument
     * @param isStrict the result is NULL as soon as one argument is, without asking body
     * @param body null for COALESCE, whose arguments ExprEvaluator evaluates only up to the first value
     */
    private record Definition(int least, int most, DataType type, int typedBy, boolean isStrict, Function<Value[], Value> body) {
    }

    private ScalarFunctions() {
    }

    /**
     * @return call with its body looked up, to be evaluated on any number of rows
     * @throws SeonSqlException 0A000 for an unknown function, 42000 for a wrong number of arguments
     */
    static Expr.BoundCall bind(Expr.FunctionCall call) {
        Definition found = define(call);
        return new Expr.BoundCall(call, found.isStrict(), found.body());
    }

    /**
     * @param commonType gives the type that values of all the expressions fit in
     * @throws SeonSqlException as bind
     */
    static DataType typeOf(Expr.FunctionCall call, Function<List<Expr>, DataType> commonType) {
        Definition found = define(call);
        if (found.type() != null) {
            return found.type();
        }
        DataType type = commonType.apply(found.typedBy() == EVERY ? call.args() : List.of(call.args().get(found.typedBy())));
        return switch (call.name()) {
            case "TRUNC", "TRUNCATE" -> type == DataType.DATE ? DataType.TIMESTAMP : type;
            case "DATEADD", "TIMESTAMPADD" ->
                    type == DataType.TIME || type == DataType.DATE && !part(call).isTime() ? type : DataType.TIMESTAMP;
            default -> type;
        };
    }

    /** @return the wider type of a and b: numbers and dates widen among themselves, any other mix is VARCHAR */
    static DataType commonType(DataType a, DataType b) {
        if (a == b) {
            return a;
        }
        if (a.isNumeric() && b.isNumeric()) {
            return a == DataType.DOUBLE || b == DataType.DOUBLE ? DataType.DOUBLE
                    : a == DataType.DECIMAL || b == DataType.DECIMAL ? DataType.DECIMAL : DataType.BIGINT;
        }
        boolean isTemporal = (a == DataType.DATE && b == DataType.TIMESTAMP) || (a == DataType.TIMESTAMP && b == DataType.DATE);
        return isTemporal ? DataType.TIMESTAMP : DataType.VARCHAR;
    }

    private static Definition define(Expr.FunctionCall call) {
        Definition found = switch (call.name()) {
            case "COALESCE" -> new Definition(1, MANY, null, EVERY, false, null);
            case "NULLIF" -> new Definition(2, 2, null, 0, false,
                    a -> !a[0].isNull() && !a[1].isNull() && a[0].compareTo(a[1]) == 0 ? Value.NULL : a[0]);
            case "GREATEST" -> typedBy(EVERY, 1, MANY, a -> extreme(a, true));
            case "LEAST" -> typedBy(EVERY, 1, MANY, a -> extreme(a, false));
            case "VERSION" -> text(0, 0, a -> "SeonSQL 2.0.0");

            case "LOWER" -> text(1, 1, a -> a[0].asString().toLowerCase());
            case "UPPER" -> text(1, 1, a -> a[0].asString().toUpperCase());
            case "TRIM" -> text(1, 2, a -> a.length == 1 ? a[0].asString().trim() : strip(a, true, true));
            case "LTRIM" -> text(1, 2, a -> strip(a, true, false));
            case "RTRIM" -> text(1, 2, a -> strip(a, false, true));
            case "CONCAT" -> new Definition(1, MANY, DataType.VARCHAR, 0, false, a -> join("", a, 0));
            case "CONCAT_WS" -> new Definition(2, MANY, DataType.VARCHAR, 0, false,
                    a -> join(a[0].isNull() ? "" : a[0].asString(), a, 1));
            case "SUBSTRING", "SUBSTR" -> text(2, 3, ScalarFunctions::substring);
            case "LEFT" -> text(2, 2, a -> a[0].asString().substring(0, clip(a[1].asInt(), a[0])));
            case "RIGHT" -> text(2, 2, a -> a[0].asString().substring(clip((long) length(a[0]) - Math.max(0, a[1].asInt()), a[0])));
            case "LPAD" -> text(2, 3, a -> padding(a) + a[0].asString().substring(0, clip(a[1].asInt(), a[0])));
            case "RPAD" -> text(2, 3, a -> a[0].asString().substring(0, clip(a[1].asInt(), a[0])) + padding(a));
            case "REPEAT" -> text(2, 2, a -> repeat(a[0].asString(), a[1].asInt()));
            case "SPACE" -> text(1, 1, a -> repeat(" ", a[0].asInt()));
            case "REPLACE" -> text(2, 3, a -> length(a[1]) == 0 ? a[0].asString()
                    : replace(a[0].asString(), a[1].asString(), a.length < 3 ? "" : a[2].asString()));
            case "INSERT" -> new Definition(4, 4, DataType.VARCHAR, 0, false, ScalarFunctions::insert);
            case "OVERLAY" -> text(3, 4, a -> {
                long start = a[2].asInt() - 1L;
                int kept = clip(start, a[0]);
                int next = clip(start + (a.length < 4 ? length(a[1]) : a[3].asInt()), a[0]);
                return a[0].asString().substring(0, kept) + a[1].asString() + a[0].asString().substring(Math.max(kept, next));
            });
            case "CHAR", "CHR" -> text(1, 1, a -> String.valueOf((char) a[0].asInt()));
            case "ASCII" -> strict(1, 1, DataType.INT, a -> length(a[0]) == 0 ? Value.NULL : Value.ofInt(a[0].asString().charAt(0)));
            case "LENGTH", "CHAR_LENGTH", "CHARACTER_LENGTH" -> strict(1, 1, DataType.INT,
                    a -> Value.ofInt(a[0].getType() == DataType.BINARY ? a[0].asBytes().length : length(a[0])));
            case "OCTET_LENGTH" -> strict(1, 1, DataType.BIGINT, a -> Value.ofBigInt(byteLength(a[0])));
            case "BIT_LENGTH" -> strict(1, 1, DataType.BIGINT, a -> Value.ofBigInt(8 * byteLength(a[0])));
            case "LOCATE" -> strict(2, 3, DataType.INT, a -> {
                int start = a.length < 3 ? 1 : a[2].asInt();
                // a negative start counts from the end and searches backwards
                return Value.ofInt(1 + (start < 0 ? a[1].asString().lastIndexOf(a[0].asString(), length(a[1]) + start)
                        : a[1].asString().indexOf(a[0].asString(), start - 1)));
            });

            case "ABS" -> typedBy(0, 1, 1, a -> switch (a[0].getType()) {
                case INT, BIGINT -> Value.negate(a[0]).compareTo(a[0]) > 0 ? Value.negate(a[0]) : a[0];
                case DOUBLE -> Value.ofDouble(Math.abs(a[0].asDouble()));
                case DECIMAL -> Value.ofDecimal(a[0].asBigDecimal().abs());
                default -> throw notNumeric("ABS", a[0]);
            });
            case "ROUND" -> typedBy(0, 1, 2, a -> round(a, RoundingMode.HALF_UP));
            case "FLOOR" -> typedBy(0, 1, 1, a -> round(a, RoundingMode.FLOOR));
            case "CEILING", "CEIL" -> typedBy(0, 1, 1, a -> round(a, RoundingMode.CEILING));
            case "TRUNC", "TRUNCATE" -> typedBy(0, 1, 2, a -> a[0].getType().isNumeric() ? round(a, RoundingMode.DOWN)
                    : Value.ofTimestamp(dateTime(a[0]).toLocalDate().atStartOfDay()));
            case "SIGN" -> strict(1, 1, DataType.INT, a -> Value.ofInt(Integer.signum(a[0].compareTo(Value.ofInt(0)))));
            case "MOD" -> typedBy(1, 2, 2, a -> Value.coerce(Value.modulo(a[0], a[1]), a[1].getType()));
            case "BITAND" -> bits((x, y) -> x & y);
            case "BITOR" -> bits((x, y) -> x | y);
            case "BITXOR" -> bits((x, y) -> x ^ y);
            case "PI" -> strict(0, 0, DataType.DOUBLE, a -> Value.ofDouble(Math.PI));
            case "SQRT" -> math(Math::sqrt);
            case "EXP" -> math(Math::exp);
            case "LN" -> math(x -> Math.log(within(x > 0, "LN", x)));
            case "LOG10" -> math(x -> Math.log10(within(x > 0, "LOG10", x)));
            case "SIN" -> math(Math::sin);
            case "COS" -> math(Math::cos);
            case "TAN" -> math(Math::tan);
            case "COT" -> math(x -> {
                double tangent = Math.tan(x);
                if (tangent == 0) {
                    throw new SeonSqlException(SqlState.DIVISION_BY_ZERO, "Division by zero");
                }
                return 1 / tangent;
            });
            case "ASIN" -> math(x -> Math.asin(within(Math.abs(x) <= 1, "ASIN", x)));
            case "ACOS" -> math(x -> Math.acos(within(Math.abs(x) <= 1, "ACOS", x)));
            case "ATAN" -> math(Math::atan);
            case "SINH" -> math(Math::sinh);
            case "COSH" -> math(Math::cosh);
            case "TANH" -> math(Math::tanh);
            case "DEGREES" -> math(Math::toDegrees);
            case "RADIANS" -> math(Math::toRadians);
            case "ATAN2" -> strict(2, 2, DataType.DOUBLE, a -> Value.ofDouble(Math.atan2(a[0].asDouble(), a[1].asDouble())));
            case "POWER" -> strict(2, 2, DataType.DOUBLE, a -> Value.ofDouble(Math.pow(a[0].asDouble(), a[1].asDouble())));
            case "LOG" -> strict(1, 2, DataType.DOUBLE, a -> {
                double x = a[a.length - 1].asDouble();
                double natural = Math.log(within(x > 0, "LOG", x));
                double base = a.length < 2 ? Math.E : a[0].asDouble();
                within(base > 0 && base != 1, "LOG with base", base);
                return Value.ofDouble(base == Math.E ? natural : base == 10 ? Math.log10(x) : natural / Math.log(base));
            });

            case "CURRENT_TIMESTAMP", "NOW", "LOCALTIMESTAMP" ->
                    strict(0, 1, DataType.TIMESTAMP, a -> Value.ofTimestamp(LocalDateTime.now()));
            case "CURRENT_DATE" -> strict(0, 0, DataType.DATE, a -> Value.ofDate(LocalDate.now()));
            case "CURRENT_TIME", "LOCALTIME", "CURTIME" -> strict(0, 1, DataType.TIME, a -> Value.ofTime(LocalTime.now())
                    .roundedTime(a.length == 0 ? 0 : Math.max(0, Math.min(a[0].asInt(), 6))));
            case "EXTRACT" -> extract(part(call), 2);
            case "YEAR", "QUARTER", "MONTH", "WEEK", "ISO_WEEK", "DAY", "DAY_OF_MONTH", "HOUR", "MINUTE", "SECOND",
                 "DAY_OF_WEEK", "ISO_DAY_OF_WEEK", "DAY_OF_YEAR", "ISO_YEAR" -> extract(DateFunctions.part(call.name()), 1);
            case "DATEADD", "TIMESTAMPADD" -> {
                DateFunctions.Part part = part(call);
                yield new Definition(3, 3, null, 2, true, a -> {
                    LocalDateTime moved = DateFunctions.add(part, a[1].asLong(), moment(a[2]));
                    if (a[2].getType() == DataType.TIME) {
                        if (!part.isTime()) {
                            throw new SeonSqlException(SqlState.INVALID_ARGUMENT, "Cannot add a " + part + " to a TIME");
                        }
                        return Value.ofTime(moved.toLocalTime());
                    }
                    return a[2].getType() == DataType.DATE && !part.isTime() ? Value.ofDate(moved.toLocalDate()) : Value.ofTimestamp(moved);
                });
            }
            case "DATEDIFF", "TIMESTAMPDIFF" -> {
                DateFunctions.Part part = part(call);
                WeekFields weeks = part.weeks();
                yield strict(3, 3, DataType.BIGINT,
                        a -> Value.ofBigInt(DateFunctions.difference(part, weeks, moment(a[1]), moment(a[2]))));
            }
            case "FORMATDATETIME" -> text(2, 2, new DateFormat());
            case "TO_CHAR" -> text(2, 2, a -> DateFunctions.format(dateTime(a[0]), a[1].asString()));
            case "DATE_TRUNC" -> strict(2, 2, DataType.TIMESTAMP,
                    a -> Value.ofTimestamp(DateFunctions.truncate(a[0].asString(), dateTime(a[1]))));
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown function: " + call.name());
        };
        int count = call.args().size();
        if (call.star() || count < found.least() || count > found.most()) {
            String expected = found.least() == found.most() ? "" + found.least()
                    : found.most() == MANY ? found.least() + " or more" : found.least() + " to " + found.most();
            throw new SeonSqlException(SqlState.SYNTAX_ERROR,
                    call.name() + " takes " + expected + " arguments, not " + (call.star() ? "*" : count));
        }
        return found;
    }

    private static Definition strict(int least, int most, DataType type, Function<Value[], Value> body) {
        return new Definition(least, most, type, 0, true, body);
    }

    private static Definition text(int least, int most, Function<Value[], String> body) {
        return strict(least, most, DataType.VARCHAR, a -> Value.ofVarchar(body.apply(a)));
    }

    private static Definition typedBy(int argument, int least, int most, Function<Value[], Value> body) {
        return new Definition(least, most, null, argument, true, body);
    }

    private static Definition math(DoubleUnaryOperator f) {
        return strict(1, 1, DataType.DOUBLE, a -> Value.ofDouble(f.applyAsDouble(a[0].asDouble())));
    }

    private static Definition bits(LongBinaryOperator f) {
        return typedBy(EVERY, 2, 2, a -> {
            for (Value v : a) {
                if (v.getType() != DataType.INT && v.getType() != DataType.BIGINT) {
                    throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Bit functions need INT or BIGINT, not " + v.getType());
                }
            }
            long result = f.applyAsLong(a[0].asLong(), a[1].asLong());
            return a[0].getType() == a[1].getType() && a[0].getType() == DataType.INT ? Value.ofInt((int) result) : Value.ofBigInt(result);
        });
    }

    private static Definition extract(DateFunctions.Part part, int arguments) {
        WeekFields weeks = part.weeks();
        return strict(arguments, arguments, part == DateFunctions.Part.EPOCH ? DataType.DECIMAL : DataType.INT,
                a -> DateFunctions.extract(part, weeks, moment(a[a.length - 1])));
    }

    /** @return the date field that the parser puts in front of the arguments as text */
    private static DateFunctions.Part part(Expr.FunctionCall call) {
        if (call.args().isEmpty() || !(call.args().get(0) instanceof Expr.Literal field) || field.value().isNull()) {
            throw new SeonSqlException(SqlState.SYNTAX_ERROR, call.name() + " needs the name of a date field first");
        }
        return DateFunctions.part(field.value().asString());
    }

    /** @return a TIME on 1970-01-01, where H2 counts from too, or what dateTime gives */
    private static LocalDateTime moment(Value v) {
        return v.getType() == DataType.TIME ? LocalDate.EPOCH.atTime(v.asLocalTime()) : dateTime(v);
    }

    private static LocalDateTime dateTime(Value v) {
        if (v.getType().isNumeric() || v.getType() == DataType.BOOLEAN) {
            throw new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, "Expected a date or timestamp, not " + v.getType());
        }
        return v.asLocalDateTime();
    }

    private static SeonSqlException notNumeric(String name, Value v) {
        return new SeonSqlException(SqlState.DATA_TYPE_MISMATCH, name + " requires numeric argument, not " + v.getType());
    }

    private static double within(boolean isInside, String name, double x) {
        if (!isInside) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, name + " is not defined for " + x);
        }
        return x;
    }

    /** @param a the number and, if there is a second one, the decimal places to keep, negative ones left of the point */
    private static Value round(Value[] a, RoundingMode mode) {
        Value v = a[0];
        int places = a.length < 2 ? 0 : a[1].asInt();
        int most = 2 * Value.MAX_DECIMAL_EXPONENT;
        if (places < -most || places > most) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "Decimal places outside of -" + most + " to " + most + ": " + places);
        }
        return switch (v.getType()) {
            case INT, BIGINT -> places >= 0 ? v : Value.coerce(Value.ofDecimal(round(v.asBigDecimal(), places, mode)), v.getType());
            case DECIMAL -> Value.ofDecimal(round(v.asBigDecimal(), places, mode));
            case DOUBLE -> Double.isFinite(v.asDouble())
                    ? Value.ofDouble(round(BigDecimal.valueOf(v.asDouble()), places, mode).doubleValue()) : v;
            default -> throw notNumeric("Rounding", v);
        };
    }

    private static BigDecimal round(BigDecimal d, int places, RoundingMode mode) {
        return places >= d.scale() ? d : places < 0 ? d.setScale(places, mode).setScale(0) : d.setScale(places, mode);
    }

    private static Value extreme(Value[] a, boolean isGreatest) {
        Value best = a[0];
        DataType type = best.getType();
        for (int i = 1; i < a.length; i++) {
            type = commonType(type, a[i].getType());
            int order = a[i].compareTo(best);
            best = isGreatest ? order > 0 ? a[i] : best : order < 0 ? a[i] : best;
        }
        return best.getType() == type ? best : Value.coerce(best, type);
    }

    private static int length(Value v) {
        return v.asString().length();
    }

    private static long byteLength(Value v) {
        return v.getType() == DataType.BINARY ? v.asBytes().length : v.asString().getBytes(StandardCharsets.UTF_8).length;
    }

    /** @return the nearest number to n that is a position in the text of v */
    private static int clip(long n, Value v) {
        return (int) Math.max(0, Math.min(n, length(v)));
    }

    /** @throws SeonSqlException 54000 before a text that is too long takes any memory */
    private static String repeat(String s, int times) {
        if ((long) s.length() * times > MAX_LENGTH) {
            throw tooLong();
        }
        return s.repeat(Math.max(0, times));
    }

    /** @param from not empty */
    private static String replace(String s, String from, String to) {
        int growth = to.length() - from.length();
        // counts the places only when the result could be too long
        if (growth > 0 && s.length() + (long) (s.length() / from.length()) * growth > MAX_LENGTH) {
            long length = s.length();
            for (int at = s.indexOf(from); at >= 0; at = s.indexOf(from, at + from.length())) {
                length += growth;
                if (length > MAX_LENGTH) {
                    throw tooLong();
                }
            }
        }
        return s.replace(from, to);
    }

    private static SeonSqlException tooLong() {
        return new SeonSqlException(SqlState.PROGRAM_LIMIT_EXCEEDED, "Text longer than " + MAX_LENGTH + " characters");
    }

    /** @return what LPAD and RPAD add; like H2 they only use the first character of the third argument */
    private static String padding(Value[] a) {
        String fill = a.length < 3 || length(a[2]) == 0 ? " " : a[2].asString().substring(0, 1);
        return repeat(fill, (int) Math.max(0, (long) a[1].asInt() - length(a[0])));
    }

    /** Removes every character of a[1], or spaces without it, from the chosen ends of a[0]. */
    private static String strip(Value[] a, boolean isLeading, boolean isTrailing) {
        String s = a[0].asString();
        String removed = a.length < 2 ? " " : a[1].asString();
        int start = 0;
        int end = s.length();
        while (isLeading && start < end && removed.indexOf(s.charAt(start)) >= 0) {
            start++;
        }
        while (isTrailing && start < end && removed.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return s.substring(start, end);
    }

    private static Value join(String separator, Value[] a, int from) {
        StringBuilder sb = new StringBuilder();
        boolean isFirst = true;
        for (int i = from; i < a.length; i++) {
            if (!a[i].isNull()) {
                sb.append(isFirst ? "" : separator).append(a[i].asString());
                isFirst = false;
            }
        }
        return Value.ofVarchar(sb.toString());
    }

    private static String substring(Value[] a) {
        String s = a[0].asString();
        // standard window [start, start + len) clipped to [1, n]
        long start = a[1].asLong();
        long end = s.length() + 1L;
        if (a.length >= 3) {
            long len = a[2].asLong();
            if (len < 0) {
                throw new SeonSqlException(SqlState.SUBSTRING_ERROR, "Negative substring length: " + len);
            }
            end = Math.min(end, start > 0 && len > Long.MAX_VALUE - start ? Long.MAX_VALUE : start + len);
        }
        long from = Math.max(start, 1L);
        return end <= from ? "" : s.substring((int) (from - 1), (int) (end - 1));
    }

    /** INSERT(x, start, length, r) of H2: a start outside of x, a length below 1 and an empty r leave x as it is. */
    private static Value insert(Value[] a) {
        if (a[1].isNull() || a[2].isNull() || a[3].isNull()) {
            return a[0];
        }
        if (a[0].isNull()) {
            return a[3];
        }
        String s = a[0].asString();
        int start = a[1].asInt();
        int removed = a[2].asInt();
        if (start < 1 || start > s.length() + 1 || removed < 1 || length(a[3]) == 0) {
            return a[0];
        }
        return Value.ofVarchar(s.substring(0, start - 1) + a[3].asString() + s.substring(clip(start - 1L + removed, a[0])));
    }

    /** Keeps the formatter of the last pattern, since nearly every statement has only one. */
    private static final class DateFormat implements Function<Value[], String> {
        private String pattern;
        private DateTimeFormatter formatter;

        @Override
        public String apply(Value[] a) {
            try {
                if (!a[1].asString().equals(pattern)) {
                    formatter = DateTimeFormatter.ofPattern(a[1].asString(), Locale.getDefault());
                    pattern = a[1].asString();
                }
                return formatter.format(a[0].getType() == DataType.TIME ? a[0].asLocalTime() : dateTime(a[0]));
            } catch (IllegalArgumentException | DateTimeException e) {
                throw new SeonSqlException(SqlState.INVALID_ARGUMENT, "Cannot format a date as '" + a[1].asString() + "'", e);
            }
        }
    }
}
