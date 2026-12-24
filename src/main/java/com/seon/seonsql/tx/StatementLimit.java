package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.concurrent.TimeUnit;

/**
 * Tells a running statement when to stop: cancelled from another thread, or past its time limit.
 * @implNote polled instead of Thread.interrupt, which would close the file channels the thread uses
 */
public final class StatementLimit {
    /** Shared by statements that nothing stops. */
    public static final StatementLimit NONE = new StatementLimit(0);

    private static final long CANCEL_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    private final long timeoutMs;
    private final long deadline;
    private volatile boolean cancelled;

    /** @param timeoutMs counted from now, 0 for no time limit */
    public StatementLimit(long timeoutMs) {
        this.timeoutMs = timeoutMs;
        this.deadline = timeoutMs == 0 ? 0 : System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    /** Callable from any thread; no effect once the statement has ended. */
    public void cancel() {
        cancelled = true;
    }

    /** @throws SeonSqlException 57014 when the statement has to stop */
    public void check() {
        if (cancelled) {
            throw new SeonSqlException(SqlState.QUERY_CANCELED, "Statement cancelled on request");
        }
        if (timeoutMs != 0 && deadline - System.nanoTime() <= 0) {
            throw new SeonSqlException(SqlState.QUERY_CANCELED, "Statement stopped at its time limit of " + timeoutMs + " ms");
        }
    }

    /** Same as check() on every 1024th count, for loops that do little per turn. */
    public void checkAt(int count) {
        if ((count & 1023) == 0) {
            check();
        }
    }

    /** @return milliseconds left, at least 1, or 0 without a time limit */
    public long remainingMillis() {
        return timeoutMs == 0 ? 0 : Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    /** @return 0 or less once the time limit has passed, Long.MAX_VALUE without one */
    long remainingNanos() {
        return timeoutMs == 0 ? Long.MAX_VALUE : deadline - System.nanoTime();
    }

    /** @return longest single wait that still notices cancel() soon */
    long pollNanos() {
        return this == NONE ? Long.MAX_VALUE : CANCEL_POLL_NANOS;
    }
}
