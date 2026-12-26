package com.seon.seonsql.tx;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Tracks active transactions, committed transaction ids, and active MVCC snapshot horizons.
 */
public final class TransactionManager {
    private final Object lock = new Object();
    private long nextTxId = 1L;
    private final TreeSet<Long> activeTxIds = new TreeSet<>();
    private final TreeMap<Long, Integer> snapshotXmins = new TreeMap<>();
    private final Set<Snapshot> liveSnapshots = new LinkedHashSet<>();
    /** Only writers; ordered so that a prune touches just the ids it drops. */
    private final TreeSet<Long> committedTxIds = new TreeSet<>();
    /** Every txId < prunedHorizon whose version node still exists is guaranteed committed. */
    private volatile long prunedHorizon = 1L;

    public long begin() {
        synchronized (lock) {
            long txId = nextTxId++;
            activeTxIds.add(txId);
            return txId;
        }
    }

    public Snapshot takeSnapshot(long selfTxId) {
        synchronized (lock) {
            long xmax = nextTxId;
            long xmin = activeTxIds.isEmpty() ? xmax : activeTxIds.first();
            Set<Long> inFlight = activeTxIds.isEmpty() ? Set.of() : Set.copyOf(activeTxIds);
            snapshotXmins.merge(xmin, 1, Integer::sum);
            Snapshot snapshot = new Snapshot(selfTxId, xmin, xmax, inFlight, this);
            liveSnapshots.add(snapshot);
            return snapshot;
        }
    }

    public void releaseSnapshot(Snapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        synchronized (lock) {
            snapshotXmins.computeIfPresent(snapshot.xmin(), (k, count) -> count <= 1 ? null : count - 1);
            liveSnapshots.remove(snapshot);
        }
    }

    /** Remembers the commit of a transaction that may have left row versions behind. */
    public void markCommitted(long txId) {
        synchronized (lock) {
            committedTxIds.add(txId);
            activeTxIds.remove(txId);
        }
    }

    /** Ends a transaction that leaves no row version behind: a rolled back one or one that only read. */
    public void markAborted(long txId) {
        synchronized (lock) {
            activeTxIds.remove(txId);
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

    /** @return the next transaction id that will be assigned (strictly greater than every currently active txId) */
    public long currentNextTxId() {
        synchronized (lock) {
            return nextTxId;
        }
    }

    /** @return lowest txId that might still be needed by any active transaction or snapshot */
    public long safeGcHorizon() {
        synchronized (lock) {
            long horizon = nextTxId;
            if (!activeTxIds.isEmpty()) {
                horizon = Math.min(horizon, activeTxIds.first());
            }
            if (!snapshotXmins.isEmpty()) {
                horizon = Math.min(horizon, snapshotXmins.firstKey());
            }
            return horizon;
        }
    }

    /** @return true when every snapshot in use sees the changes of txId, which must have committed before this call */
    public boolean isVisibleToAllSnapshots(long txId) {
        synchronized (lock) {
            for (Snapshot snapshot : liveSnapshots) {
                if (!snapshot.isVisible(txId)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** Read-only snapshot of transaction manager state for live monitoring. */
    public record TxStats(
            List<Long> activeTxIds,
            int openSnapshotCount,
            int trackedCommitCount,
            long nextTxId,
            long safeGcHorizon,
            long prunedHorizon
    ) {
    }

    public TxStats inspect() {
        synchronized (lock) {
            long horizon = nextTxId;
            if (!activeTxIds.isEmpty()) {
                horizon = Math.min(horizon, activeTxIds.first());
            }
            if (!snapshotXmins.isEmpty()) {
                horizon = Math.min(horizon, snapshotXmins.firstKey());
            }
            return new TxStats(
                    new ArrayList<>(activeTxIds),
                    liveSnapshots.size(),
                    committedTxIds.size(),
                    nextTxId,
                    horizon,
                    prunedHorizon
            );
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
