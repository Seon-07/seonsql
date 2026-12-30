package com.seon.seonsql.storage;

import com.seon.seonsql.type.RowReader;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** Readers for the tables of a database that several threads read at a time: at most 8 for each of 64 groups of threads. */
final class SpareReaders {
    /** 128 bytes for each group, so that threads do not wait for each other's cache lines. */
    private final AtomicReferenceArray<RowReader> slots = new AtomicReferenceArray<>(64 * 32);

    /** @return a reader for the caller alone, maybe of another table, or null */
    RowReader take(TableHeap heap) {
        return slots.getAndSet(slotFor(heap), null);
    }

    void put(TableHeap heap, RowReader reader) {
        slots.setRelease(slotFor(heap), reader);
    }

    private static int slotFor(TableHeap heap) {
        return ((int) Thread.currentThread().threadId() & 63) * 32 + (heap.hashCode() & 7);
    }
}
