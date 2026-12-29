package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.ColumnDefinition;
import com.seon.seonsql.type.RowCodec;
import com.seon.seonsql.type.RowReader;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static com.seon.seonsql.type.RowReader.DIGITS_HEAD;
import static com.seon.seonsql.type.RowReader.DOUBLE;
import static com.seon.seonsql.type.RowReader.FIRST_FREQUENT;
import static com.seon.seonsql.type.RowReader.INTEGER;
import static com.seon.seonsql.type.RowReader.MAX_FREQUENT;
import static com.seon.seonsql.type.RowReader.MAX_FREQUENT_BYTES;
import static com.seon.seonsql.type.RowReader.MAX_PREFIX;
import static com.seon.seonsql.type.RowReader.MICROS;
import static com.seon.seonsql.type.RowReader.MILLIS;
import static com.seon.seonsql.type.RowReader.PLAIN;
import static com.seon.seonsql.type.RowReader.SECONDS;
import static com.seon.seonsql.type.RowReader.SHARED_PREFIX;
import static com.seon.seonsql.type.RowReader.TEXT;
import static com.seon.seonsql.type.RowReader.TEXT_CODES;
import static com.seon.seonsql.type.RowReader.TIME;
import static com.seon.seonsql.type.RowReader.UUID_HEAD;

/** What the rows of one page share: a base row and frequent texts. Rows in the page hold their difference to it. */
public final class PageTemplate {
    public static final PageTemplate EMPTY = new PageTemplate(new byte[0]);

    private static final int MAX_LENGTH = 512;
    private static final int MAX_CANDIDATES = 12;
    private static final int MAX_SAMPLE = 32;

    /** Head of a row, a 4-bit kind per column, codes and contents of the base row, frequent texts by TEXT column. */
    private final byte[] bytes;
    private final byte[] kinds;
    private final long[] bases;
    private final Texts[] texts;

    private PageTemplate(byte[] bytes) {
        this.bytes = bytes;
        int end = bytes.length;
        int count = end == 0 ? 0 : RowCodec.columnCount(bytes, 0, end);
        kinds = new byte[count];
        bases = new long[count];
        texts = new Texts[count];
        if (end == 0) {
            return;
        }
        int kindsAt = RowCodec.headLength(count);
        int codesAt = kindsAt + (count + 1 >> 1);
        int numberAt = codesAt + (count + 1 >> 1);
        if (numberAt > end || bytes[0] < 0) {
            throw RowCodec.corrupt();
        }
        int at = RowCodec.contentsAt(bytes, codesAt, numberAt, end);
        for (int i = 0; i < count; i++) {
            int kind = RowCodec.code(bytes, kindsAt, i);
            int code = RowCodec.code(bytes, codesAt, i);
            byte[] prefix = new byte[0];
            if ((kind == INTEGER || kind == TIME) && code >= RowCodec.ZERO && code <= RowCodec.MAX_NUMBER) {
                int length = code - RowCodec.ZERO;
                bases[i] = RowCodec.unzigzag(RowCodec.number(bytes, numberAt, length));
                numberAt += length;
            } else if (kind == TEXT && code == RowCodec.TEXT) {
                int length = RowCodec.contentLength(bytes, at, end, code);
                if (length > MAX_PREFIX + 1) {
                    throw RowCodec.corrupt();
                }
                prefix = Arrays.copyOfRange(bytes, at + 1, at + length);
                at += length;
            } else if (kind > TEXT || code != RowCodec.NULL) {
                throw RowCodec.corrupt();
            }
            kinds[i] = (byte) kind;
            if (kind == TEXT) {
                texts[i] = new Texts(prefix);
            }
        }
        for (Texts column : texts) {
            at = column == null ? at : column.readFrequent(bytes, at);
        }
        if (at != end) {
            throw RowCodec.corrupt();
        }
    }

    /** @throws com.seon.seonsql.exception.SeonSqlException HY000 for bytes that no template has */
    public static PageTemplate read(byte[] data, int from, int length) {
        if (from < 0 || length < 0 || length > data.length - from) {
            throw RowCodec.corrupt();
        }
        return length == 0 ? EMPTY : new PageTemplate(Arrays.copyOfRange(data, from, from + length));
    }

