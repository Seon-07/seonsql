package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.Value;

import java.util.Arrays;
import java.util.function.IntFunction;

/** Entries of a leaf in order, 6 bytes each or less: the tag of the key and the place of the row. The key stays in the row. */
final class Leaf extends BPlusTree.Node {
    private static final int SLOT_BITS = 10;
    private static final int NOWHERE = -2;

    private int count;
    /** Where the latest entry went in, to notice entries that arrive in order. */
    private short lastAdded = NOWHERE;
    /** Percentage of entries that the tags told apart from the one before when they were chosen. */
    private byte settled = 100;
    private LeafTags tags;
    private long base;
    private byte shift;
    /** Tag of the first entry while values is null; the tags go up by one from there. */
    private char firstTag;
    private char[] values = new char[0];
    /** The place of every entry; when isInRuns, of the first one of each run of places that go up by one, then where the runs start. */
    private int[] rids = new int[0];
    private boolean isInRuns;
    /** Upper bits of the places in rids, null while all pages are within the first 16 GB. */
    private char[] ridHighs;

    /** Leaf of entries whose ranks and orders are known. */
    static Leaf of(LeafTags tags, byte[] ranks, long[] orders, long[] places, int count) {
        Leaf leaf = new Leaf();
        long low = Long.MAX_VALUE;
        long high = Long.MIN_VALUE;
        for (int i = 0; i < count; i++) {
            if (ranks[i] == LeafTags.ORDERED) {
                low = Math.min(low, orders[i]);
                high = Math.max(high, orders[i]);
            }
        }
        leaf.tags = tags;
        leaf.shift = (byte) LeafTags.shiftFor(low, high);
        leaf.base = LeafTags.baseFor(low, high, leaf.shift);
        leaf.values = new char[count];
        leaf.rids = new int[count];
        for (int i = 0; i < count; i++) {
            int rank = ranks[i];
            // ABOVE does not fit a byte
            int tag = rank < 0 ? LeafTags.ABOVE : rank;
            if (rank == LeafTags.ORDERED) {
                tag = LeafTags.tagOf(orders[i], leaf.base, leaf.shift, LeafTags.ABOVE);
            }
            leaf.add(i, tag, places[i]);
        }
        leaf.lastAdded = NOWHERE;
        return leaf;
    }

    /** A real slot number is below 1024. FRONT and BACK stay above and below every real place. */
    static long pack(RecordId rid) {
        return (long) rid.pageId() << SLOT_BITS | rid.slotId();
    }

    static RecordId unpack(long place) {
        return new RecordId((int) (place >>> SLOT_BITS), (int) place & (1 << SLOT_BITS) - 1);
    }

    int size() {
        return count;
    }

    int tagAt(int i) {
        return values == null ? firstTag + i : values[i];
    }

    long ridAt(int i) {
        int at = i;
        int step = 0;
        if (isInRuns) {
            int runs = rids.length / 2;
            at = runs - 1;
            while (rids[runs + at] > i) {
                at--;
            }
            step = i - rids[runs + at];
        }
        return ((ridHighs == null ? 0 : (long) ridHighs[at] << 32) | rids[at] & 0xFFFF_FFFFL) + step;
    }

    /** Makes regular entries take less memory until the next change. Only for a leaf whose arrays have no room left. */
    void compact() {
        int regular = 1;
        while (regular < count && tagAt(regular) == tagAt(0) + regular) {
            regular++;
        }
        if (regular == count) {
            firstTag = (char) tagAt(0);
            values = null;
        }
        // more runs would slow down ordered reads, and rows that wide gain little
        int[] starts = new int[count / 16];
        int runs = 0;
        long expected = -1;
        for (int i = 0; i < count; i++) {
            long place = ridAt(i);
            if (place != expected) {
                if (runs == starts.length) {
                    return;
                }
                starts[runs++] = i;
            }
            expected = place + 1;
        }
        int[] places = new int[2 * runs];
        char[] highs = ridHighs == null ? null : new char[runs];
        for (int run = 0; run < runs; run++) {
            long place = ridAt(starts[run]);
            places[run] = (int) place;
            places[runs + run] = starts[run];
            if (highs != null) {
                highs[run] = (char) (place >>> 32);
            }
        }
        rids = places;
        ridHighs = highs;
        isInRuns = true;
    }

