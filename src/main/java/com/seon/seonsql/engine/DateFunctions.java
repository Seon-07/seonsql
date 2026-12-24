package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Locale;

/** The PostgreSQL DATE_TRUNC units and TO_CHAR patterns that name calendar periods; anything else is 0A000. */
final class DateFunctions {
    private DateFunctions() {
    }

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
