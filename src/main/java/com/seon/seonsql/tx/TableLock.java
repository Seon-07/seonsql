package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;

import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * Lock of a table for many readers or one writer that any thread may release; not reentrant. A reader only puts it
 * into a slot of its thread, so readers share no cache line; a writer that comes turns these readers into counted ones.
 */
final class TableLock {
    /** Ticket of a reader that holds nothing. */
    private static final int NOT_GRANTED = -2;
    /** Ticket of a reader that is counted in the lock instead of having a slot. */
    private static final int COUNTED = -1;
    private static final int GROUPS = 64;
    /** 128 bytes per group of threads. */
    private static final int SLOTS = 32;
    /** The readers of all table locks; COUNTED_BY_WRITER while a reader still has to give its slot back. */
    private static final AtomicReferenceArray<Object> READERS = new AtomicReferenceArray<>(GROUPS * SLOTS);
    private static final Object COUNTED_BY_WRITER = new Object();
    /** A writer holds new readers back for 1/n of its own wait, so a reader it held back still has time left. */
    private static final int PAUSE_PART = 4;

    /**
     * What one reader holds. Its owner knows it before the lock is granted, and its ticket always says what is still to
     * be given back: a thread that runs out of stack loses no lock, and can repeat a release that failed.
     */
    static final class Reader implements LockManager.LockHandle {
        private TableLock granting;
        private int ticket = NOT_GRANTED;

        /** Never by two threads at once. */
        @Override
        public void release() {
            if (ticket != NOT_GRANTED) {
                granting.unlockRead(this);
            }
        }

        @Override
        public boolean isHeld() {
            return ticket != NOT_GRANTED;
        }
    }

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** True while readers may use slots; set by a counted reader, cleared by a writer before it looks for them. */
    private volatile boolean isBiased;
    private int countedReaders;
    private int waitingWriters;
    /** Waiting writers that still hold new readers back. */
    private int pausingWriters;
    private boolean isWriteHeld;

    /** @return false when only lockRead can tell */
    boolean tryLockRead(Reader reader) {
        if (!isBiased) {
            return false;
        }
        reader.granting = this;
        int first = ((int) Thread.currentThread().threadId() & GROUPS - 1) * SLOTS;
        for (int slot = first; slot < first + SLOTS; slot++) {
            if (READERS.get(slot) == null && READERS.compareAndSet(slot, null, this)) {
                reader.ticket = slot;
                // a writer clears isBiased before it goes through the slots, so it counts this reader or is seen here
                if (isBiased) {
                    return true;
                }
                if (READERS.compareAndSet(slot, this, null)) {
                    reader.ticket = NOT_GRANTED;
                    return false;
                }
                READERS.set(slot, null);
                reader.ticket = COUNTED;
                return true;
            }
        }
        return false;
    }

    /**
     * Waits while a writer holds the lock, and for one pause at most while one only waits for it.
     * @return false when nanos have passed
     * @throws SeonSqlException 57014 when limit ends the wait
     */
    boolean lockRead(Reader reader, long nanos, StatementLimit limit) throws InterruptedException {
        reader.granting = this;
        long deadline = System.nanoTime() + nanos;
        lock.lock();
        try {
            if (!await(() -> !isWriteHeld && pausingWriters == 0, deadline, limit)) {
                return false;
            }
            countedReaders++;
            reader.ticket = COUNTED;
            if (waitingWriters == 0) {
                isBiased = true;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void unlockRead(Reader reader) {
        if (reader.ticket != COUNTED) {
            if (READERS.compareAndSet(reader.ticket, this, null)) {
                reader.ticket = NOT_GRANTED;
                return;
            }
            READERS.set(reader.ticket, null);
            reader.ticket = COUNTED;
        }
        lock.lock();
        try {
            reader.ticket = NOT_GRANTED;
            if (--countedReaders == 0) {
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * Waits for the present readers. New ones are held back for the first part of the wait only, because a present one
     * may itself wait for a transaction that asks for this table now.
     * @return false when nanos have passed; a limit ends the wait with 57014
     */
    boolean lockWrite(long nanos, StatementLimit limit) throws InterruptedException {
        long start = System.nanoTime();
        lock.lock();
        try {
            waitingWriters++;
            pausingWriters++;
            try {
                countSlots();
                await(this::isFree, start + nanos / PAUSE_PART, limit);
            } finally {
                pausingWriters--;
                changed.signalAll();
            }
            boolean isGranted = await(this::isFree, start + nanos, limit);
            isWriteHeld |= isGranted;
            return isGranted;
        } finally {
            waitingWriters--;
            lock.unlock();
        }
    }

    /** @return false, without a wait, when someone holds the lock */
    boolean tryLockWrite() {
        lock.lock();
        try {
            countSlots();
            boolean isGranted = isFree();
            isWriteHeld |= isGranted;
            return isGranted;
        } finally {
            lock.unlock();
        }
    }

    void unlockWrite() {
        lock.lock();
        try {
            isWriteHeld = false;
            changed.signalAll();
        } finally {
            lock.unlock();
        }
    }

    /** @return what is held, not what is waited for; null when nothing is */
    LockManager.TableLockStatus inspect(String tableName) {
        lock.lock();
        try {
            int readers = countedReaders;
            for (int slot = 0; isBiased && slot < READERS.length(); slot++) {
                readers += READERS.get(slot) == this ? 1 : 0;
            }
            return isWriteHeld || readers > 0 ? new LockManager.TableLockStatus(tableName, readers, isWriteHeld) : null;
        } finally {
            lock.unlock();
        }
    }

    private boolean isFree() {
        return !isWriteHeld && countedReaders == 0;
    }

    private void countSlots() {
        if (!isBiased) {
            return;
        }
        isBiased = false;
        boolean isDone = false;
        try {
            for (int slot = 0; slot < READERS.length(); slot++) {
                if (READERS.get(slot) == this && READERS.compareAndSet(slot, this, COUNTED_BY_WRITER)) {
                    countedReaders++;
                }
            }
            isDone = true;
        } finally {
            if (!isDone) {
                // out of stack: the next writer still has to look for the others
                isBiased = true;
            }
        }
    }

    /** @return false when isReady is still false at the deadline */
    private boolean await(BooleanSupplier isReady, long deadline, StatementLimit limit) throws InterruptedException {
        while (!isReady.getAsBoolean()) {
            limit.check();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0L) {
                return false;
            }
            changed.awaitNanos(Math.min(remaining, limit.pollNanos()));
        }
        return true;
    }
}
