package com.seon.seonsql.support;

import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;

/** Runs code where the stack of a thread is about to run out. */
public final class SmallStack {
    private static final long STACK_BYTES = 400 * 1024;
    /** The range that covers what a statement needs. */
    public static final int STATEMENT = 400;

    private SmallStack() {
    }

    /**
     * Calls action with another amount of stack left each time, from too little to begin with to enough.
     * @param range how many small frames less than the whole stack may be in use: about what action needs
     * @param action gets the number of the round
     * @param afterEach runs after each round with plenty of stack
     * @return how often the stack ran out inside of action
     */
    public static int repeat(int millis, int range, IntConsumer action, Runnable afterEach) throws Exception {
        AtomicInteger overflows = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(null, () -> {
            try {
                Random random = new Random(3);
                int deepest = 1_000;
                int up = 1;
                int down = 1;
                long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
                for (int i = 0; System.nanoTime() < end; i++) {
                    int round = i;
                    int missing = random.nextInt(range);
                    boolean[] isReached = new boolean[1];
                    boolean isDone = false;
                    try {
                        descend(deepest - missing, () -> {
                            isReached[0] = true;
                            action.accept(round);
                        });
                        isDone = true;
                    } catch (Throwable e) {
                        if (!isOutOfStack(e)) {
                            throw e;
                        }
                        overflows.addAndGet(isReached[0] ? 1 : 0);
                    }
                    afterEach.run();
                    // the size of a frame changes whenever the code is compiled
                    if (!isReached[0]) {
                        deepest = Math.max(range + 50, deepest - down);
                        down = Math.min(2 * down, 100);
                        up = 1;
                    } else if (isDone && missing < range / 2) {
                        deepest += up;
                        up = Math.min(2 * up, 100);
                        down = 1;
                    } else {
                        deepest += missing <= range / 40 ? range / 50 + 1 : 0;
                        up = 1;
                        down = 1;
                    }
                }
            } catch (Throwable e) {
                failure.set(e);
            }
        }, "small-stack", STACK_BYTES);
        thread.setDaemon(true);
        thread.start();
        thread.join();
        if (failure.get() != null) {
            throw new AssertionError("failed near the end of the stack", failure.get());
        }
        return overflows.get();
    }

    /** Also what was wrapped on its way, as the driver does. */
    private static boolean isOutOfStack(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof StackOverflowError) {
                return true;
            }
        }
        return false;
    }

    private static int descend(int frames, Runnable action) {
        if (frames == 0) {
            action.run();
            return 0;
        }
        return descend(frames - 1, action) + 1;
    }
}
