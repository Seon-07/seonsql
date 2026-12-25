package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/** Packs a row into one positive number: 21 bits for the table, 31 for the page, 11 for the slot. */
final class RowLockKeys {
    static final int MAX_TABLES = (1 << 21) - 1;
    private static final int SLOT_BITS = 11;
    private static final int ROW_BITS = 31 + SLOT_BITS;
    private static final int MIN_SWEEP = 64;

    private final int maxTables;
    /** By lower-case name. A table keeps its number while one of its rows is locked, later it may lose it. */
    private final Map<String, Integer> numbers = new HashMap<>();
    private final Deque<Integer> freeNumbers = new ArrayDeque<>();
    private int highestNumber;
    private int sweepAt = MIN_SWEEP;
    /** Locked rows by table number. */
    private int[] rowCounts = new int[16];

    RowLockKeys(int maxTables) {
        this.maxTables = maxTables;
    }

    /** @throws SeonSqlException PROGRAM_LIMIT_EXCEEDED when maxTables other tables have locked rows */
    long keyOf(String tableKey, RecordId rid) {
        if (rid.pageId() < 0 || rid.slotId() >>> SLOT_BITS != 0) {
            throw new IllegalArgumentException("Row position out of range: " + rid);
        }
        Integer number = numbers.get(tableKey);
        if (number == null) {
            number = assignNumber(tableKey);
        }
        return (long) number << ROW_BITS | (long) rid.pageId() << SLOT_BITS | rid.slotId();
    }

    void countLocked(long key) {
        rowCounts[(int) (key >>> ROW_BITS)]++;
    }

    void countReleased(long key) {
        rowCounts[(int) (key >>> ROW_BITS)]--;
    }

    int trackedTableCount() {
        return numbers.size();
    }

    private int assignNumber(String tableKey) {
        if (freeNumbers.isEmpty() && (numbers.size() >= sweepAt || highestNumber == maxTables)) {
            numbers.values().removeIf(number -> rowCounts[number] == 0 && freeNumbers.add(number));
            sweepAt = Math.max(MIN_SWEEP, 2 * numbers.size());
        }
        if (freeNumbers.isEmpty()) {
            if (highestNumber == maxTables) {
                throw new SeonSqlException(SqlState.PROGRAM_LIMIT_EXCEEDED,
                        "Rows of more than " + maxTables + " tables cannot be locked at once");
            }
            if (highestNumber + 1 == rowCounts.length) {
                rowCounts = Arrays.copyOf(rowCounts, 2 * rowCounts.length);
            }
            freeNumbers.add(++highestNumber);
        }
        int number = freeNumbers.remove();
        numbers.put(tableKey, number);
        return number;
    }
}
