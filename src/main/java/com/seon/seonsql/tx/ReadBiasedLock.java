package com.seon.seonsql.tx;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

/**
 * A lock for many readers or one writer; not reentrant. While writes are rare, readers share no cache line: each only
 * puts the lock into a slot of its thread, and a writer waits until no slot holds it. Whoever has no slot, a reader as
 * well as a writer, holds the monitor of the lock.
 */
public final class ReadBiasedLock {
    /** Slots of a group of threads take 128 bytes, so that the same slot of two groups is never in one cache line. */
    private static final int SLOTS = 32;
    private static final int GROUPS = 64;
    private static final AtomicReferenceArray<ReadBiasedLock> READERS = new AtomicReferenceArray<>(GROUPS * SLOTS);
    private static final AtomicInteger CREATED = new AtomicInteger();
    private static final int NO_SLOT = -1;

    /** The one it uses in each group. Differs among locks made one after another, for a thread may hold several. */
    private final int slot = CREATED.getAndIncrement() & SLOTS - 1;
    /** Whether readers may use slots; changed under the monitor only, and never set while a writer holds it. */
    private volatile boolean isBiased;
    /** Groups in which a reader could not give its slot back; the next writer does. A slot is lost as long as it is set. */
    private final boolean[] isLost = new boolean[GROUPS];
    /** Earliest System.nanoTime() to set isBiased again. Guarded by the monitor. */
    private long biasedFrom = System.nanoTime();

    public <T> T read(Supplier<T> action) {
        int taken = isBiased ? tryTakeSlot() : NO_SLOT;
        if (taken != NO_SLOT) {
            boolean isReleased = false;
            try {
                // a writer clears isBiased before it looks at the slots, so it sees this one or is seen here
                if (isBiased) {
                    return action.get();
                }
            } finally {
                try {
                    READERS.setRelease(taken, null);
                    isReleased = true;
                } finally {
                    if (!isReleased) {
                        // out of stack: any call may fail here, and a writer would wait for this slot forever
                        isLost[taken / SLOTS] = true;
                    }
                }
            }
        }
        // a read inside a write would let other readers in while the write is half done
        assert !Thread.holdsLock(this) : "not reentrant";
        synchronized (this) {
            if (!isBiased && System.nanoTime() - biasedFrom >= 0) {
                isBiased = true;
            }
            return action.get();
        }
    }

    public <T> T write(Supplier<T> action) {
        assert !Thread.holdsLock(this) : "not reentrant";
        synchronized (this) {
            if (isBiased) {
                awaitSlots();
            }
            return action.get();
        }
    }

    public void write(Runnable action) {
        write(() -> {
            action.run();
            return null;
        });
    }

    private int tryTakeSlot() {
        int own = ((int) Thread.currentThread().threadId() & GROUPS - 1) * SLOTS + slot;
        return READERS.compareAndSet(own, null, this) ? own : NO_SLOT;
    }

    private void awaitSlots() {
        long start = System.nanoTime();
        isBiased = false;
        boolean isInterrupted = false;
        boolean isDone = false;
        try {
            for (int i = slot; i < READERS.length(); i += SLOTS) {
                for (int tries = 0; READERS.get(i) == this; tries++) {
                    if (isLost[i / SLOTS]) {
                        READERS.set(i, null);
                        isLost[i / SLOTS] = false;
                    } else if (tries < 100) {
                        Thread.onSpinWait();
                    } else {
                        // the reader may be waiting for the disk; an interrupted thread would not rest at all
                        isInterrupted |= Thread.interrupted();
                        LockSupport.parkNanos(Math.min(1_000_000L, 1_000L * tries));
                    }
                }
            }
            isDone = true;
        } finally {
            if (!isDone) {
                // out of stack: the next writer still has to wait for the slots
                isBiased = true;
            }
        }
        if (isInterrupted) {
            Thread.currentThread().interrupt();
        }
        long now = System.nanoTime();
        // keeps the time that writers spend here below 3 percent
        biasedFrom = now + 32 * (now - start);
    }
}
