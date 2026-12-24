package com.seon.seonsql.storage;

public record RecordId(int pageId, int slotId) implements Comparable<RecordId> {
    @Override
    public int compareTo(RecordId other) {
        int cmp = Integer.compare(pageId, other.pageId);
        return cmp != 0 ? cmp : Integer.compare(slotId, other.slotId);
    }
}
