package com.seon.seonsql.type;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Calendar;
import java.util.GregorianCalendar;
import java.util.Locale;

/** Text and java.sql forms of dates and times. Only {@link #wallClock} looks at the time zone of the JVM. */
final class Temporal {
    private static final long GREGORIAN_START_MILLIS = LocalDate.of(1582, 10, 16).toEpochDay() * 86_400_000L;

    private Temporal() {
    }

    /**
     * Accepts what java.sql.Timestamp.valueOf accepts, out-of-range fields such as 02-30 or hour 25 included.
     * @throws IllegalArgumentException for any other text
     */
    static LocalDateTime parseTimestamp(String text) {
        String s = text.trim();
        int space = s.indexOf(' ');
        LocalDate date = parseDate(s, Math.max(space, 0));
        int length = s.length();
        int firstColon = s.indexOf(':', space + 1);
        int secondColon = s.indexOf(':', firstColon + 1);
        if (firstColon < 0 || secondColon <= firstColon || secondColon == length - 1) {
            throw new IllegalArgumentException("Not a timestamp");
        }
        int period = s.indexOf('.', secondColon + 1);
        int nanos = 0;
        if (period >= 0) {
            nanos = parseNanos(s, period + 1);
        }
        int hour = Integer.parseInt(s, space + 1, firstColon, 10);
        int minute = Integer.parseInt(s, firstColon + 1, secondColon, 10);
        int second = Integer.parseInt(s, secondColon + 1, period < 0 ? length : period, 10);
        return date.atTime(0, 0, 0, nanos).plusSeconds(hour * 3600L + minute * 60L + second);
    }

    private static int parseNanos(String s, int from) {
        int digits = s.length() - from;
        if (digits < 1 || digits > 9 || !Character.isDigit(s.charAt(from))) {
            throw new IllegalArgumentException("Not a fraction of a second");
        }
        int nanos = Integer.parseInt(s, from, s.length(), 10);
        for (int i = digits; i < 9; i++) {
            nanos *= 10;
        }
        return nanos;
    }

    /**
     * Accepts HH:mm[:ss[.fraction]], also with one digit instead of two.
     * @throws IllegalArgumentException for any other text, hour 24 and second 60 included
     */
    static LocalTime parseTime(String s) {
        int period = s.indexOf('.');
        String[] fields = (period < 0 ? s : s.substring(0, period)).split(":", -1);
        if (fields.length != 3 && (fields.length != 2 || period >= 0)) {
            throw new IllegalArgumentException("Not a time");
        }
        int[] numbers = new int[3];
        for (int i = 0; i < fields.length; i++) {
            boolean isNumber = fields[i].length() == 1 || fields[i].length() == 2;
            if (!isNumber || !Character.isDigit(fields[i].charAt(0)) || (numbers[i] = Integer.parseInt(fields[i])) > (i == 0 ? 23 : 59)) {
                throw new IllegalArgumentException("Not a time");
            }
        }
        return LocalTime.of(numbers[0], numbers[1], numbers[2], period < 0 ? 0 : parseNanos(s, period + 1));
    }

    /**
     * Accepts what java.sql.Date.valueOf accepts.
     * @throws IllegalArgumentException for any other text
     */
    static LocalDate parseDate(String s) {
        return parseDate(s, s.length());
    }

    private static LocalDate parseDate(String s, int end) {
        int firstDash = s.indexOf('-');
        int secondDash = s.indexOf('-', firstDash + 1);
        int monthDigits = secondDash - firstDash - 1;
        int dayDigits = end - secondDash - 1;
        if (firstDash == 4 && (monthDigits == 1 || monthDigits == 2) && (dayDigits == 1 || dayDigits == 2)) {
            int year = Integer.parseInt(s, 0, firstDash, 10);
            int month = Integer.parseInt(s, firstDash + 1, secondDash, 10);
            int day = Integer.parseInt(s, secondDash + 1, end, 10);
            if (month >= 1 && month <= 12 && day >= 1 && day <= 31) {
                return LocalDate.of(year, month, 1).plusDays(day - 1);
            }
        }
        throw new IllegalArgumentException("Not a date");
    }

    static String text(LocalDate date) {
        return text(date.atStartOfDay(), 10);
    }

    /** The form of java.sql.Timestamp.toString: a fraction of 1 to 9 digits. */
    static String text(LocalDateTime at) {
        int length = 29;
        for (int rest = at.getNano(); length > 21 && rest % 10 == 0; rest /= 10) {
            length--;
        }
        return text(at, length);
    }

    private static String text(LocalDateTime at, int length) {
        int year = at.getYear();
        if (year < 0 || year > 9999) {
            // 2000 has every day a year can have
            return String.format(Locale.ROOT, year < 0 ? "%05d" : "%d", year) + text(at.withYear(2000), length).substring(4);
        }
        byte[] chars = new byte[29];
        put(chars, 0, 4, year, '-');
        put(chars, 5, 2, at.getMonthValue(), '-');
        put(chars, 8, 2, at.getDayOfMonth(), ' ');
        if (length > 10) {
            put(chars, 11, 2, at.getHour(), ':');
            put(chars, 14, 2, at.getMinute(), ':');
            put(chars, 17, 2, at.getSecond(), '.');
            int nanos = at.getNano();
            for (int i = 28; i >= 20; i--) {
                chars[i] = (byte) ('0' + nanos % 10);
                nanos /= 10;
            }
        }
        return new String(chars, 0, length, StandardCharsets.ISO_8859_1);
    }

    /** HH:mm:ss, and a fraction of 1 to 6 digits when it is not 0. */
    static String text(LocalTime time) {
        String timestamp = text(LocalDate.EPOCH.atTime(time));
        return timestamp.substring(11, time.getNano() == 0 ? 19 : timestamp.length());
    }

    private static void put(byte[] chars, int start, int digits, int n, char next) {
        chars[start + digits] = (byte) next;
        for (int i = start + digits - 1; i >= start; i--) {
            chars[i] = (byte) ('0' + n % 10);
            n /= 10;
        }
    }

    /** The date and time a java.util.Date shows in the time zone of the JVM. */
    static LocalDateTime wallClock(java.util.Date date, int nanos) {
        if (date.getTime() >= GREGORIAN_START_MILLIS) {
            return new Timestamp(date.getTime()).toLocalDateTime().withNano(nanos);
        }
        // toLocalDateTime fails on leap days of the Julian calendar and loses the era of years before 1
        GregorianCalendar calendar = new GregorianCalendar();
        calendar.setTime(date);
        int year = calendar.get(Calendar.YEAR);
        return LocalDate.of(calendar.get(Calendar.ERA) == GregorianCalendar.BC ? 1 - year : year, calendar.get(Calendar.MONTH) + 1, 1)
                .plusDays(calendar.get(Calendar.DAY_OF_MONTH) - 1)
                .atTime(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE), calendar.get(Calendar.SECOND), nanos);
    }
}
