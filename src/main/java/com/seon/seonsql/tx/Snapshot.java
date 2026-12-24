package com.seon.seonsql.tx;

import java.util.Set;

/**
 * Immutable MVCC visibility snapshot: determines which transaction ids are visible to a reader.
 */
public final class Snapshot {
    private final long selfTxId;
    private final long xmin;
    private final long xmax;
    private final Set<Long> inFlight;
    private final TransactionManager txManager;

    Snapshot(long selfTxId, long xmin, long xmax, Set<Long> inFlight, TransactionManager txManager) {
        this.selfTxId = selfTxId;
        this.xmin = xmin;
        this.xmax = xmax;
        this.inFlight = inFlight;
        this.txManager = txManager;
    }

    public long selfTxId() {
        return selfTxId;
    }

    public long xmin() {
        return xmin;
    }

    public long xmax() {
        return xmax;
    }

    /** @return true when changes made by creatorTxId are visible under this snapshot */
    public boolean isVisible(long creatorTxId) {
        if (creatorTxId == 0L || creatorTxId == selfTxId) {
            return true;
        }
        if (creatorTxId >= xmax) {
            return false;
        }
        if (inFlight.contains(creatorTxId)) {
            return false;
        }
        return txManager.isCommitted(creatorTxId);
    }
}