    /** @return the bytes that read accepts, 512 at most; not a copy */
    public byte[] bytes() {
        return bytes;
    }

    /**
     * Template for a new page, always small enough for firstRow, or its overflow pointer, to fit in as well.
     * @param firstRow a row made by RowCodec.encode for these columns
     * @param previousRows inline rows as stored in the page before, which has the template previous; can be empty
     */
    public static PageTemplate create(
            byte[] firstRow,
            List<ColumnDefinition> columns,
            PageTemplate previous,
            List<byte[]> previousRows
    ) {
        int count = columns.size();
        int kindsAt = RowCodec.headLength(count);
        int codesAt = kindsAt + (count + 1 >> 1);
        int end = codesAt + (count + 1 >> 1);
        boolean isOverflow = firstRow.length > SlottedPage.MAX_INLINE_SIZE;
        int room = DiskManager.PAGE_SIZE - SlottedPage.HEADER_SIZE - SlottedPage.SLOT_SIZE
                - (isOverflow ? SlottedPage.OVERFLOW_POINTER_SIZE : firstRow.length);
        int limit = Math.min(MAX_LENGTH, room);
        if (end > limit) {
            return EMPTY;
        }
        byte[] front = new byte[end + Long.BYTES * count];
        RowCodec.putHead(front, count);
        int rowCount = RowCodec.columnCount(firstRow, 0, firstRow.length);
        int rowCodesAt = RowCodec.headLength(rowCount);
        int numberAt = rowCodesAt + (rowCount + 1 >> 1);
        int at = RowCodec.contentsAt(firstRow, rowCodesAt, numberAt, firstRow.length);
        TextStatistics[] statistics = new TextStatistics[count];
        int size = 0;
        for (int i = 0; i < count; i++) {
            int kind = switch (columns.get(i).getType()) {
                case INT, BIGINT, DECIMAL, DATE -> INTEGER;
                case TIMESTAMP -> TIME;
                case DOUBLE -> DOUBLE;
                case VARCHAR -> TEXT;
                case BOOLEAN, TIME, BINARY -> PLAIN;
            };
            RowCodec.putCode(front, kindsAt, i, kind);
            int code = i < rowCount ? RowCodec.code(firstRow, rowCodesAt, i) : RowCodec.NULL;
            byte[] prefix = new byte[0];
            if (code >= RowCodec.ZERO && code <= RowCodec.MAX_NUMBER) {
                int length = code - RowCodec.ZERO;
                if (kind == INTEGER || kind == TIME) {
                    RowCodec.putCode(front, codesAt, i, code);
                    RowCodec.putNumber(front, end, RowCodec.number(firstRow, numberAt, length));
                    end += length;
                }
                numberAt += length;
            } else if (code >= RowCodec.DECIMAL) {
                int length = RowCodec.contentLength(firstRow, at, firstRow.length, code);
                if (kind == TEXT && code == RowCodec.TEXT) {
                    int textAt = at + RowCodec.varintLength(RowCodec.varint(firstRow, at, firstRow.length));
                    prefix = Arrays.copyOfRange(firstRow, textAt, Math.min(at + length, textAt + MAX_PREFIX));
                }
                at += length;
            }
            if (kind == TEXT) {
                statistics[i] = new TextStatistics(prefix);
                size++;
            }
        }
        size += end;
        if (size > limit) {
            return EMPTY;
        }
        int step = previousRows.size() / MAX_SAMPLE + 1;
        RowReader reader = new RowReader();
        reader.template(previous.bytes, 0, previous.bytes.length);
        for (int i = 0; i < previousRows.size(); i += step) {
            byte[] row = previousRows.get(i);
            reader.row(row, 0, row.length);
            count(reader.standalone(), statistics);
        }
        List<Candidate> candidates = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            TextStatistics column = statistics[i];
            if (column == null) {
                continue;
            }
            candidates.addAll(column.selectFrequent(step));
            int prefixLength = previousRows.isEmpty() ? column.prefix.length : column.usefulPrefix();
            if (size + 1 + prefixLength > limit) {
                prefixLength = 0;
            }
            column.prefix = Arrays.copyOf(column.prefix, prefixLength);
            if (prefixLength > 0) {
                RowCodec.putCode(front, codesAt, i, RowCodec.TEXT);
                size += 1 + prefixLength;
            }
        }
        candidates.sort(Comparator.comparingInt((Candidate c) -> c.gain).reversed());
        for (Candidate c : candidates) {
            c.isChosen = size + c.cost() <= limit;
            size += c.isChosen ? c.cost() : 0;
        }
        byte[] result = Arrays.copyOf(front, size);
        for (TextStatistics column : statistics) {
            if (column != null && column.prefix.length > 0) {
                result[end++] = (byte) column.prefix.length;
                System.arraycopy(column.prefix, 0, result, end, column.prefix.length);
                end += column.prefix.length;
            }
        }
        for (TextStatistics column : statistics) {
            end = column == null ? end : column.writeFrequent(result, end);
        }
        return new PageTemplate(result);
    }

    private static void count(byte[] row, TextStatistics[] statistics) {
        int rowCount = RowCodec.columnCount(row, 0, row.length);
        int codesAt = RowCodec.headLength(rowCount);
        int at = RowCodec.contentsAt(row, codesAt, codesAt + (rowCount + 1 >> 1), row.length);
        for (int i = 0; i < Math.min(rowCount, statistics.length); i++) {
            int code = RowCodec.code(row, codesAt, i);
            if (code >= RowCodec.DECIMAL) {
                int length = RowCodec.contentLength(row, at, row.length, code);
                if (code != RowCodec.DECIMAL && statistics[i] != null) {
                    statistics[i].add(code, row, at, length);
                }
                at += length;
            }
        }
    }

    /**
     * Form of a row inside the page, never longer than the row, which itself is returned when nothing is saved.
     * @param row a row made by RowCodec.encode, for whatever columns
     * @implNote recovery relies on the size of the first insert, so any other choice of codes needs a new file format
     */
    public byte[] toPage(byte[] row) {
        int size = row.length;
        int count = RowCodec.columnCount(row, 0, size);
        int codesAt = RowCodec.headLength(count);
        int numberAt = codesAt + (count + 1 >> 1);
        int at = RowCodec.contentsAt(row, codesAt, numberAt, size);
        if (kinds.length == 0) {
            return row;
        }
        byte[] out = new byte[size + Long.BYTES];
        RowCodec.putHead(out, count);
        out[0] |= (byte) RowCodec.PAGE_FORM;
        int to = numberAt;
        boolean hasContents = false;
        for (int i = 0; i < count; i++) {
            int code = RowCodec.code(row, codesAt, i);
            int kind = kindOf(i);
            if (code == RowCodec.NULL) {
                continue;
            }
            if (code > RowCodec.MAX_NUMBER) {
                boolean isText = code >= RowCodec.TEXT;
                if (kind == TEXT ? !isText : kind == TIME || (kind == INTEGER && code != RowCodec.DECIMAL)) {
                    return row;
                }
                hasContents |= code != RowCodec.TRUE;
                if (!isText || kind != TEXT) {
                    RowCodec.putCode(out, codesAt, i, code);
                }
                continue;
            }
            int length = code - RowCodec.ZERO;
            long raw = RowCodec.number(row, numberAt, length);
            numberAt += length;
            if (kind == INTEGER || kind == TIME) {
                if (RowCodec.numberLength(raw) != length) {
                    return row;
                }
                long change = RowCodec.unzigzag(raw) - bases[i];
                raw = RowCodec.zigzag(change);
                length = RowCodec.numberLength(raw);
                code = RowCodec.ZERO + length;
                if (kind == TIME && change != 0) {
                    long seconds = RowCodec.zigzag(change / 1_000_000);
                    long millis = RowCodec.zigzag(change / 1000);
                    if (change % 1_000_000 == 0 && RowCodec.numberLength(seconds) <= 4) {
                        raw = seconds;
                        length = RowCodec.numberLength(raw);
                        code = SECONDS + length;
                    } else if (change % 1000 == 0 && RowCodec.numberLength(millis) <= 5) {
                        raw = millis;
                        length = Math.max(2, RowCodec.numberLength(raw));
                        code = MILLIS + length;
                    } else {
                        length = Math.max(4, length);
                        code = MICROS + length;
                    }
                }
            } else if (kind == TEXT) {
                return row;
            }
            RowCodec.putCode(out, codesAt, i, code);
            RowCodec.putNumber(out, to, raw);
            to += length;
            if (to >= size) {
                return row;
            }
        }
        for (int i = 0; hasContents && i < count; i++) {
            int code = RowCodec.code(row, codesAt, i);
            if (code < RowCodec.DECIMAL) {
                continue;
            }
            int length = RowCodec.contentLength(row, at, size, code);
            int from = at;
            at += length;
            Texts column = i < kinds.length ? texts[i] : null;
            if (column != null) {
                int frequent = column.indexOf(code, row, from, length);
                if (frequent >= 0) {
                    RowCodec.putCode(out, codesAt, i, FIRST_FREQUENT + frequent);
                    continue;
                }
                if (code == RowCodec.TEXT && column.prefix.length > 0) {
                    int textLength = RowCodec.varint(row, from, size);
                    int textAt = at - textLength;
                    int shared = sharedPrefix(column.prefix, row, textAt, textLength);
                    int rest = textLength - shared;
                    int packed = 1 + RowCodec.varintLength(rest) + rest;
                    if (packed < length) {
                        if (to + packed >= size) {
                            return row;
                        }
                        RowCodec.putCode(out, codesAt, i, SHARED_PREFIX);
                        out[to] = (byte) shared;
                        to = RowCodec.putVarint(out, to + 1, rest);
                        System.arraycopy(row, textAt + shared, out, to, rest);
                        to += rest;
                        continue;
                    }
                }
                RowCodec.putCode(out, codesAt, i, code - TEXT_CODES);
            }
            if (to + length >= size) {
                return row;
            }
            System.arraycopy(row, from, out, to, length);
            to += length;
        }
        if (at != size) {
            throw RowCodec.corrupt();
        }
        return to < size ? Arrays.copyOf(out, to) : row;
    }

    private static int sharedPrefix(byte[] prefix, byte[] row, int textAt, int textLength) {
        int shared = Arrays.mismatch(prefix, 0, prefix.length, row, textAt, textAt + textLength);
        return shared < 0 ? textLength : shared;
    }

    private int kindOf(int column) {
        return column < kinds.length ? kinds[column] : PLAIN;
    }

    /** The texts a TEXT column has in the template. */
    private static final class Texts {
        private final byte[] prefix;
        private byte[] codes;
        /** As in a row on its own, length included. */
        private byte[][] contents;

        private Texts(byte[] prefix) {
            this.prefix = prefix;
        }

        /** @return the position after them */
        private int readFrequent(byte[] bytes, int at) {
            int end = bytes.length;
            int count = at < end ? bytes[at++] : -1;
            if (count < 0 || count > MAX_FREQUENT) {
                throw RowCodec.corrupt();
            }
            codes = new byte[count];
            contents = new byte[count][];
            for (int i = 0; i < count; i++) {
                int head = at < end ? bytes[at++] & 0xFF : 0xFF;
                int characters = head & 63;
                int length = head < DIGITS_HEAD ? characters : head < UUID_HEAD ? characters + 1 >> 1 : 16;
                if (head > UUID_HEAD || length > MAX_FREQUENT_BYTES || length > end - at) {
                    throw RowCodec.corrupt();
                }
                int code = head < DIGITS_HEAD ? RowCodec.TEXT : head < UUID_HEAD ? RowCodec.DIGITS : RowCodec.UUID_TEXT;
                codes[i] = (byte) code;
                int own = code == RowCodec.UUID_TEXT ? 0 : 1;
                contents[i] = new byte[own + length];
                contents[i][0] = (byte) characters;
                System.arraycopy(bytes, at, contents[i], own, length);
                at += length;
            }
            return at;
        }

        private int indexOf(int code, byte[] row, int at, int length) {
            for (int i = 0; i < contents.length; i++) {
                byte[] content = contents[i];
                boolean isCandidate = content.length == length && codes[i] == code;
                if (isCandidate && Arrays.equals(content, 0, length, row, at, at + length)) {
                    return i;
                }
            }
            return -1;
        }
    }

    /** The texts of one column in the page before. */
    private static final class TextStatistics {
        private byte[] prefix;
        /** Rows by the number of bytes their text shares with the prefix. */
        private final int[] rowsByShared = new int[MAX_PREFIX + 1];
        private final List<Candidate> candidates = new ArrayList<>();
        private List<Candidate> frequent = List.of();
        private boolean isRepeating = true;

        private TextStatistics(byte[] prefix) {
            this.prefix = prefix;
        }

        private void add(int code, byte[] row, int at, int length) {
            int shared = 0;
            int textLength = 0;
            if (code == RowCodec.TEXT) {
                textLength = RowCodec.varint(row, at, row.length);
                int textAt = at + length - textLength;
                shared = sharedPrefix(prefix, row, textAt, textLength);
                rowsByShared[shared]++;
            }
            if (length > MAX_FREQUENT_BYTES + 1 || !isRepeating) {
                return;
            }
            int rows = 0;
            for (Candidate c : candidates) {
                rows += c.rows;
                // the last byte first, because numbered texts differ there
                if (c.content.length == length && c.content[length - 1] == row[at + length - 1] && c.code == code
                        && Arrays.equals(c.content, 0, length, row, at, at + length)) {
                    c.rows++;
                    return;
                }
            }
            if (candidates.size() < MAX_CANDIDATES) {
                int rest = textLength - shared;
                int packed = code == RowCodec.TEXT ? 1 + RowCodec.varintLength(rest) + rest : length;
                byte[] content = Arrays.copyOfRange(row, at, at + length);
                candidates.add(new Candidate(code, content, shared, Math.min(length, packed)));
            } else {
                isRepeating = rows > MAX_CANDIDATES;
            }
        }

        /** @param step rows of the page before for each row counted */
        private List<Candidate> selectFrequent(int step) {
            candidates.forEach(c -> c.gain = c.rows == 1 ? 0 : c.rows * step * c.size - c.cost());
            frequent = candidates.stream().filter(c -> c.gain > 0)
                    .sorted(Comparator.comparingInt((Candidate c) -> c.gain).reversed()).limit(MAX_FREQUENT).toList();
            return frequent;
        }

        /** @return the longest part of the prefix that at least two rows without a frequent text begin with */
        private int usefulPrefix() {
            for (Candidate c : frequent) {
                rowsByShared[c.shared] -= c.code == RowCodec.TEXT ? c.rows : 0;
            }
            int rows = 0;
            int length = MAX_PREFIX;
            while (length > 0 && (rows += rowsByShared[length]) < 2) {
                length--;
            }
            return length < 2 ? 0 : length;
        }

        private int writeFrequent(byte[] out, int at) {
            int countAt = at++;
            for (Candidate c : frequent) {
                if (c.isChosen) {
                    out[countAt]++;
                    boolean isUuid = c.code == RowCodec.UUID_TEXT;
                    int own = isUuid ? 0 : 1;
                    int form = c.code == RowCodec.DIGITS ? DIGITS_HEAD : 0;
                    out[at++] = (byte) (isUuid ? UUID_HEAD : c.content[0] | form);
                    System.arraycopy(c.content, own, out, at, c.content.length - own);
                    at += c.content.length - own;
                }
            }
            return at;
        }
    }

    private static final class Candidate {
        private final int code;
        private final byte[] content;
        private final int shared;
        /** Bytes in a page without it. */
        private final int size;
        private int rows = 1;
        private int gain;
        private boolean isChosen;

        private Candidate(int code, byte[] content, int shared, int size) {
            this.code = code;
            this.content = content;
            this.shared = shared;
            this.size = size;
        }

        private int cost() {
            return code == RowCodec.UUID_TEXT ? content.length + 1 : content.length;
        }
    }
}
