package com.seon.seonsql.storage;

import java.util.Arrays;
import java.util.concurrent.locks.StampedLock;

/**
 * Smallest and largest number of a column in each page of a table, only in memory and only for columns that conditions compare.
 * @implNote a reader opens a box under the lock of the page and fills it later; a writer removes it under that lock before it
 * writes a slot, so a filled box covers all rows of the page that a snapshot taken before the look can see
 */
public final class PageBounds {
    public enum Answer {
        /** No box is filled; whoever reads the page may open one. */
        UNKNOWN,
        MAY_MATCH,
        EXCLUDED
    }

    /** Pages of one table are mostly neighbors, but tables that grow by turns leave gaps in each chunk. */
    private static final int BITS = 3;
    private static final int PAGES = 1 << BITS;
    /** A column stays when a condition skips this share of the pages, or a search for one value would. */
    private static final double MIN_SKIPPED = 0.1;

    /** The high of a box without numbers, whose low is one of the next three or else the ticket of its reader, 0 or more. */
    private static final long NO_NUMBERS = Long.MIN_VALUE;
    private static final long ABSENT = -1;
    private static final long UNBOUNDED = -2;
    private static final long ALL_NULL = Long.MAX_VALUE;

    private final StampedLock lock = new StampedLock();
    private volatile Column[] columns = {};
    private long nextTicket;

    /** @return null for a column that was dropped, until the table has twice the pages */
    public Column of(int number, int pageCount) {
        Column known = find(number);
        if (known == null || (known.boxes == null && pageCount >= 2L * known.pageCount)) {
            long stamp = lock.writeLock();
            try {
                // only one that is dropped may be replaced: writers would no longer reach the boxes of the other
                if (find(number) == known) {
                    Column added = new Column(number, pageCount);
                    Column[] all = known == null ? Arrays.copyOf(columns, columns.length + 1) : columns.clone();
                    all[known == null ? columns.length : Arrays.asList(columns).indexOf(known)] = added;
                    columns = all;
                }
                known = find(number);
            } finally {
                lock.unlockWrite(stamp);
            }
        }
        return known == null || known.boxes == null ? null : known;
    }

    private Column find(int number) {
        for (Column column : columns) {
            if (column.number == number) {
                return column;
            }
        }
        return null;
    }

