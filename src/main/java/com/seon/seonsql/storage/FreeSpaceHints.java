package com.seon.seonsql.storage;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeSet;

/** Pages of a table that had room when last looked at; only a hint, an insert always asks the page itself. */
final class FreeSpaceHints {
    /** Less than this is not remembered, or a freshly loaded table would keep an entry for every page. */
    private static final int MIN_FREE_BYTES = 64;

    private final Map<Integer, Integer> freeBytesByPage = new HashMap<>();
    /** The same entries as free bytes * 2^32 + page number, ordered to find the tightest fit. */
    private final TreeSet<Long> tightestFirst = new TreeSet<>();

    synchronized void record(int pageId, int freeBytes) {
        boolean isUseful = freeBytes >= MIN_FREE_BYTES;
        Integer known = isUseful ? freeBytesByPage.put(pageId, freeBytes) : freeBytesByPage.remove(pageId);
        if (known != null) {
            tightestFirst.remove(((long) known << 32) + pageId);
        }
        if (isUseful) {
            tightestFirst.add(((long) freeBytes << 32) + pageId);
        }
    }

    /** @return the page with the least room that is still enough, or -1 */
    synchronized int findPage(int neededBytes) {
        Long entry = tightestFirst.ceiling((long) neededBytes << 32);
        return entry == null ? -1 : entry.intValue();
    }

    synchronized void clear() {
        freeBytesByPage.clear();
        tightestFirst.clear();
    }
}
