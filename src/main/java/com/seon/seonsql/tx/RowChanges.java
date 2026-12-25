package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;

import java.util.Arrays;
import java.util.Set;

/**
 * Rows that were inserted into or deleted from their slots, in order, 8 bytes each.
 * An UPDATE is the insert of the new version followed by the delete of the old one.
 */
public final class RowChanges {
    static final int SLOT_BITS = 11;
    static final int RID_BITS = 31 + SLOT_BITS;
    private static final long DELETE = Long.MIN_VALUE;

    /** Lower-case names; a change holds the position of its table here. */
    private String[] tableKeys = new String[1];
    private int tableCount;
    /** From the highest bit: 1 for a delete, 21 bits for the table, 31 for the page, 11 for the slot. */
    private long[] changes = new long[2];
    private int size;
    private int deleteCount;

    static long pack(RecordId rid) {
        return (long) rid.pageId() << SLOT_BITS | rid.slotId();
    }

    static RecordId unpack(long change) {
        return new RecordId((int) (change >>> SLOT_BITS) & Integer.MAX_VALUE, (int) change & (1 << SLOT_BITS) - 1);
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    int deleteCount() {
        return deleteCount;
    }

    public boolean isDelete(int index) {
        return changes[index] < 0;
    }

    /** @return the lower-case name of the table */
    public String tableKey(int index) {
        return tableKeys[(int) (changes[index] >>> RID_BITS) & (1 << 21) - 1];
    }

    public RecordId rid(int index) {
        return unpack(changes[index]);
    }

    /** @return a number that only changes of the same page have in this list */
    long pageKey(int index) {
        return (changes[index] & ~DELETE) >>> SLOT_BITS;
    }

    public void add(String tableName, RecordId rid, boolean isDelete) {
        String tableKey = tableName.toLowerCase();
        int table = tableCount - 1;
        while (table >= 0 && !tableKeys[table].equals(tableKey)) {
            table--;
        }
        if (table < 0) {
            if (tableCount == tableKeys.length) {
                tableKeys = Arrays.copyOf(tableKeys, 2 * tableCount);
            }
            table = tableCount++;
            tableKeys[table] = tableKey;
        }
        changes[size++] = (isDelete ? DELETE : 0L) | (long) table << RID_BITS | pack(rid);
        deleteCount += isDelete ? 1 : 0;
        // only now: running out of memory must not lose a change that was made
        if (size == changes.length) {
            changes = Arrays.copyOf(changes, size + size / 2 + 1);
        }
    }

    /** Removes the changes from an index on and returns them. */
    RowChanges cut(int from) {
        RowChanges tail = new RowChanges();
        tail.tableKeys = tableKeys.clone();
        tail.tableCount = tableCount;
        tail.changes = Arrays.copyOfRange(changes, from, size + 1);
        tail.size = size - from;
        for (int i = 0; i < tail.size; i++) {
            tail.deleteCount += tail.isDelete(i) ? 1 : 0;
        }
        size = from;
        deleteCount -= tail.deleteCount;
        return tail;
    }

    RowChanges without(Set<String> tables) {
        RowChanges others = new RowChanges();
        for (int i = 0; i < size; i++) {
            if (!tables.contains(tableKey(i))) {
                others.add(tableKey(i), rid(i), isDelete(i));
            }
        }
        return others;
    }
}
