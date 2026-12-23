package com.seonsql.tx;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Database-wide barrier: shared by DML writers, exclusive for DDL and checkpoint. A shared request waits only while
 * the exclusive permit is held. Waiting requests are served in order, but an upgrading shared holder goes first.
 * @implNote permits belong to a transaction (not a thread), so any thread may release them
 */
final class WriterBarrier {
    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Waiter> queue = new ArrayDeque<>();
    /** Shared requests held back by the pauser; they go on ahead of the queue as soon as it is done or gives up. */
    private final Deque<Waiter> paused = new ArrayDeque<>();
    private Waiter upgrader;
    private Waiter pauser;
    private int sharedHolders;
    private boolean isExclusiveHeld;

    /** @return false when the permit was not granted within nanos */
    boolean acquire(boolean isExclusive, long nanos) throws InterruptedException {
        lock.lock();
        try {
            boolean isPassing = !isExclusive && !isExclusiveHeld;
            if (isPassing && pauser == null) {
                sharedHolders++;
                return true;
            }
            Waiter waiter = new Waiter(isExclusive, lock.newCondition());
            (isPassing ? paused : queue).addLast(waiter);
            grantWaiters();
            return await(waiter, nanos);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Trades the caller's shared permit for the exclusive one; it stays held unless this returns true.
     * @throws SeonSqlException DEADLOCK_DETECTED when another shared holder is already upgrading
     */
    boolean upgrade(long nanos) throws InterruptedException {
        lock.lock();
        try {
            if (upgrader != null) {
                throw new SeonSqlException(SqlState.DEADLOCK_DETECTED,
                        "Deadlock detected: another writer transaction already waits for the database exclusive barrier");
            }
            upgrader = new Waiter(true, lock.newCondition());
            Waiter waiter = upgrader;
            grantWaiters();
            return await(waiter, nanos);
        } finally {
            lock.unlock();
        }
    }

    /** Turns the held exclusive permit back into a shared one without letting anyone in between. */
    void downgrade() {
        lock.lock();
        try {
            isExclusiveHeld = false;
            sharedHolders++;
            grantWaiters();
        } finally {
            lock.unlock();
        }
    }

    /**
     * Holds new shared requests back for at most nanos so that the present holders can finish; 0 never waits.
     * @return false when the permit is still not free, or at once beside an exclusive holder, an upgrade or another pause
     */
    boolean tryAcquireExclusive(long nanos) throws InterruptedException {
        lock.lock();
        try {
            if (isExclusiveHeld || upgrader != null || pauser != null) {
                return false;
            }
            if (sharedHolders == 0) {
                isExclusiveHeld = true;
                return true;
            }
            if (nanos <= 0L) {
                return false;
            }
            Waiter waiter = new Waiter(true, lock.newCondition());
            pauser = waiter;
            return await(waiter, nanos);
        } finally {
            lock.unlock();
        }
    }

    void releaseShared() {
        lock.lock();
        try {
            sharedHolders--;
            grantWaiters();
        } finally {
            lock.unlock();
        }
    }

    void releaseExclusive() {
        lock.lock();
        try {
            isExclusiveHeld = false;
            grantWaiters();
        } finally {
            lock.unlock();
        }
    }

    private void grantWaiters() {
        if (isExclusiveHeld) {
            return;
        }
        if (upgrader != null) {
            boolean isSoleHolder = sharedHolders == 1;
            if (isSoleHolder) {
                sharedHolders = 0;
                isExclusiveHeld = true;
                upgrader.grant();
                upgrader = null;
            }
            return;
        }
        if (pauser != null) {
            if (sharedHolders == 0) {
                isExclusiveHeld = true;
                pauser.grant();
                endPause();
            }
            return;
        }
        while (!queue.isEmpty() && !isExclusiveHeld) {
            if (!queue.peekFirst().isExclusive) {
                sharedHolders++;
            } else if (sharedHolders == 0) {
                isExclusiveHeld = true;
            } else {
                return;
            }
            queue.pollFirst().grant();
        }
    }

    private void endPause() {
        pauser = null;
        while (!paused.isEmpty()) {
            if (isExclusiveHeld) {
                queue.addFirst(paused.pollLast());
            } else {
                sharedHolders++;
                paused.pollFirst().grant();
            }
        }
    }

    private boolean await(Waiter waiter, long nanos) throws InterruptedException {
        long remaining = nanos;
        try {
            while (!waiter.isGranted && remaining > 0L) {
                remaining = waiter.condition.awaitNanos(remaining);
            }
        } catch (InterruptedException e) {
            if (!waiter.isGranted) {
                withdraw(waiter);
                throw e;
            }
            Thread.currentThread().interrupt();
        }
        if (!waiter.isGranted) {
            withdraw(waiter);
        }
        return waiter.isGranted;
    }

    private void withdraw(Waiter waiter) {
        if (upgrader == waiter) {
            upgrader = null;
        } else if (pauser == waiter) {
            endPause();
        } else if (!paused.remove(waiter)) {
            queue.remove(waiter);
        }
        grantWaiters();
    }

    private static final class Waiter {
        final boolean isExclusive;
        final Condition condition;
        boolean isGranted;

        Waiter(boolean isExclusive, Condition condition) {
            this.isExclusive = isExclusive;
            this.condition = condition;
        }

        void grant() {
            isGranted = true;
            condition.signal();
        }
    }
}
