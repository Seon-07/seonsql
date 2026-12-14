package com.seonsql.catalog;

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
}
