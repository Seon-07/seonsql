package com.seon.seonsql.tx;

import java.util.Arrays;

/** Open-addressing map from row lock keys to transaction ids; neither of them is ever 0. */
final class RowLockTable {
    private static final int SEGMENT_BITS = 6;
    private static final int SEGMENTS = 1 << SEGMENT_BITS;
    private static final int MIN_CAPACITY = 8;
    /** Shared by the segments that never had a key; stays empty because it is too small for one. */
    private static final long[] UNUSED = new long[2];

    /** Each key is followed by its id. Segments grow one by one, so no request has to wait for a large copy. */
    private final long[][] segments = new long[SEGMENTS][];
    private final int[] segmentSizes = new int[SEGMENTS];
    private int size;
    private int capacity = SEGMENTS;

    RowLockTable() {
        Arrays.fill(segments, UNUSED);
    }

    int size() {
        return size;
    }

    int capacity() {
        return capacity;
    }

    /** @return the id of the key, or 0 */
    long get(long key) {
        long hash = hash(key);
        long[] slots = segments[segment(hash)];
        return slots[find(slots, key, hash) + 1];
    }

    /** @return the id the key already had, or 0 when it got this one */
    long putIfAbsent(long key, long id) {
        long hash = hash(key);
        int segment = segment(hash);
        long[] slots = segments[segment];
        int at = find(slots, key, hash);
        if (slots[at] == key) {
            return slots[at + 1];
        }
        int slotCount = slots.length / 2;
        if (4L * (segmentSizes[segment] + 1) > 3L * slotCount) {
            slots = resize(segment, Math.max(MIN_CAPACITY, slotCount + slotCount / 2));
            at = find(slots, key, hash);
        }
        slots[at] = key;
        slots[at + 1] = id;
        segmentSizes[segment]++;
        size++;
        return 0;
    }

    /** Changes the id of a key that is present. */
    void replace(long key, long id) {
        long hash = hash(key);
        long[] slots = segments[segment(hash)];
        slots[find(slots, key, hash) + 1] = id;
    }

    /** @return false when the key does not have this id */
    boolean remove(long key, long id) {
        long hash = hash(key);
        int segment = segment(hash);
        long[] slots = segments[segment];
        int hole = find(slots, key, hash);
        if (slots[hole] != key || slots[hole + 1] != id) {
            return false;
        }
        // later entries of the run move up, so no markers of removed keys pile up
        for (int at = next(slots, hole); slots[at] != 0; at = next(slots, at)) {
            int home = home(slots, hash(slots[at]));
            boolean isHomeAfterHole = hole <= at ? hole < home && home <= at : hole < home || home <= at;
            if (!isHomeAfterHole) {
                slots[hole] = slots[at];
                slots[hole + 1] = slots[at + 1];
                hole = at;
            }
        }
        slots[hole] = 0;
        slots[hole + 1] = 0;
        segmentSizes[segment]--;
        size--;
        return true;
    }

    /** Gives memory back after removals; not part of remove() so that a large release moves the rest only once. */
    void shrink() {
        if (capacity <= SEGMENTS * MIN_CAPACITY || size >= capacity / 4) {
            return;
        }
        for (int segment = 0; segment < SEGMENTS; segment++) {
            int slotCount = Math.max(MIN_CAPACITY, 2 * segmentSizes[segment]);
            if (slotCount < segments[segment].length / 2) {
                resize(segment, slotCount);
            }
        }
    }

    private long[] resize(int segment, int slotCount) {
        long[] old = segments[segment];
        long[] slots = new long[2 * slotCount];
        for (int from = 0, left = segmentSizes[segment]; left > 0; from += 2) {
            if (old[from] != 0) {
                int at = find(slots, old[from], hash(old[from]));
                slots[at] = old[from];
                slots[at + 1] = old[from + 1];
                left--;
            }
        }
        segments[segment] = slots;
        capacity += slotCount - old.length / 2;
        return slots;
    }

    /** @return the position of the key, or of the empty slot where it belongs */
    private static int find(long[] slots, long key, long hash) {
        int at = home(slots, hash);
        while (slots[at] != key && slots[at] != 0) {
            at = next(slots, at);
        }
        return at;
    }

    private static int next(long[] slots, int at) {
        return at + 2 == slots.length ? 0 : at + 2;
    }

    private static long hash(long key) {
        long hash = key * 0x9E3779B97F4A7C15L;
        return (hash ^ hash >>> 32) * 0xD6E8FEB86659FD93L;
    }

    private static int segment(long hash) {
        return (int) (hash >>> Long.SIZE - SEGMENT_BITS);
    }

    private static int home(long[] slots, long hash) {
        return 2 * (int) Math.unsignedMultiplyHigh(hash << SEGMENT_BITS, slots.length / 2);
    }
}
