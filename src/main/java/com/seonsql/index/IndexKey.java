package com.seonsql.index;

import com.seonsql.type.Value;

import java.util.Arrays;

public final class IndexKey implements Comparable<IndexKey> {
    private final Value[] values;

    public IndexKey(Value... values) {
        this.values = values;
    }

    public Value[] getValues() {
        return values;
    }

    public Value first() {
        return values[0];
    }

    public boolean hasNull() {
        for (Value v : values) {
            if (v == null || v.isNull()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public int compareTo(IndexKey other) {
        int len = Math.min(this.values.length, other.values.length);
        for (int i = 0; i < len; i++) {
            int cmp = this.values[i].compareTo(other.values[i]);
            if (cmp != 0) {
                return cmp;
            }
        }
        return Integer.compare(this.values.length, other.values.length);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IndexKey other)) {
            return false;
        }
        return compareTo(other) == 0;
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(values);
    }

    @Override
    public String toString() {
        return Arrays.toString(values);
    }
}
