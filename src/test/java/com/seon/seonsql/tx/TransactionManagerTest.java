package com.seon.seonsql.tx;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionManagerTest {
    @Test
    @DisplayName("Pruning drops only the ids below the horizon, in whatever order they committed, and changes no answer")
    void pruneKeepsAnswers() {
        // given
        TransactionManager transactions = new TransactionManager();
        for (int i = 0; i < 6; i++) {
            transactions.begin();
        }
        for (long txId : new long[] {5, 1, 6, 3}) {
            transactions.markCommitted(txId);
        }
        transactions.markAborted(2);

        // when
        transactions.pruneCommittedBefore(transactions.safeGcHorizon());

        // then
        assertEquals(2, transactions.trackedCommitCount());
        assertTrue(transactions.isCommitted(1) && transactions.isCommitted(3));
        assertFalse(transactions.isCommitted(4));
        assertTrue(transactions.isCommitted(5) && transactions.isCommitted(6));
        assertFalse(transactions.isCommitted(7));
    }

    @Test
    @DisplayName("The horizon follows the oldest of many snapshots of one thread, whichever thread releases them")
    void horizonFollowsOldestSnapshot() throws Exception {
        // given
        TransactionManager transactions = new TransactionManager();
        List<Snapshot> open = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            open.add(transactions.takeSnapshot(0L));
            transactions.markCommitted(transactions.begin());
        }
        Collections.shuffle(open, new Random(30));

        // when
        List<Long> expected = new ArrayList<>();
        List<Long> horizons = new ArrayList<>();
        List<Integer> counts = new ArrayList<>();
        try (ExecutorService other = Executors.newSingleThreadExecutor()) {
            while (!open.isEmpty()) {
                expected.add(open.stream().mapToLong(Snapshot::xmin).min().orElseThrow());
                horizons.add(transactions.safeGcHorizon());
                counts.add(transactions.inspect().openSnapshotCount() - open.size());
                Snapshot released = open.removeLast();
                other.submit(() -> transactions.releaseSnapshot(released)).get();
            }
        }

        // then
        assertEquals(expected, horizons);
        assertEquals(Collections.nCopies(100, 0), counts);
        assertEquals(101, transactions.safeGcHorizon());
        assertEquals(0, transactions.inspect().openSnapshotCount());
    }

    @Test
    @DisplayName("A snapshot taken while transactions end is never older than a horizon or an answer given before")
    void snapshotNeverMissesHorizon() throws Exception {
        // given
        TransactionManager transactions = new TransactionManager();
        AtomicLong horizon = new AtomicLong();
        AtomicLong settled = new AtomicLong();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<?>> writers = new ArrayList<>();
        List<Future<Integer>> readers = new ArrayList<>();

        // when
        writers.add(pool.submit(() -> {
            while (System.nanoTime() < end) {
                long txId = transactions.begin();
                transactions.markCommitted(txId);
                horizon.set(transactions.safeGcHorizon());
                if (transactions.isVisibleToAllSnapshots(txId)) {
                    settled.set(txId);
                }
            }
        }));
        for (int thread = 0; thread < 4; thread++) {
            readers.add(pool.submit(() -> {
                int wrong = 0;
                while (System.nanoTime() < end) {
                    Snapshot snapshot = transactions.takeSnapshot(0L);
                    for (int look = 0; look < 20; look++) {
                        wrong += horizon.get() > snapshot.xmin() || !snapshot.isVisible(settled.get()) ? 1 : 0;
                    }
                    transactions.releaseSnapshot(snapshot);
                }
                return wrong;
            }));
        }
        int wrong = 0;
        for (Future<Integer> reader : readers) {
            wrong += reader.get(20, TimeUnit.SECONDS);
        }
        writers.getFirst().get(20, TimeUnit.SECONDS);
        pool.shutdown();

        // then
        assertEquals(0, wrong);
        assertTrue(settled.get() > 0, "precondition");
        assertEquals(0, transactions.inspect().openSnapshotCount());
    }

    @Test
    @DisplayName("A snapshot taken after a commit or a rollback knows that it has ended and is not older than the horizon")
    void snapshotKnowsWhatHasEnded() {
        // given
        TransactionManager transactions = new TransactionManager();
        long committed = transactions.begin();
        long undone = transactions.begin();
        long running = transactions.begin();
        Snapshot before = transactions.takeSnapshot(0L);

        // when
        transactions.markCommitted(committed);
        Snapshot afterCommit = transactions.takeSnapshot(0L);
        transactions.markAborted(undone);
        Snapshot afterRollback = transactions.takeSnapshot(0L);
        long later = transactions.begin();
        Snapshot afterBegin = transactions.takeSnapshot(later);

        // then
        assertEquals(List.of(committed, undone, running, running),
                List.of(before.xmin(), afterCommit.xmin(), afterRollback.xmin(), afterBegin.xmin()));
        assertEquals(List.of(false, true, true, true), List.of(before.isVisible(committed), afterCommit.isVisible(committed),
                afterRollback.isVisible(committed), afterBegin.isVisible(committed)));
        assertFalse(afterRollback.isVisible(running) || afterRollback.isVisible(later));
        assertTrue(afterBegin.isVisible(later));
    }

    @Test
    @DisplayName("An epoch lies after every snapshot taken before it and not after one taken later, though no transaction ends")
    void epochSeparatesSnapshots() {
        // given
        TransactionManager transactions = new TransactionManager();
        Snapshot before = transactions.takeSnapshot(0L);

        // when
        long epoch = transactions.nextEpoch();
        long horizonBeside = transactions.safeGcHorizon();
        transactions.releaseSnapshot(before);
        long horizonAfter = transactions.safeGcHorizon();
        Snapshot later = transactions.takeSnapshot(0L);

        // then
        assertTrue(horizonBeside < epoch && horizonBeside == before.xmin());
        assertEquals(epoch, horizonAfter);
        assertEquals(epoch, later.xmin());
        assertEquals(epoch, transactions.begin());
    }

    @Test
    @DisplayName("A snapshot held up between looking at the transactions and being registered is taken anew")
    void heldUpSnapshotIsTakenAnew() throws Exception {
        // given: a thread whose slots are all in use registers behind a monitor
        TransactionManager transactions = new TransactionManager();
        AtomicReference<Snapshot> late = new AtomicReference<>();
        CountDownLatch isFull = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        Thread reader = new Thread(() -> {
            List<Snapshot> full = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                full.add(transactions.takeSnapshot(0L));
            }
            full.subList(32, 40).forEach(transactions::releaseSnapshot);
            isFull.countDown();
            awaitQuietly(goOn);
            late.set(transactions.takeSnapshot(0L));
            full.subList(0, 32).forEach(transactions::releaseSnapshot);
        });
        reader.start();
        assertTrue(isFull.await(5, TimeUnit.SECONDS));

        // when
        long txId;
        boolean isSettled;
        synchronized (monitor(transactions, "moreSnapshots")) {
            goOn.countDown();
            awaitBlocked(reader);
            txId = transactions.begin();
            transactions.markCommitted(txId);
        }
        reader.join(5000);
        isSettled = transactions.isVisibleToAllSnapshots(txId);

        // then
        assertTrue(late.get().isVisible(txId), "the snapshot is from before the commit");
        assertTrue(isSettled);
        assertEquals(txId + 1, transactions.safeGcHorizon());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("A horizon asked for while nobody reads does not hide a snapshot taken after it from the next one")
    void unusedHorizonHidesNoLaterSnapshot(boolean isViewKept) {
        // given
        TransactionManager transactions = new TransactionManager();
        transactions.releaseSnapshot(transactions.takeSnapshot(0L));
        if (!isViewKept) {
            transactions.markCommitted(transactions.begin());
        }

        // when
        long before = transactions.safeGcHorizon();
        Snapshot snapshot = transactions.takeSnapshot(0L);
        long txId = transactions.begin();
        transactions.markCommitted(txId);
        long beside = transactions.safeGcHorizon();
        transactions.releaseSnapshot(snapshot);

        // then
        assertEquals(List.of(txId, txId, txId + 1), List.of(before, beside, transactions.safeGcHorizon()));
        assertEquals(txId + 1, transactions.safeGcHorizon());
    }

    @Test
    @DisplayName("A snapshot held up on its way into a slot that was never in use is taken anew")
    void heldUpFirstUseOfSlotIsTakenAnew() throws Exception {
        // given: the view is there already, so that only the slot takes the reader to the lock
        TransactionManager transactions = new TransactionManager();
        transactions.releaseSnapshot(transactions.takeSnapshot(0L));
        AtomicReference<Snapshot> late = new AtomicReference<>();
        Thread reader = threadOfGroup(Thread.currentThread().threadId() + 1, () -> late.set(transactions.takeSnapshot(0L)));

        // when
        long txId;
        boolean isSettled;
        synchronized (monitor(transactions, "lock")) {
            reader.start();
            awaitBlocked(reader);
            txId = transactions.begin();
            transactions.markCommitted(txId);
            isSettled = transactions.isVisibleToAllSnapshots(txId);
        }
        reader.join(5000);

        // then
        assertTrue(isSettled, "precondition: the search did not find the snapshot");
        assertTrue(late.get().isVisible(txId), "the snapshot is from before the commit");
        assertEquals(1, transactions.inspect().openSnapshotCount());
    }

    @Test
    @DisplayName("A thread held up on its way into the first slot of its group hides no snapshot in a later slot")
    void heldUpFirstUseOfSlotHidesNoOther() throws Exception {
        // given
        TransactionManager transactions = new TransactionManager();
        long own = Thread.currentThread().threadId();
        Thread viewer = threadOfGroup(own + 1, () -> transactions.releaseSnapshot(transactions.takeSnapshot(0L)));
        viewer.start();
        viewer.join();
        Thread late = threadOfGroup(own, () -> transactions.takeSnapshot(0L));

        // when
        synchronized (monitor(transactions, "lock")) {
            late.start();
            awaitBlocked(late);
            Snapshot first = transactions.takeSnapshot(0L);
            transactions.takeSnapshot(0L);
            transactions.releaseSnapshot(first);
        }
        late.join(5000);

        // then
        assertEquals(2, transactions.inspect().openSnapshotCount());
    }

    @Test
    @DisplayName("A horizon held up while a snapshot is taken and a transaction ends still counts that snapshot")
    void heldUpHorizonCountsSnapshot() throws Exception {
        // given
        TransactionManager transactions = new TransactionManager();
        AtomicLong horizon = new AtomicLong();
        Thread collector = new Thread(() -> horizon.set(transactions.safeGcHorizon()));

        // when
        Snapshot snapshot;
        synchronized (monitor(transactions, "lock")) {
            collector.start();
            awaitBlocked(collector);
            snapshot = transactions.takeSnapshot(0L);
            transactions.markCommitted(transactions.begin());
        }
        collector.join(5000);

        // then
        assertEquals(snapshot.xmin(), horizon.get());
    }

    @Test
    @DisplayName("Whoever is open is counted at every moment, however many others come and go")
    void openCountNeverMissesOne() throws Exception {
        // given
        TransactionManager transactions = new TransactionManager();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<Future<?>> others = new ArrayList<>();
        transactions.open();

        // when
        for (int thread = 0; thread < 4; thread++) {
            others.add(pool.submit(() -> {
                while (System.nanoTime() < end) {
                    transactions.open();
                    transactions.close();
                }
            }));
        }
        long lowest = Long.MAX_VALUE;
        while (System.nanoTime() < end) {
            lowest = Math.min(lowest, transactions.openTransactionCount());
        }
        for (Future<?> other : others) {
            other.get(20, TimeUnit.SECONDS);
        }
        pool.shutdown();
        long atRest = transactions.openTransactionCount();
        transactions.close();

        // then
        assertTrue(lowest >= 1, "counted " + lowest);
        assertEquals(1, atRest);
        assertEquals(0, transactions.openTransactionCount());
    }

    /** @return a thread that shares its slots with the one of the given id */
    private static Thread threadOfGroup(long threadId, Runnable action) {
        Thread thread = new Thread(action);
        while (thread.threadId() % 64 != threadId % 64) {
            thread = new Thread(action);
        }
        return thread;
    }

    private static Object monitor(TransactionManager transactions, String field) throws ReflectiveOperationException {
        Field monitor = TransactionManager.class.getDeclaredField(field);
        monitor.setAccessible(true);
        return monitor.get(transactions);
    }

    private static void awaitBlocked(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.BLOCKED) {
            assertTrue(System.nanoTime() < deadline, "thread never blocked");
            Thread.sleep(1);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
