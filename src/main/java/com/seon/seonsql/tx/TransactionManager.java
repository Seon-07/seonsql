package com.seon.seonsql.tx;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;

/**
 * Tracks the transactions with an id, the committed ids and the snapshots in use. A transaction gets its id before its
 * first change; one that only reads has none. It writes to no memory that readers on other threads write to, except
 * for the lock it needs to ask about a row version whose transaction committed at or after prunedHorizon.
 */
public final class TransactionManager {
    /** Which ids had ended when a snapshot was taken; shared by all snapshots until the next transaction ends. */
    record View(long xmin, long xmax, Set<Long> inFlight) {
        /** @return true when txId had ended, whether by a commit or a rollback */
        boolean hasEnded(long txId) {
            return txId < xmax && !inFlight.contains(txId);
        }
    }

    private static final int GROUPS = 64;
    /** 128 bytes per group of threads. */
    private static final int SLOTS = 32;
    private static final int NO_SLOT = -1;
    private static final int TRIES_WITHOUT_LOCK = 3;

    private final Object lock = new Object();
    private long nextTxId = 1L;
    private final TreeSet<Long> activeTxIds = new TreeSet<>();
    /** Only writers; ordered so that a prune touches just the ids it drops. */
    private final TreeSet<Long> committedTxIds = new TreeSet<>();
    /** Every txId < prunedHorizon whose version node still exists is guaranteed committed. */
    private volatile long prunedHorizon = 1L;
    /** Null when the next snapshot has to make a new one; written under lock. */
    private volatile View view;
    /** Number of views made so far. Guarded by lock. */
    private long viewCount;
    /** Until there are more views than this, no snapshot is in use: the last search found none, nor a view for one. */
    private volatile long unusedAt = -1L;

    /** Snapshots in use by group of threads, each group made on first use. */
    private final AtomicReferenceArray<AtomicReferenceArray<Snapshot>> liveSnapshots = new AtomicReferenceArray<>(GROUPS);
    /** For each group the number of slots, from the first on, that were ever in use. Replaced as a whole under lock. */
    private volatile int[] usedSlots = new int[GROUPS];
    /** Snapshots in use that found their group full. Guarded by itself. */
    private final Set<Snapshot> moreSnapshots = new HashSet<>();
    private final LongAdder opened = new LongAdder();
    private final LongAdder closed = new LongAdder();

    /** Counts a transaction as open, with or without an id, until close(). */
    public void open() {
        opened.increment();
    }

    public void close() {
        closed.increment();
    }

    /** @return at least the number of transactions that are open during the whole call */
    public long openTransactionCount() {
        // in this order: whoever is counted as closed was counted as opened before
        long ended = closed.sum();
        return opened.sum() - ended;
    }

    /** Hands out an id; a snapshot taken before does not see its changes, so the shared view stays right. */
    public long begin() {
        synchronized (lock) {
            long txId = nextTxId++;
            activeTxIds.add(txId);
            return txId;
        }
    }

    /** @param selfTxId 0 while the transaction has no id */
    public Snapshot takeSnapshot(long selfTxId) {
        for (int i = 0; i < TRIES_WITHOUT_LOCK; i++) {
            View seen = currentView();
            Snapshot snapshot = new Snapshot(selfTxId, seen, this);
            register(snapshot);
            // GC looks for snapshots only after the end of a transaction took the view away: it finds this one, or it
            // may already have freed what this one needs, and then the view is gone here
            if (view == seen) {
                return snapshot;
            }
            releaseSnapshot(snapshot);
        }
        // transactions end so fast that this might go on for long; under the lock none can end
        synchronized (lock) {
            Snapshot snapshot = new Snapshot(selfTxId, currentView(), this);
            register(snapshot);
            return snapshot;
        }
    }

    private View currentView() {
        View known = view;
        if (known != null) {
            return known;
        }
        synchronized (lock) {
            if (view == null) {
                view = new View(firstActive(), nextTxId, Set.copyOf(activeTxIds));
                viewCount++;
            }
            return view;
        }
    }

    private long firstActive() {
        return activeTxIds.isEmpty() ? nextTxId : activeTxIds.first();
    }

    private void register(Snapshot snapshot) {
        int group = (int) Thread.currentThread().threadId() & GROUPS - 1;
        AtomicReferenceArray<Snapshot> slots = liveSnapshots.get(group);
        if (slots == null) {
            liveSnapshots.compareAndSet(group, null, new AtomicReferenceArray<>(SLOTS));
            slots = liveSnapshots.get(group);
        }
        for (int i = 0; i < SLOTS; i++) {
            if (slots.get(i) == null) {
                // GC looks no further than this, so it has to know before takeSnapshot looks at the view again
                if (usedSlots[group] <= i) {
                    synchronized (lock) {
                        int[] raised = usedSlots.clone();
                        raised[group] = Math.max(raised[group], i + 1);
                        usedSlots = raised;
                    }
                }
                snapshot.setSlot(group * SLOTS + i);
                if (slots.compareAndSet(i, null, snapshot)) {
                    return;
                }
            }
        }
        snapshot.setSlot(NO_SLOT);
        synchronized (moreSnapshots) {
            moreSnapshots.add(snapshot);
        }
    }

