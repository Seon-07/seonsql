package com.seon.seonsql.catalog;

public final class SequenceMetadata {
    private final String name;
    private long nextValue;
    private final long incrementBy;

    public SequenceMetadata(String name, long startWith, long incrementBy) {
        this.name = name;
        this.nextValue = startWith;
        this.incrementBy = incrementBy;
    }

    public String getName() {
        return name;
    }

    public synchronized long currentNextValue() {
        return nextValue;
    }

    public long getIncrementBy() {
        return incrementBy;
    }

    public synchronized long nextVal() {
        long val = nextValue;
        nextValue += incrementBy;
        return val;
    }

    /** Advances nextValue monotonically in the direction of incrementBy (used by WAL recovery). */
    public synchronized void advanceTo(long targetNextValue) {
        if (incrementBy > 0 ? targetNextValue > nextValue : targetNextValue < nextValue) {
            nextValue = targetNextValue;
        }
    }
}
