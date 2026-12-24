package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Database-wide barrier: shared by DML writers, exclusive for DDL and checkpoint. A shared request waits while the
 * exclusive permit is held, and for one pause at most while an exclusive request is still waiting for the present
 * holders. Waiting requests are served in order, but an upgrading shared holder goes first.
 * @implNote permits belong to a transaction (not a thread), so any thread may release them
 */
final class WriterBarrier {
    private static final long FIRST_PAUSE_NANOS = TimeUnit.MILLISECONDS.toNanos(10);
    /** The longest pause is 1/n of the wait limit, so a shared request it held back still has time left. */
    private static final int LONGEST_PAUSE_PART = 4;

    private final ReentrantLock lock = new ReentrantLock();
    private final Deque<Waiter> queue = new ArrayDeque<>();
    /** Shared requests held back by the pauser; they go on ahead of the queue as soon as it is done or gives up. */
    private final Deque<Waiter> paused = new ArrayDeque<>();
    private Waiter upgrader;
    /** Waits outside the queue in tryAcquireExclusive; otherwise it is the upgrader or the head of the queue. */
    private Waiter pauser;
    private int sharedHolders;
    private boolean isExclusiveHeld;

    /**
     * @return false when the permit was not granted within nanos
     * @throws SeonSqlException 57014 when limit ends the wait; a permit granted by then is returned instead
     */
    boolean acquire(boolean isExclusive, long nanos, StatementLimit limit) throws InterruptedException {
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
            return await(waiter, nanos, isExclusive, limit);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Trades the caller's shared permit for the exclusive one; it stays held unless this returns true.
     * @throws SeonSqlException DEADLOCK_DETECTED when another shared holder is already upgrading, 57014 as in acquire
     */
    boolean upgrade(long nanos, StatementLimit limit) throws InterruptedException {
        lock.lock();
        try {
            if (upgrader != null) {
                throw new SeonSqlException(SqlState.DEADLOCK_DETECTED,
                        "Deadlock detected: another writer transaction already waits for the database exclusive barrier");
            }
            upgrader = new Waiter(true, lock.newCondition());
            Waiter waiter = upgrader;
            grantWaiters();
            return await(waiter, nanos, true, limit);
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
            return await(waiter, nanos, false, StatementLimit.NONE);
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
                if (pauser == upgrader) {
                    endPause();
                }
                upgrader = null;
            }
            return;
        }
        if (pauser != null) {
            if (sharedHolders == 0) {
                isExclusiveHeld = true;
                queue.remove(pauser);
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

    private boolean await(Waiter waiter, long nanos, boolean isPausingInTurns, StatementLimit limit) throws InterruptedException {
        try {
            if (isPausingInTurns) {
                awaitInTurns(waiter, nanos, limit);
            } else {
                awaitGrant(waiter, nanos, limit);
            }
        } catch (InterruptedException e) {
            if (!waiter.isGranted) {
                throw e;
            }
            Thread.currentThread().interrupt();
        } finally {
            if (!waiter.isGranted) {
                withdraw(waiter);
            }
        }
        return waiter.isGranted;
    }

    /**
     * Holds new shared requests back and lets them go on in turns of equal, growing length.
     * @implNote never for good: a present holder may itself wait for a transaction that asks for a shared permit now
     */
    private void awaitInTurns(Waiter waiter, long nanos, StatementLimit limit) throws InterruptedException {
        long deadline = System.nanoTime() + nanos;
        long turn = Math.min(FIRST_PAUSE_NANOS, nanos / LONGEST_PAUSE_PART);
        long remaining = nanos;
        while (!waiter.isGranted && remaining > 0L) {
            boolean isNext = waiter == (upgrader != null ? upgrader : queue.peekFirst());
            boolean isPausing = isNext && pauser == null && !isExclusiveHeld;
            if (isPausing) {
                pauser = waiter;
                awaitGrant(waiter, Math.min(turn, remaining), limit);
                if (pauser == waiter) {
                    endPause();
                }
            }
            awaitGrant(waiter, Math.min(turn, deadline - System.nanoTime()), limit);
            if (isPausing) {
                turn = Math.min(2 * turn, nanos / LONGEST_PAUSE_PART);
            }
            remaining = deadline - System.nanoTime();
        }
    }

    private static void awaitGrant(Waiter waiter, long nanos, StatementLimit limit) throws InterruptedException {
        long deadline = System.nanoTime() + nanos;
        long remaining = nanos;
        while (!waiter.isGranted && remaining > 0L) {
            limit.check();
            waiter.condition.awaitNanos(Math.min(remaining, limit.pollNanos()));
            remaining = deadline - System.nanoTime();
        }
    }

    private void withdraw(Waiter waiter) {
        if (pauser == waiter) {
            endPause();
        }
        if (upgrader == waiter) {
            upgrader = null;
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