    /** Callable from any thread. */
    public void releaseSnapshot(Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        int slot = snapshot.getSlot();
        if (slot != NO_SLOT) {
            // the thread of a statement and another one that ends its transaction may both get here
            liveSnapshots.get(slot / SLOTS).compareAndSet(slot % SLOTS, snapshot, null);
            return;
        }
        synchronized (moreSnapshots) {
            moreSnapshots.remove(snapshot);
        }
    }

    private void forEachLiveSnapshot(Consumer<Snapshot> action) {
        int[] used = usedSlots;
        for (int group = 0; group < GROUPS; group++) {
            // whoever made used known had made the group before, and it is never replaced
            AtomicReferenceArray<Snapshot> slots = liveSnapshots.getPlain(group);
            for (int i = 0; i < used[group]; i++) {
                Snapshot snapshot = slots.get(i);
                if (snapshot != null) {
                    action.accept(snapshot);
                }
            }
        }
        synchronized (moreSnapshots) {
            moreSnapshots.forEach(action);
        }
    }

    /** Remembers the commit of a transaction that may have left row versions behind. */
    public void markCommitted(long txId) {
        synchronized (lock) {
            committedTxIds.add(txId);
            activeTxIds.remove(txId);
            view = null;
        }
    }

    /** Ends a transaction that leaves no row version behind: one that was rolled back or changed nothing. */
    public void markAborted(long txId) {
        synchronized (lock) {
            activeTxIds.remove(txId);
            view = null;
        }
    }

    public boolean isCommitted(long txId) {
        if (txId == 0L || txId < prunedHorizon) {
            return true;
        }
        synchronized (lock) {
            return txId < prunedHorizon || committedTxIds.contains(txId);
        }
    }

    public boolean isActive(long txId) {
        synchronized (lock) {
            return activeTxIds.contains(txId);
        }
    }

    public int trackedCommitCount() {
        synchronized (lock) {
            return committedTxIds.size();
        }
    }

    /**
     * Starts a new epoch, since readers do not raise the next id themselves.
     * @return an id above the xmin of every snapshot taken before; safeGcHorizon reaches it once these are released
     */
    long nextEpoch() {
        synchronized (lock) {
            view = null;
            return ++nextTxId;
        }
    }

    /** @return lowest txId that might still be needed by any transaction with an id or any snapshot */
    public long safeGcHorizon() {
        long[] horizon = new long[1];
        boolean[] isAnyInUse = new boolean[1];
        long views;
        synchronized (lock) {
            horizon[0] = firstActive();
            if (viewCount == unusedAt) {
                return horizon[0];
            }
            // a view that is there already may serve another snapshot, uncounted
            views = view == null ? viewCount : -1L;
        }
        // only now: a snapshot that comes later has a view that is not older than this horizon
        forEachLiveSnapshot(snapshot -> {
            horizon[0] = Math.min(horizon[0], snapshot.xmin());
            isAnyInUse[0] = true;
        });
        if (!isAnyInUse[0]) {
            unusedAt = views;
        }
        return horizon[0];
    }

    /** @return true when every snapshot in use sees the changes of txId, which must have committed before this call */
    public boolean isVisibleToAllSnapshots(long txId) {
        boolean[] isHidden = new boolean[1];
        forEachLiveSnapshot(snapshot -> isHidden[0] |= !snapshot.hasEnded(txId));
        return !isHidden[0];
    }

    /**
     * Read-only snapshot of transaction manager state for live monitoring.
     * @param activeTxIds only the transactions with an id; openTransactionCount has those that only read as well
     */
    public record TxStats(
            long openTransactionCount,
            List<Long> activeTxIds,
            int openSnapshotCount,
            int trackedCommitCount,
            long nextTxId,
            long safeGcHorizon,
            long prunedHorizon
    ) {
    }

    public TxStats inspect() {
        long open = openTransactionCount();
        long horizon = safeGcHorizon();
        int[] snapshots = new int[1];
        forEachLiveSnapshot(snapshot -> snapshots[0]++);
        synchronized (lock) {
            return new TxStats(open, new ArrayList<>(activeTxIds), snapshots[0], committedTxIds.size(), nextTxId, horizon,
                    prunedHorizon);
        }
    }

    /** Drops committed markers strictly below horizon: these have all ended, and a rolled back one leaves no version. */
    public void pruneCommittedBefore(long horizon) {
        synchronized (lock) {
            if (horizon <= prunedHorizon) {
                return;
            }
            committedTxIds.headSet(horizon).clear();
            prunedHorizon = horizon;
        }
    }
}