    /** Undoes compact; every change of the entries needs this first. */
    private void expand() {
        if (values == null) {
            values = new char[count];
            for (int i = 0; i < count; i++) {
                values[i] = (char) (firstTag + i);
            }
        }
        if (isInRuns) {
            int[] places = new int[count];
            char[] highs = ridHighs == null ? null : new char[count];
            for (int i = 0; i < count; i++) {
                long place = ridAt(i);
                places[i] = (int) place;
                if (highs != null) {
                    highs[i] = (char) (place >>> 32);
                }
            }
            rids = places;
            ridHighs = highs;
            isInRuns = false;
        }
    }

    /** @return number of entries with a smaller tag */
    private int countBelow(int tag) {
        return values == null ? Math.clamp(tag - firstTag, 0, count) : LeafTags.countBelow(values, count, tag);
    }

    LeafTags tags() {
        return tags;
    }

    Probe probe(IndexKey key, KeyReader reader) {
        return new Probe(key, reader);
    }

    /** @return index of the entry, or -1; reads no row because a place is in a tree only once */
    int find(IndexKey key, RecordId rid) {
        Probe probe = new Probe(key, null);
        long place = pack(rid);
        for (int i = probe.from; i < probe.to; i++) {
            if (ridAt(i) == place) {
                return i;
            }
        }
        return -1;
    }

    /** Makes the tags fit the first key of an empty leaf, or a key of an unexpected type. */
    void prepareFor(IndexKey key) {
        if (count == 0) {
            retag(LeafTags.choose(new IndexKey[] {key}, tags));
        } else if (tags.rankOf(key) == LeafTags.UNKNOWN) {
            expand();
            tags = tags.withoutOrder();
            for (int i = 0; i < count; i++) {
                values[i] = values[i] > LeafTags.NULL ? LeafTags.ABOVE : values[i];
            }
        }
    }

    void add(int pos, IndexKey key, RecordId rid) {
        add(pos, tags.tagOf(key, base, shift), pack(rid));
    }

    private void add(int pos, int tag, long place) {
        expand();
        if (count == values.length) {
            resize(count + 1 + count / 8);
        }
        int high = (int) (place >>> 32);
        if (high != 0 && ridHighs == null) {
            ridHighs = new char[values.length];
        }
        System.arraycopy(values, pos, values, pos + 1, count - pos);
        System.arraycopy(rids, pos, rids, pos + 1, count - pos);
        values[pos] = (char) tag;
        rids[pos] = (int) place;
        if (ridHighs != null) {
            System.arraycopy(ridHighs, pos, ridHighs, pos + 1, count - pos);
            ridHighs[pos] = (char) high;
        }
        count++;
        lastAdded = (short) pos;
    }

    void remove(int pos) {
        expand();
        count--;
        System.arraycopy(values, pos + 1, values, pos, count - pos);
        System.arraycopy(rids, pos + 1, rids, pos, count - pos);
        if (ridHighs != null) {
            System.arraycopy(ridHighs, pos + 1, ridHighs, pos, count - pos);
        }
        lastAdded = NOWHERE;
        if (values.length > 2 * count + 8) {
            resize(count + count / 8);
        }
    }

    private void resize(int length) {
        values = Arrays.copyOf(values, length);
        rids = Arrays.copyOf(rids, length);
        ridHighs = ridHighs == null ? null : Arrays.copyOf(ridHighs, length);
    }

    /**
     * @param pos where an entry is about to go into this full leaf
     * @return number of entries, the new one included, to leave in this leaf; the rest move to a new leaf behind it
     */
    int splitPoint(int pos) {
        // a run of ordered inserts gets a leaf without the entries it runs toward, or they would fill every new leaf again
        if (pos < count && continuesUp(pos)) {
            return pos + 1;
        }
        return pos == 0 || pos == count || pos == lastAdded ? Math.max(1, pos) : (count + 1) / 2;
    }

