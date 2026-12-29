package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.Value;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.time.temporal.WeekFields;
import java.util.Locale;

/** Calculations with calendar fields; they mean the same as in H2. */
final class DateFunctions {
    /** What EXTRACT reads; DATEADD and DATEDIFF take those up to NANOSECOND. */
    enum Part {
        YEAR, QUARTER, MONTH, WEEK, ISO_WEEK, DAY,
        HOUR, MINUTE, SECOND, MILLISECOND, MICROSECOND, NANOSECOND,
        DAY_OF_WEEK, ISO_DAY_OF_WEEK, DAY_OF_YEAR, ISO_YEAR, EPOCH;

        /** @return true for a unit shorter than a day */
        boolean isTime() {
            return compareTo(HOUR) >= 0 && compareTo(NANOSECOND) <= 0;
        }

        /** @return the calendar that numbers weeks and their days: of the default locale, or of ISO 8601 */
        WeekFields weeks() {
            return this == WEEK || this == DAY_OF_WEEK ? WeekFields.of(Locale.getDefault()) : WeekFields.ISO;
        }
    }

    private DateFunctions() {
    }

    /** @throws SeonSqlException 0A000 for another name */
    static Part part(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        try {
            return switch (upper) {
                case "DAY_OF_MONTH" -> Part.DAY;
                case "ISO_WEEK_YEAR" -> Part.ISO_YEAR;
                default -> Part.valueOf(upper);
            };
        } catch (IllegalArgumentException e) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Unknown date field: " + name, e);
        }
    }

    /** @return an INT, or for EPOCH the seconds since 1970 as a DECIMAL */
    static Value extract(Part part, WeekFields weeks, LocalDateTime at) {
        if (part == Part.EPOCH) {
            BigDecimal seconds = BigDecimal.valueOf(at.toEpochSecond(ZoneOffset.UTC));
            return Value.ofDecimal(at.getNano() == 0 ? seconds
                    : seconds.add(BigDecimal.valueOf(at.getNano(), 9).stripTrailingZeros()));
        }
        return Value.ofInt(switch (part) {
            case YEAR -> at.getYear();
            case QUARTER -> (at.getMonthValue() + 2) / 3;
            case MONTH -> at.getMonthValue();
            case WEEK, ISO_WEEK -> at.get(weeks.weekOfWeekBasedYear());
            case DAY -> at.getDayOfMonth();
            case HOUR -> at.getHour();
            case MINUTE -> at.getMinute();
            case SECOND -> at.getSecond();
            case MILLISECOND -> at.getNano() / 1_000_000;
            case MICROSECOND -> at.getNano() / 1_000;
            case NANOSECOND -> at.getNano();
            case DAY_OF_WEEK, ISO_DAY_OF_WEEK -> at.get(weeks.dayOfWeek());
            case DAY_OF_YEAR -> at.getDayOfYear();
            case ISO_YEAR -> at.get(weeks.weekBasedYear());
            case EPOCH -> throw new IllegalArgumentException("Not an INT: " + part);
        });
    }

    /** @throws SeonSqlException 22003 when the result is out of range */
    static LocalDateTime add(Part part, long n, LocalDateTime at) {
        try {
            return switch (part) {
                case YEAR -> at.plusYears(n);
                case QUARTER -> at.plusMonths(Math.multiplyExact(n, 3L));
                case MONTH -> at.plusMonths(n);
                case WEEK, ISO_WEEK -> at.plusWeeks(n);
                case DAY -> at.plusDays(n);
                case HOUR -> at.plusHours(n);
                case MINUTE -> at.plusMinutes(n);
                case SECOND -> at.plusSeconds(n);
                case MILLISECOND -> at.plus(n, ChronoUnit.MILLIS);
                case MICROSECOND -> at.plus(n, ChronoUnit.MICROS);
                case NANOSECOND -> at.plusNanos(n);
                default -> throw notAUnit(part);
            };
        } catch (DateTimeException | ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "TIMESTAMP out of range", e);
        }
    }

    /** @return how often a new unit starts between a and b, so 23:59 to 00:01 is one DAY; negative when b is earlier */
    static long difference(Part part, WeekFields weeks, LocalDateTime a, LocalDateTime b) {
        int nanos = switch (part) {
            case MILLISECOND -> 1_000_000;
            case MICROSECOND -> 1_000;
            case NANOSECOND -> 1;
            default -> 0;
        };
        if (nanos == 0) {
            return unitsSince1970(part, weeks, b) - unitsSince1970(part, weeks, a);
        }
        long seconds = unitsSince1970(Part.SECOND, weeks, b) - unitsSince1970(Part.SECOND, weeks, a);
        try {
            return Math.addExact(Math.multiplyExact(seconds, 1_000_000_000L / nanos), (long) b.getNano() / nanos - a.getNano() / nanos);
        } catch (ArithmeticException e) {
            throw new SeonSqlException(SqlState.NUMERIC_OUT_OF_RANGE, "BIGINT out of range", e);
        }
    }

    private static long unitsSince1970(Part part, WeekFields weeks, LocalDateTime at) {
        return switch (part) {
            case YEAR -> at.getYear();
            case QUARTER -> Math.floorDiv(at.getLong(ChronoField.PROLEPTIC_MONTH), 3L);
            case MONTH -> at.getLong(ChronoField.PROLEPTIC_MONTH);
            // 1970-01-01 is a Thursday, day 4
            case WEEK, ISO_WEEK -> Math.floorDiv(at.toLocalDate().toEpochDay() + 4 - weeks.getFirstDayOfWeek().getValue(), 7L);
            case DAY -> at.toLocalDate().toEpochDay();
            case HOUR -> Math.floorDiv(at.toEpochSecond(ZoneOffset.UTC), 3600L);
            case MINUTE -> Math.floorDiv(at.toEpochSecond(ZoneOffset.UTC), 60L);
            case SECOND -> at.toEpochSecond(ZoneOffset.UTC);
            default -> throw notAUnit(part);
        };
    }

    private static SeonSqlException notAUnit(Part part) {
        return new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "Not a unit to count in: " + part);
    }

    /** @param unit one of the PostgreSQL units that name calendar periods; anything else is 0A000 */
    static LocalDateTime truncate(String unit, LocalDateTime value) {
        LocalDate day = value.toLocalDate();
        LocalDate start = switch (unit.toLowerCase(Locale.ROOT)) {
            case "day" -> day;
            case "month" -> day.withDayOfMonth(1);
            case "quarter" -> LocalDate.of(day.getYear(), day.getMonth().firstMonthOfQuarter(), 1);
            case "year" -> day.withDayOfYear(1);
            default -> throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                    "DATE_TRUNC supports day, month, quarter and year, not '" + unit + "'");
        };
        return start.atStartOfDay();
    }

    /** @param pattern YYYY, MM, DD and Q in any case, "quoted text", and characters that are not letters as they are */
    static String format(LocalDateTime value, String pattern) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < pattern.length()) {
            char c = pattern.charAt(i);
            int closingQuote = c == '"' ? pattern.indexOf('"', i + 1) : -1;
            if (closingQuote > 0 && pattern.indexOf('\\') < 0) {
                out.append(pattern, i + 1, closingQuote);
                i = closingQuote + 1;
            } else if (pattern.regionMatches(true, i, "YYYY", 0, 4)) {
                out.append(String.format(Locale.ROOT, "%04d", value.getYear()));
                i += 4;
            } else if (pattern.regionMatches(true, i, "MM", 0, 2)) {
                out.append(String.format(Locale.ROOT, "%02d", value.getMonthValue()));
                i += 2;
            } else if (pattern.regionMatches(true, i, "DD", 0, 2)) {
                out.append(String.format(Locale.ROOT, "%02d", value.getDayOfMonth()));
                i += 2;
            } else if (c == 'Q' || c == 'q') {
                out.append((value.getMonthValue() + 2) / 3);
                i++;
            } else if (Character.isLetter(c) || c == '"' || c == '\\') {
                throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE,
                        "TO_CHAR supports YYYY, MM, DD, Q and \"quoted text\", not '" + pattern + "'");
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }
}
