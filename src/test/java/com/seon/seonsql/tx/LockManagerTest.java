package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.LockManager.RowLockKey;
import com.seon.seonsql.tx.LockManager.RowLockMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    @DisplayName("A shared request is granted while an exclusive one or an upgrade is still waiting")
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
    @DisplayName("A row lock request that may not wait fails with 55P03 even where waiting would be a deadlock")
    void noWaitIsNoDeadlock() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        RecordId first = new RecordId(1, 1);
        RecordId second = new RecordId(1, 2);
        locks.acquireRowLock(1, "t", first, RowLockMode.EXCLUSIVE);
        RowLockKey held = locks.acquireRowLock(2, "t", second, RowLockMode.EXCLUSIVE);
        Thread waiter = startAndAwaitWaiting(() -> locks.acquireRowLock(1, "t", second, RowLockMode.EXCLUSIVE));

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class,
                () -> locks.acquireRowLock(2, "t", first, RowLockMode.EXCLUSIVE, 0, StatementLimit.NONE));
        locks.releaseRowLock(2, held);
        waiter.join(5000);

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, refused.getSqlState());
        assertFalse(waiter.isAlive());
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
        Thread pause = startAndAwaitWaiting(() -> recordAndRelease(order, "pause", locks.tryAcquireWriterPermit(2000)));
        Thread ddl = startAndAwaitWaiting(() -> recordAndRelease(order, "ddl", locks.acquireWriterPermit()));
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

    @Test
    @DisplayName("Exclusive requests are served in the order they came although shared ones go on meanwhile")
    void exclusiveRequestsKeepOrder() throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle holder = locks.acquireDmlWriterPermit();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        Thread first = startAndAwaitWaiting(() -> recordAndRelease(order, "first", locks.acquireWriterPermit()));
        Thread second = startAndAwaitWaiting(() -> recordAndRelease(order, "second", locks.acquireWriterPermit()));

        // when
        for (int i = 0; i < 20; i++) {
            locks.acquireDmlWriterPermit().release();
        }
        List<String> orderWhileShared = List.copyOf(order);
        holder.release();
        first.join(5000);
        second.join(5000);

        // then
        assertEquals(List.of(), orderWhileShared);
        assertEquals(List.of("first", "second"), order);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("An interrupted exclusive request lets go of the shared ones it held back")
    void interruptedExclusiveReleasesHeldBack(boolean isUpgrade) throws Exception {
        // given
        LockManager locks = new LockManager(5000);
        LockHandle holder = locks.acquireDmlWriterPermit();
        LockHandle own = isUpgrade ? locks.acquireDmlWriterPermit() : () -> { };
        AtomicReference<SeonSqlException> refusal = new AtomicReference<>();
        Thread ddl = startAndAwaitWaiting(() ->
                refusal.set(assertThrows(SeonSqlException.class, () -> locks.acquireWriterPermit(isUpgrade))));
        AtomicReference<LockHandle> granted = new AtomicReference<>();
        Thread heldBack = null;
        while (heldBack == null) {
            Thread shared = new Thread(() -> granted.set(locks.acquireDmlWriterPermit()));
            shared.start();
            while (shared.isAlive() && shared.getState() != Thread.State.TIMED_WAITING) {
                Thread.onSpinWait();
            }
            if (shared.isAlive()) {
                heldBack = shared;
            } else {
                granted.getAndSet(null).release();
            }
        }

        // when
        ddl.interrupt();
        ddl.join(5000);
        heldBack.join(5000);
        LockHandle whileShared = locks.tryAcquireWriterPermitNow();
        for (LockHandle handle : List.of(granted.get(), holder, own)) {
            handle.release();
        }

        // then
        assertEquals(SqlState.LOCK_TIMEOUT, refusal.get().getSqlState());
        assertNull(whileShared);
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    @DisplayName("cancel() ends a wait with 57014 long before the lock timeout, and the request leaves nothing behind")
    void cancelEndsWait(Wait wait) throws Exception {
        // given
        LockManager locks = new LockManager(60_000);
        List<LockHandle> held = wait.block(locks);
        StatementLimit limit = new StatementLimit(0);
        AtomicReference<SeonSqlException> stopped = new AtomicReference<>();
        Thread waiting = startAndAwaitWaiting(() ->
                stopped.set(assertThrows(SeonSqlException.class, () -> wait.request(locks, limit))));

        // when
        limit.cancel();
        waiting.join(5000);

        // then
        assertFalse(waiting.isAlive());
        assertEquals(SqlState.QUERY_CANCELED, stopped.get().getSqlState());
        held.forEach(LockHandle::release);
        locks.acquireWrite("t").release();
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    @ParameterizedTest
    @EnumSource(Wait.class)
    @DisplayName("When cancel() and the permit come together the permit is either handed over or free again")
    void cancelBesideGrantLosesNoPermit(Wait wait) throws Exception {
        // given
        LockManager locks = new LockManager(60_000);
        for (int i = 0; i < 200; i++) {
            List<LockHandle> held = wait.block(locks);
            LockHandle own = held.get(0);
            StatementLimit limit = new StatementLimit(0);
            AtomicReference<LockHandle> granted = new AtomicReference<>();
            Thread waiting = startAndAwaitWaiting(() -> {
                try {
                    granted.set(wait.request(locks, limit));
                } catch (SeonSqlException e) {
                    assertEquals(SqlState.QUERY_CANCELED, e.getSqlState());
                }
            });
            Thread canceller = new Thread(limit::cancel);

            // when
            canceller.start();
            held.subList(1, held.size()).forEach(LockHandle::release);
            canceller.join(5000);
            waiting.join(5000);
            boolean isOwnTradedIn = wait == Wait.UPGRADE && granted.get() != null;
            if (granted.get() != null) {
                granted.get().release();
            }
            if (!isOwnTradedIn) {
                own.release();
            }

            // then
            locks.acquireWrite("t").release();
            LockHandle free = locks.tryAcquireWriterPermitNow();
            assertNotNull(free, "round " + i);
            free.release();
        }
    }

    @Test
    @DisplayName("A cancelled exclusive request lets the shared one behind it go on beside the present holder")
    void cancelWakesNextRequest() throws Exception {
        // given
        LockManager locks = new LockManager(60_000);
        LockHandle ddl = locks.acquireWriterPermit();
        StatementLimit limit = new StatementLimit(0);
        AtomicReference<LockHandle> first = new AtomicReference<>();
        AtomicReference<LockHandle> last = new AtomicReference<>();
        Thread firstWriter = startAndAwaitWaiting(() -> first.set(locks.acquireDmlWriterPermit()));
        Thread cancelled = startAndAwaitWaiting(() ->
                assertThrows(SeonSqlException.class, () -> locks.acquireWriterPermit(false, limit)));
        Thread lastWriter = startAndAwaitWaiting(() -> last.set(locks.acquireDmlWriterPermit()));
        ddl.release();
        firstWriter.join(5000);
        LockHandle behindExclusive = last.get();

        // when
        limit.cancel();
        cancelled.join(5000);
        lastWriter.join(5000);

        // then
        assertNull(behindExclusive);
        assertNotNull(last.get());
        first.get().release();
        last.get().release();
        assertNotNull(locks.tryAcquireWriterPermitNow());
    }

    private enum Wait {
        SHARED, HELD_BACK, EXCLUSIVE, UPGRADE, TABLE_READ, TABLE_WRITE;

        /** @return what makes request() wait, behind one handle that does not matter to it but for UPGRADE */
        List<LockHandle> block(LockManager locks) throws InterruptedException {
            LockHandle nothing = () -> { };
            return switch (this) {
                case SHARED -> List.of(nothing, locks.acquireWriterPermit());
                case HELD_BACK -> {
                    LockHandle active = locks.acquireDmlWriterPermit();
                    AtomicReference<LockHandle> pause = new AtomicReference<>();
                    Thread pausing = startAndAwaitWaiting(() -> pause.set(locks.tryAcquireWriterPermit(30_000)));
                    yield List.of(nothing, () -> {
                        active.release();
                        joinQuietly(pausing);
                        pause.get().release();
                    });
                }
                case EXCLUSIVE -> List.of(nothing, locks.acquireDmlWriterPermit());
                case UPGRADE -> List.of(locks.acquireDmlWriterPermit(), locks.acquireDmlWriterPermit());
                case TABLE_READ -> List.of(nothing, locks.acquireWrite("t"));
                case TABLE_WRITE -> List.of(nothing, locks.acquireRead("t"));
            };
        }

        LockHandle request(LockManager locks, StatementLimit limit) {
            return switch (this) {
                case SHARED, HELD_BACK -> locks.acquireDmlWriterPermit(limit);
                case EXCLUSIVE -> locks.acquireWriterPermit(false, limit);
                case UPGRADE -> locks.acquireWriterPermit(true, limit);
                case TABLE_READ -> locks.acquireRead("t", limit);
                case TABLE_WRITE -> locks.acquireWrite("t", limit);
            };
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