    boolean continuesUp(int pos) {
        return pos == lastAdded + 1;
    }

    /** Compacts this leaf when nothing moves: a run of ordered inserts leaves it behind full. */
    Leaf moveTail(int from) {
        expand();
        Leaf right = new Leaf();
        right.tags = tags;
        right.base = base;
        right.shift = shift;
        right.settled = settled;
        right.values = Arrays.copyOfRange(values, from, count);
        right.rids = Arrays.copyOfRange(rids, from, count);
        right.ridHighs = ridHighs == null ? null : Arrays.copyOfRange(ridHighs, from, count);
        right.count = count - from;
        count = from;
        resize(count);
        lastAdded = NOWHERE;
        if (right.count == 0) {
            compact();
        }
        return right;
    }

    /** Keeps the kind of tags and moves the base to key; for a leaf without entries that will grow upward. */
    void startAt(IndexKey key) {
        tags = tags.startingAt(key);
        settled = 100;
        if (tags.rankOf(key) == LeafTags.ORDERED) {
            base = LeafTags.baseBelow(tags.orderOf(key), 4096, shift);
        }
    }

    /**
     * Takes over the entries of the next leaf.
     * @param reader reads only rows in memory
     * @return false when a row is not in memory; nothing has changed then
     */
    boolean append(Leaf next, KeyReader reader) {
        LeafTags.Fit fit = null;
        if (tags != next.tags || base != next.base || shift != next.shift) {
            IndexKey[] keys = new IndexKey[count + next.count];
            for (int i = 0; i < keys.length; i++) {
                keys[i] = reader.readCached(unpack(i < count ? ridAt(i) : next.ridAt(i - count)));
                if (keys[i] == null) {
                    return false;
                }
            }
            fit = LeafTags.choose(keys, tags);
        }
        expand();
        resize(count + next.count);
        for (int i = 0; i < next.count; i++) {
            add(count, next.tagAt(i), next.ridAt(i));
        }
        lastAdded = NOWHERE;
        if (fit != null) {
            retag(fit);
        }
        return true;
    }

    private void retag(LeafTags.Fit fit) {
        expand();
        tags = fit.tags();
        base = fit.base();
        shift = (byte) fit.shift();
        settled = (byte) (100 * fit.settled() / fit.values().length);
        System.arraycopy(fit.values(), 0, values, 0, count);
    }

    /**
     * Chooses other tags when many more keys share one than right after the last choice.
     * @param keyAt gives the key of an entry, or null to give up
     * @param hint tags to prefer when no others are better
     * @return true when the tags are new
     */
    boolean spread(int keyLength, IntFunction<IndexKey> keyAt, LeafTags hint) {
        int shared = 0;
        int run = 1;
        int longest = 1;
        int end = 0;
        for (int i = 1; i < count; i++) {
            if (tagAt(i) != tagAt(i - 1) || tags.isDecisive(keyLength, tagAt(i), base, shift)) {
                run = 1;
                continue;
            }
            shared++;
            run++;
            if (run > longest) {
                longest = run;
                end = i;
            }
        }
        // what the last choice could not tell apart, another one cannot either, unless few enough leading values are left
        int told = count - shared;
        int known = LeafTags.mostKnown(count);
        if (told * 800 >= 7 * settled * count && (told > known || settled * count <= 100 * known)) {
            return false;
        }
        IndexKey first = keyAt.apply(end - longest + 1);
        IndexKey last = first == null ? null : keyAt.apply(end);
        if (last == null) {
            return false;
        }
        Value value = last.getValues()[keyLength - 1];
        if (first.compareTo(last) == 0 && !value.isNull() && !LeafTags.isExact(value.getType())) {
            return false;
        }
        if (told > known && needKnownValues(keyAt)) {
            return false;
        }
        IndexKey[] keys = new IndexKey[count];
        for (int i = 0; i < count; i++) {
            keys[i] = keyAt.apply(i);
            if (keys[i] == null) {
                return false;
            }
        }
        retag(LeafTags.choose(keys, hint));
        return true;
    }

