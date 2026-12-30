package com.seon.seonsql.tx;

/**
 * MVCC visibility snapshot: determines which transaction ids are visible to a reader. Only its own id can still come.
 */
public final class Snapshot {
    /** 0 while its transaction has no id. Volatile because the garbage collection of another thread reads it. */
    private volatile long selfTxId;
    private final TransactionManager.View view;
    private final TransactionManager txManager;
    /** Where the transaction manager keeps it; belongs to the transaction manager. */
    private int slot;

    Snapshot(long selfTxId, TransactionManager.View view, TransactionManager txManager) {
        this.selfTxId = selfTxId;
        this.view = view;
        this.txManager = txManager;
    }

    public long selfTxId() {
        return selfTxId;
    }

    /** From here on the changes made by txId are visible: its transaction has just got this id. */
    void setSelfTxId(long txId) {
        this.selfTxId = txId;
    }

    int getSlot() {
        return slot;
    }

    void setSlot(int slot) {
        this.slot = slot;
    }

    public long xmin() {
        return view.xmin();
    }

    public long xmax() {
        return view.xmax();
    }

    boolean hasEnded(long txId) {
        return view.hasEnded(txId);
    }

    /** @return true when changes made by creatorTxId are visible under this snapshot */
    public boolean isVisible(long creatorTxId) {
        if (creatorTxId == 0L || creatorTxId == selfTxId) {
            return true;
        }
        return view.hasEnded(creatorTxId) && txManager.isCommitted(creatorTxId);
    }
}