    /** Must run under the lock of the page before a slot of it is written. */
    void forget(int pageId) {
        for (Column column : columns) {
            long stamp = lock.tryOptimisticRead();
            if (column.isAbsent(pageId) && lock.validate(stamp)) {
                continue;
            }
            stamp = lock.writeLock();
            try {
                if (!column.isAbsent(pageId)) {
                    column.put(pageId, ABSENT, NO_NUMBERS);
                }
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }

    /** Forgets all pages and columns, whose numbers may name other columns from now on. */
    void clear() {
        long stamp = lock.writeLock();
        try {
            for (Column column : columns) {
                column.boxes = null;
            }
            columns = new Column[0];
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    public final class Column {
        private final int number;
        /** Of the table when this began. */
        private final int pageCount;
        /** Which pages each of boxes is for, ascending: their number without its last bits. */
        private int[] numbers = {};
        /** Low and high of each page; null once dropped, which nothing changes any more. */
        private long[][] boxes = {};
        private int size;
        /** Where chunkOf ended, because pages are read in the order of their numbers; any thread may move it. */
        private int lastFound;
        private int filled;
        /** How many boxes have to be filled before their use is judged. */
        private int judgedAt;

        private Column(int number, int pageCount) {
            this.number = number;
            this.pageCount = pageCount;
            // some pages are written or have no row to see, so not all get a box
            this.judgedAt = pageCount - pageCount / 4;
        }

        /** @return the boxes of a page and its neighbors, null for none; anything of them while a writer holds the lock */
        private long[] chunkOf(int pageId) {
            int[] known = numbers;
            long[][] chunks = boxes;
            int length = chunks == null ? 0 : Math.min(size, Math.min(known.length, chunks.length));
            int at = lastFound;
            if (at >= length || known[at] != pageId >> BITS) {
                at = Arrays.binarySearch(known, 0, length, pageId >> BITS);
                if (at < 0) {
                    return null;
                }
                lastFound = at;
            }
            return chunks[at];
        }

        private boolean isAbsent(int pageId) {
            long[] chunk = chunkOf(pageId);
            return chunk == null || (chunk[at(pageId)] == ABSENT && chunk[at(pageId) + 1] == NO_NUMBERS);
        }

        private static int at(int pageId) {
            return (pageId & PAGES - 1) << 1;
        }

        private void put(int pageId, long low, long high) {
            long[] chunk = chunkOf(pageId);
            if (chunk == null) {
                int at = -1 - Arrays.binarySearch(numbers, 0, size, pageId >> BITS);
                if (size == numbers.length) {
                    numbers = Arrays.copyOf(numbers, size + (size >> 1) + 4);
                    boxes = Arrays.copyOf(boxes, numbers.length);
                }
                System.arraycopy(numbers, at, numbers, at + 1, size - at);
                System.arraycopy(boxes, at, boxes, at + 1, size - at);
                chunk = new long[2 * PAGES];
                for (int i = 0; i < chunk.length; i += 2) {
                    chunk[i] = ABSENT;
                    chunk[i + 1] = NO_NUMBERS;
                }
                numbers[at] = pageId >> BITS;
                boxes[at] = chunk;
                size++;
            }
            chunk[at(pageId)] = low;
            chunk[at(pageId) + 1] = high;
        }

        /**
         * Asks for rows whose number is from from to to, both included, or with isNegated is not; NULL is neither.
         * @implNote the snapshot that will see the rows of the page has to be older than this call
         */
        public Answer look(int pageId, long from, long to, boolean isNegated) {
            long stamp = lock.tryOptimisticRead();
            long[] chunk = chunkOf(pageId);
            Answer answer = boxes == null ? Answer.MAY_MATCH : Answer.UNKNOWN;
            if (chunk != null) {
                answer = answer(chunk[at(pageId)], chunk[at(pageId) + 1], from, to, isNegated);
            }
            return lock.validate(stamp) ? answer : Answer.MAY_MATCH;
        }

        private static Answer answer(long low, long high, long from, long to, boolean isNegated) {
            boolean isExcluded;
            if (low <= high) {
                isExcluded = isNegated ? from <= low && high <= to : from > to || high < from || to < low;
            } else if (low == ABSENT || (low >= 0 && low != ALL_NULL)) {
                return Answer.UNKNOWN;
            } else {
                isExcluded = low == ALL_NULL;
            }
            return isExcluded ? Answer.EXCLUDED : Answer.MAY_MATCH;
        }

        /**
         * Puts an empty box in place of the last one; must run under the lock of the page while its rows are copied.
         * @return the ticket for fill
         */
        long open(int pageId) {
            long stamp = lock.writeLock();
            try {
                if (boxes == null) {
                    return ABSENT;
                }
                put(pageId, nextTicket, NO_NUMBERS);
                return nextTicket++;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        /**
         * Fills the box with the numbers of all rows of the copy, seen by the reader or not; does nothing when it is gone.
         * @param low greater than high when every row has a NULL
         * @param isBounded false when low and high leave a number out
         * @return true when it is time for dropUnlessUseful
         */
        public boolean fill(int pageId, long ticket, long low, long high, boolean isBounded) {
            long stamp = lock.writeLock();
            try {
                long[] chunk = chunkOf(pageId);
                if (chunk == null || chunk[at(pageId)] != ticket || chunk[at(pageId) + 1] != NO_NUMBERS) {
                    return false;
                }
                boolean isAllNull = low > high;
                chunk[at(pageId)] = !isBounded ? UNBOUNDED : isAllNull ? ALL_NULL : low;
                chunk[at(pageId) + 1] = !isBounded || isAllNull ? NO_NUMBERS : high;
                return ++filled >= judgedAt;
            } finally {
                lock.unlockWrite(stamp);
            }
        }

        /** Frees the boxes when neither this condition nor a search for one value would skip enough pages. */
        public void dropUnlessUseful(long from, long to, boolean isNegated) {
            long stamp = lock.writeLock();
            try {
                int pages = 0;
                int unbounded = 0;
                int excluded = 0;
                double least = Double.POSITIVE_INFINITY;
                double most = Double.NEGATIVE_INFINITY;
                double widths = 0;
                for (long[] chunk : boxes == null ? new long[0][] : boxes) {
                    for (int i = 0; chunk != null && i < chunk.length; i += 2) {
                        long low = chunk[i];
                        long high = chunk[i + 1];
                        Answer answer = answer(low, high, from, to, isNegated);
                        pages += answer == Answer.UNKNOWN ? 0 : 1;
                        excluded += answer == Answer.EXCLUDED ? 1 : 0;
                        if (low <= high) {
                            least = Math.min(least, low);
                            most = Math.max(most, high);
                            widths += (double) high - low + 1;
                        } else if (low == UNBOUNDED) {
                            unbounded++;
                        }
                    }
                }
                double width = most - least + 1;
                boolean isUseful = excluded >= MIN_SKIPPED * pages
                        || (width > 0 && widths / width + unbounded <= (1 - MIN_SKIPPED) * pages);
                if (boxes != null && !isUseful) {
                    boxes = null;
                }
                filled = 0;
                judgedAt = Math.max(1, pages - pages / 4);
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }
}
