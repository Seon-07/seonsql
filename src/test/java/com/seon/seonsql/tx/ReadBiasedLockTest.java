package com.seon.seonsql.tx;

import com.seon.seonsql.support.SmallStack;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class ReadBiasedLockTest {
    private final ReadBiasedLock lock = new ReadBiasedLock();
    private long first;
    private long second;

    @Test
    @DisplayName("Readers that overlap without a pause see no half-done write and still let every writer in")
    void readersSeeWholeWritesAndLetWritersIn() throws Exception {
        // given
        int writes = 3_000;
        AtomicBoolean isDone = new AtomicBoolean();

        // when
        try (ExecutorService threads = Executors.newFixedThreadPool(18)) {
            List<Future<?>> readers = new ArrayList<>();
            for (int t = 0; t < 16; t++) {
                readers.add(threads.submit(() -> {
                    long seen = 0;
                    while (!isDone.get()) {
                        long before = seen;
                        seen = lock.read(() -> {
                            assertEquals(first, second);
                            assertTrue(first >= before, first + " after " + before);
                            return first;
                        });
                    }
                }));
            }
            List<Future<?>> writers = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                writers.add(threads.submit(() -> {
                    for (int i = 0; i < writes; i++) {
                        lock.write(() -> {
                            first++;
                            for (int spin = 0; spin < 500; spin++) {
                                Thread.onSpinWait();
                            }
                            second++;
                        });
                        // long enough for readers to get slots again
                        LockSupport.parkNanos(300_000L);
                    }
                    return null;
                }));
            }
            try {
                for (Future<?> writer : writers) {
                    writer.get();
                }
            } finally {
                isDone.set(true);
            }
            for (Future<?> reader : readers) {
                reader.get();
            }
        }

        // then
        assertEquals(2 * writes, first);
        assertEquals(2 * writes, second);
    }

    @Test
    @DisplayName("A writer waits for a reader in the slot of any thread, even when it is interrupted meanwhile")
    void writerWaitsForEverySlot() throws Exception {
        // given
        Map<Long, Thread> readers = new HashMap<>();
        List<Thread> writers = Collections.synchronizedList(new ArrayList<>());
        List<String> wrong = Collections.synchronizedList(new ArrayList<>());
        while (readers.size() < 64) {
            ReadBiasedLock own = new ReadBiasedLock();
            own.read(() -> null);
            Thread reader = new Thread(() -> own.read(() -> {
                if (Thread.holdsLock(own)) {
                    wrong.add("no slot");
                }
                AtomicBoolean isWritten = new AtomicBoolean();
                Thread writer = new Thread(() -> {
                    own.write(() -> isWritten.set(true));
                    if (!Thread.currentThread().isInterrupted()) {
                        wrong.add("interrupt lost");
                    }
                });
                writers.add(writer);
                writer.start();
                writer.interrupt();
                LockSupport.parkNanos(5_000_000L);
                if (isWritten.get()) {
                    wrong.add("written beside the reader " + Thread.currentThread().threadId() % 64);
                }
                return null;
            }));
            readers.putIfAbsent(reader.threadId() % 64, reader);
        }

        // when
        for (Thread reader : readers.values()) {
            reader.start();
            reader.join();
        }
        for (Thread writer : writers) {
            writer.join();
        }

        // then
        assertEquals(List.of(), wrong);
    }

    @Test
    @DisplayName("A reader that comes while a writer waits for an earlier one gets in after the writer")
    void lateReaderComesAfterWriter() throws Exception {
        // given: the writer looks at the slot of the late reader first and at that of the early one last
        lock.read(() -> null);
        CountDownLatch isReading = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        AtomicBoolean isWritten = new AtomicBoolean();
        AtomicBoolean isAfterWriter = new AtomicBoolean();
        AtomicBoolean isInside = new AtomicBoolean();
        Thread early = threadOfGroup(63, () -> lock.read(() -> {
            isReading.countDown();
            while (goOn.getCount() > 0) {
                LockSupport.parkNanos(100_000L);
            }
            return null;
        }));
        Thread writer = new Thread(() -> lock.write(() -> isWritten.set(true)));
        Thread late = threadOfGroup(0, () -> lock.read(() -> {
            isAfterWriter.set(isWritten.get());
            isInside.set(true);
            return null;
        }));

        // when
        early.start();
        try {
            isReading.await();
            writer.start();
            await(() -> writer.getState() == Thread.State.TIMED_WAITING);
            late.start();
            await(() -> late.getState() == Thread.State.BLOCKED || isInside.get());
        } finally {
            goOn.countDown();
        }
        for (Thread thread : List.of(early, writer, late)) {
            thread.join();
        }

        // then
        assertTrue(isWritten.get());
        assertTrue(isAfterWriter.get());
    }

    @Test
    @DisplayName("One thread reads under more locks at a time than it has slots, and writers get each of them afterwards")
    void moreLocksThanSlots() {
        // given
        List<ReadBiasedLock> locks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            locks.add(new ReadBiasedLock());
            locks.get(i).read(() -> null);
        }

        // when
        int slots = countSlots(locks);
        locks.forEach(each -> each.write(() -> second++));

        // then
        assertTrue(slots > 0 && slots <= 32, slots + " slots");
        assertEquals(100, second);
    }

    @Test
    @DisplayName("A read or a write inside a write is refused, and the lock stays usable")
    void nestedUseIsRefused() {
        // when
        assertThrows(AssertionError.class, () -> lock.write(() -> lock.read(() -> first)));
        assertThrows(AssertionError.class, () -> lock.write(() -> lock.write(() -> first)));

        // then
        lock.write(() -> first++);
        assertEquals(1, lock.read(() -> first));
    }

    private static void await(BooleanSupplier isReady) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!isReady.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "it never got there");
            Thread.sleep(1);
        }
    }

    @Test
    @DisplayName("A reader or writer that runs out of stack leaves nothing behind that the next writer waits for")
    void outOfStack() throws Exception {
        // given
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicInteger halfDone = new AtomicInteger();
        Thread reader = new Thread(() -> {
            while (!isDone.get()) {
                lock.read(() -> {
                    long before = first;
                    spin();
                    return before == second ? 0 : halfDone.incrementAndGet();
                });
            }
        });
        reader.start();

        // when
        int overflows;
        try {
            overflows = SmallStack.repeat(2_000, 30, round -> {
                if (round % 2 == 0) {
                    lock.write(() -> {
                        first++;
                        second++;
                    });
                } else {
                    lock.read(() -> first);
                }
            }, () -> lock.write(() -> {
                first++;
                spin();
                second++;
            }));
        } finally {
            isDone.set(true);
            reader.join();
        }

        // then
        assertTrue(overflows > 20, "precondition: the stack has to run out, but only " + overflows + " times");
        assertEquals(0, halfDone.get());
    }

    private static void spin() {
        for (int i = 0; i < 200; i++) {
            Thread.onSpinWait();
        }
    }

    private static Thread threadOfGroup(long group, Runnable action) {
        Thread thread = new Thread(action);
        while (thread.threadId() % 64 != group) {
            thread = new Thread(action);
        }
        return thread;
    }

    /** Reads under the first lock, inside that under the next, and so on. */
    private static int countSlots(List<ReadBiasedLock> locks) {
        if (locks.isEmpty()) {
            return 0;
        }
        ReadBiasedLock outer = locks.getFirst();
        return outer.read(() -> (Thread.holdsLock(outer) ? 0 : 1) + countSlots(locks.subList(1, locks.size())));
    }
}