    /** Looks at a few of the tags that entries share, which is much less than to read the whole leaf. */
    private boolean needKnownValues(IntFunction<IndexKey> keyAt) {
        for (int i = count / 8; i < count; i += Math.max(1, count / 4)) {
            int first = countBelow(tagAt(i));
            int last = countBelow(tagAt(i) + 1) - 1;
            if (first < last) {
                IndexKey a = keyAt.apply(first);
                IndexKey b = keyAt.apply(last);
                if (a == null || b == null || !tags.needsKnownValue(a, b)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Compares entries with a key, or with the leading values of one, and reads a row only when the tags do not tell. */
    final class Probe {
        private final IndexKey key;
        private final KeyReader reader;
        private final int lowTag;
        private final int highTag;
        /** Entries with these tags are equal for sure. */
        private final int lowEqual;
        private final int highEqual;
        /** The entries with tags from lowTag to highTag. */
        private final int from;
        private final int to;
        private int seenAt = -1;
        private int seen;

        private Probe(IndexKey key, KeyReader reader) {
            this.key = key;
            this.reader = reader;
            int tag = tags == null ? LeafTags.UNKNOWN : tags.tagOf(key, base, shift);
            lowTag = Math.max(tag, 0);
            if (tag == LeafTags.LEADING) {
                highTag = LeafTags.ABOVE;
                lowEqual = LeafTags.NULL;
                highEqual = LeafTags.ABOVE - 1;
            } else if (tag >= 0 && tags.isPartial(key.getValues().length)) {
                highTag = tags.tagOf(key, base, shift, true);
                boolean isWhole = tags.isWhole(key, base, shift);
                boolean isSure = lowTag == highTag && tags.isDecisive(key.getValues().length, tag, base, shift);
                // otherwise the tags at both ends may belong to other keys too
                lowEqual = isWhole ? Math.max(lowTag, LeafTags.ORDERED) : isSure ? tag : lowTag + 1;
                highEqual = isWhole ? Math.min(highTag, LeafTags.ABOVE - 1) : isSure ? tag : highTag - 1;
            } else {
                highTag = tag < 0 ? LeafTags.ABOVE : tag;
                boolean isSure = tag >= 0 && tags.isDecisive(key.getValues().length, tag, base, shift);
                lowEqual = isSure ? tag : 1;
                highEqual = isSure ? tag : 0;
            }
            from = countBelow(lowTag);
            to = values == null ? countBelow(highTag + 1) : LeafTags.countUpTo(values, from, count, highTag);
        }

        boolean isFor(Leaf leaf, IndexKey other) {
            return leaf == Leaf.this && other == key;
        }

        int compare(int i) {
            int tag = tagAt(i);
            if (tag < lowTag || tag > highTag) {
                return tag < lowTag ? -1 : 1;
            }
            if (tag >= lowEqual && tag <= highEqual) {
                return 0;
            }
            if (seenAt != i) {
                seen = reader.compare(unpack(ridAt(i)), key);
                seenAt = i;
            }
            return seen;
        }

        /** @return number of entries before (key, place), which counts itself only when isInclusive */
        int countUpTo(long place, boolean isInclusive) {
            int lo = from;
            int hi = to;
            // entries that share a tag mostly share the key too: look for the place alone first, then check both sides
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (isPlaceBefore(mid, place, isInclusive)) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            if (lo > from && !isBefore(lo - 1, place, isInclusive)) {
                hi = lo - 1;
                lo = from;
            } else if (lo < to && isBefore(lo, place, isInclusive)) {
                lo++;
                hi = to;
            } else {
                return lo;
            }
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (isBefore(mid, place, isInclusive)) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        private boolean isBefore(int i, long place, boolean isInclusive) {
            int cmp = compare(i);
            return cmp < 0 || (cmp == 0 && isPlaceBefore(i, place, isInclusive));
        }

        private boolean isPlaceBefore(int i, long place, boolean isInclusive) {
            return ridAt(i) > place || (isInclusive && ridAt(i) == place);
        }
    }
}
