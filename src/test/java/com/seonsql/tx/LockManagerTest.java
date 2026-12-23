package com.seonsql.tx;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.tx.LockManager.LockHandle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockManagerTest {
    @Test
    @DisplayName("The semaphore of a table name nobody holds is discarded")
    void discardRemovesUnusedEntry() {
        // given
        LockManager locks = new LockManager(200);
        for (int i = 0; i < 100; i++) {
            locks.acquireRead("ghost_" + i).release();
        }

        // when
        for (int i = 0; i < 100; i++) {
            locks.discardIfUnused("ghost_" + i);
        }

        // then
        assertEquals(0, locks.trackedTableCount());
    }

    @Test
    @DisplayName("A held table lock is never discarded, and a writer taken after a discard still excludes readers")
    void discardKeepsHeldLockAndExclusion() {
        // given
        LockManager locks = new LockManager(200);
        LockHandle reader = locks.acquireRead("t");

        // when
        locks.discardIfUnused("t");
        int trackedWhileHeld = locks.trackedTableCount();
        reader.release();
        locks.discardIfUnused("t");
        LockHandle writer = locks.acquireWrite("t");
        SeonSqlException blocked = assertThrows(SeonSqlException.class, () -> locks.acquireRead("t"));
        writer.release();

        // then
        assertEquals(1, trackedWhileHeld);
        assertEquals(SqlState.LOCK_TIMEOUT, blocked.getSqlState());
    }

    @Test
    @DisplayName("A shared request is granted at once while an exclusive one or an upgrade is still waiting")
    void sharedRequestPassesWaitingExclusive() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle holder = locks.acquireDmlWriterPermit();
        locks.acquireDmlWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Thread checkpoint = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireWriterPermit();
            order.add("checkpoint");
            permit.release();
        });

        // when
        LockHandle besideCheckpoint = locks.acquireDmlWriterPermit();
        Thread upgrade = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireWriterPermit(true);
            order.add("upgrade");
            permit.release();
        });
        LockHandle besideUpgrade = locks.acquireDmlWriterPermit();
        List<String> orderWhileShared = List.copyOf(order);
        for (LockHandle handle : List.of(holder, besideCheckpoint, besideUpgrade)) {
            handle.release();
        }
        upgrade.join(5000);
        checkpoint.join(5000);

        // then
        assertEquals(List.of(), orderWhileShared);
        assertEquals(List.of("upgrade", "checkpoint"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("Requests that wait for an exclusive holder are served in the order they came")
    void waitersOfExclusiveHolderKeepOrder() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle ddl = locks.acquireWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Thread first = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireDmlWriterPermit();
            order.add("writer 1");
            permit.release();
        });
        Thread checkpoint = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireWriterPermit();
            order.add("checkpoint");
            permit.release();
        });
        Thread second = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireDmlWriterPermit();
            order.add("writer 2");
            permit.release();
        });

        // when
        ddl.release();
        for (Thread thread : List.of(first, checkpoint, second)) {
            thread.join(5000);
        }

        // then
        assertEquals(List.of("writer 1", "checkpoint", "writer 2"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("A shared holder that upgrades goes ahead of an exclusive request that waited before it")
    void upgradeGoesAheadOfQueue() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle other = locks.acquireDmlWriterPermit();
        locks.acquireDmlWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());

        // when
        Thread checkpoint = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireWriterPermit();
            order.add("checkpoint");
            permit.release();
        });
        Thread upgrade = startAndAwaitWaiting(() -> {
            LockHandle permit = locks.acquireWriterPermit(true);
            order.add("upgrade");
            permit.release();
        });
        other.release();
        for (Thread thread : List.of(upgrade, checkpoint)) {
            thread.join(5000);
        }

        // then
        assertEquals(List.of("upgrade", "checkpoint"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("An exclusive request that times out leaves nothing behind that blocks later requests")
    void timedOutExclusiveLeavesQueueUsable() throws Exception {
        // given
        LockManager locks = new LockManager(400);
        LockHandle holder = locks.acquireDmlWriterPermit();
        AtomicReference<SeonSqlException> timeout = new AtomicReference<>();
        Thread checkpoint = startAndAwaitWaiting(() ->
                timeout.set(assertThrows(SeonSqlException.class, locks::acquireWriterPermit)));

        // when
        checkpoint.join(5000);
        LockHandle later = locks.acquireDmlWriterPermit();
        LockHandle whileShared = locks.tryAcquireWriterPermitNow();
        later.release();
        holder.release();

        // then
        assertEquals("Lock wait timeout on database exclusive barrier after 400 ms", timeout.get().getMessage());
        assertNull(whileShared);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("An interrupted upgrade keeps the shared permit, which another thread may release")
    void interruptedUpgradeKeepsSharedPermit() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle other = locks.acquireDmlWriterPermit();
        LockHandle own = locks.acquireDmlWriterPermit();
        AtomicReference<String> outcome = new AtomicReference<>();
        Thread upgrade = startAndAwaitWaiting(() -> {
            SeonSqlException e = assertThrows(SeonSqlException.class, () -> locks.acquireWriterPermit(true));
            outcome.set(e.getSqlState() + " interrupted=" + Thread.currentThread().isInterrupted());
        });

        // when
        upgrade.interrupt();
        upgrade.join(5000);
        other.release();
        LockHandle whileOwnHeld = locks.tryAcquireWriterPermitNow();
        Thread releaser = new Thread(own::release);
        releaser.start();
        releaser.join(5000);

        // then
        assertEquals(SqlState.LOCK_TIMEOUT + " interrupted=true", outcome.get());
        assertNull(whileOwnHeld);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("A pause gets the permit once the active writers are done; writers it held back go ahead of a queued exclusive request")
    void pauseIsGrantedAfterActiveWriters() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle active = locks.acquireDmlWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Thread ddl = startAndAwaitWaiting(() -> recordAndRelease(order, "ddl", locks.acquireWriterPermit()));
        Thread pause = startAndAwaitWaiting(() -> recordAndRelease(order, "pause", locks.tryAcquireWriterPermit(2000)));
        Thread heldBack = startAndAwaitWaiting(() -> recordAndRelease(order, "heldBack", locks.acquireDmlWriterPermit()));

        // when
        LockHandle secondPause = locks.tryAcquireWriterPermit(2000);
        active.release();
        for (Thread thread : List.of(pause, heldBack, ddl)) {
            thread.join(5000);
        }

        // then
        assertNull(secondPause);
        assertEquals(List.of("pause", "heldBack", "ddl"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("A pause gives up after half the lock timeout, so a writer it held back never runs into that timeout")
    void pauseGivesUpBesideActiveWriter() throws Exception {
        // given
        LockManager locks = new LockManager(1000);
        LockHandle active = locks.acquireDmlWriterPermit();
        AtomicReference<LockHandle> paused = new AtomicReference<>(active);
        AtomicReference<LockHandle> heldBack = new AtomicReference<>();
        Thread pause = startAndAwaitWaiting(() -> paused.set(locks.tryAcquireWriterPermit(60_000)));
        Thread writer = startAndAwaitWaiting(() -> heldBack.set(locks.acquireDmlWriterPermit()));

        // when
        pause.join(5000);
        writer.join(5000);

        // then
        assertNull(paused.get());
        assertNotNull(heldBack.get());
        active.release();
        assertNull(locks.tryAcquireWriterPermitNow());
        heldBack.get().release();
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @Test
    @DisplayName("An active writer that turns to DDL during a pause goes first, and the writers held back follow it")
    void upgradeGoesAheadOfPause() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        locks.acquireDmlWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<LockHandle> paused = new AtomicReference<>(() -> { });
        Thread pause = startAndAwaitWaiting(() -> paused.set(locks.tryAcquireWriterPermit(300)));
        Thread heldBack = startAndAwaitWaiting(() -> recordAndRelease(order, "heldBack", locks.acquireDmlWriterPermit()));

        // when
        LockHandle upgraded = locks.acquireWriterPermit(true);
        pause.join(5000);
        recordAndRelease(order, "upgrade", upgraded);
        heldBack.join(5000);

        // then
        assertNull(paused.get());
        assertEquals(List.of("upgrade", "heldBack"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    private static void recordAndRelease(List<String> order, String name, LockHandle permit) {
        order.add(name);
        permit.release();
    }

    private static Thread startAndAwaitWaiting(Runnable action) throws InterruptedException {
        Thread thread = new Thread(action);
        thread.start();
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (thread.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.nanoTime() < deadline, "thread never waited");
            Thread.sleep(2);
        }
        return thread;
    }
}
