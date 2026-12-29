package com.seon.seonsql.storage;

public record RecordId(int pageId, int slotId) implements Comparable<RecordId> {
    /** Greater than any slot of a page, so numbers in their order are places in theirs. */
    private static final int SLOT_BITS = 12;

    /** @return the place that asLong gave number for, or null when there is none */
    public static RecordId ofLong(long number) {
        return number < 0 || number >> SLOT_BITS > Integer.MAX_VALUE ? null
                : new RecordId((int) (number >> SLOT_BITS), (int) number & (1 << SLOT_BITS) - 1);
    }

    /** @return what _rowid_ shows of the row at this place */
    public long asLong() {
        return (long) pageId << SLOT_BITS | slotId;
    }

    @Override
    public int compareTo(RecordId other) {
        int cmp = Integer.compare(pageId, other.pageId);
        return cmp != 0 ? cmp : Integer.compare(slotId, other.slotId);
    }
}
