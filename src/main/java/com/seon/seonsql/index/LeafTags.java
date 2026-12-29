package com.seon.seonsql.index;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Value;

import java.util.Arrays;
import java.util.TreeSet;

/**
 * Turns a key into a 2-byte tag that never contradicts compareTo: a smaller tag means a smaller key, equal keys have
 * equal tags, and different keys may share a tag. Many leaves use one instance, each with its own base and shift.
 */
final class LeafTags {
    /** The leading values are below those of the leaf. */
    static final int BELOW = 0;
    static final int NULL = 1;
    /** Below the base, but not NULL. */
    private static final int LOW = 2;
    /** Tag of the base; as a rank it says that the order decides. */
    static final int ORDERED = 3;
    static final int ABOVE = 65_535;
    /** The value is of another type than the column. */
    static final int UNKNOWN = -1;
    /** The key ends before the column and equals the leading values. */
    static final int LEADING = -2;
    private static final Value[] NO_VALUES = {};

    /** Characters that text is packed into 64 bits with; others drop to the next lower one. */
    private enum Alphabet {
        LOWER_HEX(4, '0'),
        UPPER_HEX(4, '0'),
        LATIN(8, '\0'),
        ANY(16, '\0');

        final int bits;
        final char first;

        Alphabet(int bits, char first) {
            this.bits = bits;
            this.first = first;
        }

        /** @return digit of c, or the complement of the digit below when c is not in the alphabet */
        int digitOf(char c) {
            if (this == ANY) {
                return c;
            }
            if (this == LATIN) {
                return c <= 255 ? c : ~255;
            }
            if (c <= '9') {
                return c - '0';
            }
            char a = this == LOWER_HEX ? 'a' : 'A';
            if (c < a) {
                return ~9;
            }
            return c <= a + 5 ? c - a + 10 : ~15;
        }
    }

    /** First column whose values differ inside the leaf. */
    private final int column;
    /** The values before the column, or none when these tags are the next ones of others. */
    private final Value[] lead;
    /** Null when the tag only tells NULL from the rest. */
    private final DataType type;
    /** Digits a DECIMAL keeps. */
    private final int scale;
    private final String prefix;
    private final Alphabet alphabet;
    /** Null when the tag tells nothing about the columns behind. */
    private final Next next;

    private LeafTags(int column, Value[] lead, DataType type, int scale, String prefix, Alphabet alphabet, Next next) {
        this.column = column;
        this.lead = lead;
        this.type = type;
        this.scale = scale;
        this.prefix = prefix;
        this.alphabet = alphabet;
        this.next = next;
    }

    /**
     * Puts the tag of the next column into the lower bits of the order, behind the number of the value in the column.
     * @param known the values that have a number of their own, with one in between for all others; null for integers,
     *              which are their own numbers, so that all leaves can share the tags
     */
    private record Next(LeafTags tags, long base, int shift, int bits, Value[] known) {
        static Next of(Fit fit, Value[] known) {
            int low = ABOVE;
            int high = 0;
            for (char tag : fit.values) {
                if (tag >= ORDERED && tag < ABOVE) {
                    low = Math.min(low, tag);
                    high = Math.max(high, tag);
                }
            }
            int used = Math.max(0, high - low);
            // few bits for few values, or the numbers in front would not fit the tag beside them; half of the tags stay free
            int bits = Math.min(16, 32 - Integer.numberOfLeadingZeros(2 * used + 6));
            long lowest = low > high ? 0 : fit.base + ((long) (low - ORDERED) << fit.shift);
            return new Next(fit.tags, baseBelow(lowest, ((1 << bits) - 2 - ORDERED - used) / 2, fit.shift), fit.shift, bits, known);
        }

        int highest() {
            return (1 << bits) - 1;
        }

        /** @return number of the value, or a number that keys with other values may have too, as ~number */
        long numberOf(Value v) {
            if (known == null) {
                return v.toOrderedLong(0);
            }
            int at = Arrays.binarySearch(known, v);
            return at < 0 ? ~(2L * ~at) : 2L * at + 1;
        }

        int tagOf(IndexKey key, boolean isHigh) {
            if (key.getValues().length <= tags.column) {
                return isHigh ? highest() : BELOW;
            }
            int rank = tags.rankOf(key);
            return rank == ORDERED ? LeafTags.tagOf(tags.orderOf(key, isHigh), base, shift, highest()) : Math.min(rank, highest());
        }

        /** @return the same for a range that includes order, or null when that is almost everything */
        Next reaching(long order) {
            Next wider = this;
            while (wider.shift < 48) {
                int tag = LeafTags.tagOf(order, wider.base, wider.shift, wider.highest());
                if (tag > LOW && tag < wider.highest()) {
                    return wider;
                }
                int moreBits = Math.min(16, wider.bits + 1);
                int moreShift = wider.shift + 1 - (moreBits - wider.bits);
                long lower = tag > LOW ? wider.base : stepsBelow(wider.base, 1L << moreBits - 2, moreShift);
                wider = new Next(tags, lower, moreShift, moreBits, known);
            }
            return null;
        }
    }

    /**
     * @param values  tags of the keys the fit was made for
     * @param settled number of keys whose tag tells how they compare with the key before
     */
    record Fit(LeafTags tags, long base, int shift, char[] values, int settled) {
    }

    /**
     * Finds the tags that settle the most keys without a look at their rows.
     * @param keys sorted, at least one
     * @param hint tags to prefer when no others are better, or null
     */
    static Fit choose(IndexKey[] keys, LeafTags hint) {
        return choose(keys, hint, mostKnown(keys.length));
    }

    /** @return number of leading values that the tags of so many keys may keep to tell the next column too */
    static int mostKnown(int count) {
        return Math.max(2, count / 16);
    }

    private static Fit choose(IndexKey[] keys, LeafTags hint, int mostKnown) {
        Value[] first = keys[0].getValues();
        Value[] last = keys[keys.length - 1].getValues();
        int column = 0;
        while (column < first.length - 1 && first[column].compareTo(last[column]) == 0) {
            column++;
        }
        return choose(keys, column, Arrays.copyOf(first, column), hint == null ? null : hint.fit(keys), mostKnown);
    }

    /**
     * Finds tags for many keys of which only some are here. Values that the others may have are not known then, and
     * leading values repeat more often among all keys than among these.
     */
    static LeafTags forSample(IndexKey[] keys) {
        LeafTags tags = choose(keys, null, 0).tags;
        if (tags.next != null || !isExact(tags.type) || tags.column + 1 == keys[0].getValues().length) {
            return tags;
        }
        Next next = Next.of(choose(keys, tags.column + 1, NO_VALUES, null, 0), null);
        return new LeafTags(tags.column, tags.lead, tags.type, 0, "", null, next);
    }

    private static Fit choose(IndexKey[] keys, int column, Value[] lead, Fit hint, int mostKnown) {
        DataType type = null;
        String prefix = "";
        int scale = 0;
        for (IndexKey key : keys) {
            Value v = key.getValues()[column];
            if (v.isNull()) {
                continue;
            }
            if (isText(v.getType())) {
                prefix = type == null ? v.toOrderedText() : commonPrefix(prefix, v.toOrderedText());
            } else if (v.getType() == DataType.DECIMAL) {
                scale = Math.max(scale, Math.min(18, v.asBigDecimal().scale()));
            }
            type = v.getType();
        }
        Fit best = hint;
        if (type == DataType.VARCHAR) {
            for (Alphabet alphabet : Alphabet.values()) {
                best = better(best, new LeafTags(column, lead, type, 0, prefix, alphabet, null).fit(keys));
            }
        } else if (type == DataType.BINARY) {
            best = better(best, new LeafTags(column, lead, type, 0, prefix, Alphabet.LATIN, null).fit(keys));
        } else if (type != null) {
            best = better(best, new LeafTags(column, lead, type, scale, "", null, null).fit(keys));
        }
        best = better(best, new LeafTags(column, lead, null, 0, "", null, null).fit(keys));
        if (type == null || best.settled == keys.length || column + 1 == keys[0].getValues().length) {
            return best;
        }
        Fit rest = choose(keys, column + 1, NO_VALUES, null, mostKnown);
        if (isExact(type)) {
            best = better(best, new LeafTags(column, lead, type, 0, "", null, Next.of(rest, null)).fit(keys));
        }
        Value[] known = best.settled == keys.length ? null : valuesOf(keys, column, mostKnown);
        return known == null ? best : better(best, new LeafTags(column, lead, type, 0, "", null, Next.of(rest, known)).fit(keys));
    }

    /** Tags with a next column take more memory unless leaves share them, so they have to be clearly better. */
    private static Fit better(Fit best, Fit fit) {
        if (best == null || fit == null) {
            return best == null ? fit : best;
        }
        boolean hasNext = best.tags.next != null || fit.tags.next != null;
        return fit.settled - best.settled > (hasNext ? fit.settled / 8 : 0) ? fit : best;
    }

    /** @return the values of a column in order, without NULL, or null when there are more than most */
    private static Value[] valuesOf(IndexKey[] keys, int column, int most) {
        TreeSet<Value> values = new TreeSet<>();
        for (IndexKey key : keys) {
            if (!key.getValues()[column].isNull() && values.add(key.getValues()[column]) && values.size() > most) {
                return null;
            }
        }
        return values.toArray(NO_VALUES);
    }

    private static String commonPrefix(String a, String b) {
        int length = 0;
        while (length < a.length() && length < b.length() && a.charAt(length) == b.charAt(length)) {
            length++;
        }
        return a.substring(0, length);
    }

    /** @return null when a key has a value of another type */
    private Fit fit(IndexKey[] keys) {
        long low = Long.MAX_VALUE;
        long high = Long.MIN_VALUE;
        for (IndexKey key : keys) {
            int rank = rankOf(key);
            if (rank == UNKNOWN) {
                return null;
            }
            if (rank == ORDERED) {
                long order = orderOf(key);
                low = Math.min(low, order);
                high = Math.max(high, order);
            }
        }
        int shift = shiftFor(low, high);
        long base = baseFor(low, high, shift);
        char[] values = new char[keys.length];
        int settled = 0;
        for (int i = 0; i < keys.length; i++) {
            values[i] = (char) tagOf(keys[i], base, shift);
            if (i == 0 || values[i] != values[i - 1] || isDecisive(keys[i].getValues().length, values[i], base, shift)) {
                settled++;
            }
        }
        return new Fit(this, base, shift, values, settled);
    }

    /** @return bits to drop so that the orders from low to high take up half of the tags at most */
    static int shiftFor(long low, long high) {
        return low > high ? 0 : Math.max(0, 49 - Long.numberOfLeadingZeros(high - low));
    }

    /** @return base that leaves the same room below low and above high */
    static long baseFor(long low, long high, int shift) {
        return low > high ? 0 : baseBelow(low, (ABOVE - ORDERED - 1 - ((high - low) >>> shift)) / 2, shift);
    }

    /** @return a multiple of the step, so that a tag never belongs to two numbers in front of a next column */
    static long baseBelow(long low, long room, int shift) {
        return stepsBelow(low, room, shift) & -1L << shift;
    }

    private static long stepsBelow(long low, long steps, int shift) {
        long below = (low - Long.MIN_VALUE) >>> shift;
        // without a shift the distance may need all 64 bits
        return low - ((below < 0 ? steps : Math.min(steps, below)) << shift);
    }

    /** @return ORDERED when orderOf decides, the tag itself when it does not, or UNKNOWN or LEADING */
    int rankOf(IndexKey key) {
        Value[] values = key.getValues();
        for (int i = 0; i < lead.length && i < values.length; i++) {
            int cmp = values[i].compareTo(lead[i]);
            if (cmp != 0) {
                return cmp < 0 ? BELOW : ABOVE;
            }
        }
        if (values.length <= column) {
            return LEADING;
        }
        Value v = values[column];
        if (v.isNull()) {
            return NULL;
        }
        if (type == null) {
            return ABOVE;
        }
        return isOfType(v) && (next == null || next.tags.areOfType(values)) ? ORDERED : UNKNOWN;
    }

    private boolean areOfType(Value[] values) {
        return values.length <= column || type == null
                || ((values[column].isNull() || isOfType(values[column])) && (next == null || next.tags.areOfType(values)));
    }

    private boolean isOfType(Value v) {
        DataType other = v.getType();
        return other == type || (type == DataType.BIGINT && other == DataType.INT) || (type == DataType.INT && other == DataType.BIGINT);
    }

    /** Keeps the order of the keys whose rank is ORDERED; different keys may have the same one. */
    long orderOf(IndexKey key) {
        return next == null && !isText(type) ? key.getValues()[column].toOrderedLong(scale) : orderOf(key, false);
    }

    /** @param isHigh for a key that ends before the next column: the highest order of all that start with it, not the lowest */
    private long orderOf(IndexKey key, boolean isHigh) {
        Value v = key.getValues()[column];
        if (next != null) {
            long number = next.numberOf(v);
            boolean isShared = next.known != null && number < 0;
            number = isShared ? ~number : number;
            if (isTooLong(number)) {
                return number < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
            }
            return number << next.bits | (isShared ? BELOW : next.tagOf(key, isHigh));
        }
        if (!isText(type)) {
            return v.toOrderedLong(scale);
        }
        String s = v.toOrderedText();
        if (!s.startsWith(prefix)) {
            return s.compareTo(prefix) < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return pack(s, 0) ^ Long.MIN_VALUE;
    }

    /** @param rest packed characters that follow those of s */
    private long pack(String s, long rest) {
        long packed = 0;
        int at = prefix.length();
        int left = 64;
        for (; left > 0 && at < s.length(); at++) {
            left -= alphabet.bits;
            char c = s.charAt(at);
            if (c < alphabet.first) {
                return packed;
            }
            int digit = alphabet.digitOf(c);
            if (digit < 0) {
                return packed | (long) ~digit << left | (1L << left) - 1;
            }
            packed |= (long) digit << left;
        }
        return left > 0 ? packed | rest >>> 64 - left : packed;
    }

    /** @return these tags, or others that keep more keys apart from this one; its rank is ORDERED and no value is known */
    LeafTags reaching(IndexKey key) {
        if (next == null && !isText(type)) {
            return this;
        }
        Value v = key.getValues()[column];
        if (next != null) {
            long number = v.toOrderedLong(0);
            if (isTooLong(number)) {
                return new LeafTags(column, lead, type, scale, prefix, alphabet, null);
            }
            LeafTags rest = next.tags;
            if (isText(rest.type) || rest.next != null || rest.rankOf(key) != ORDERED) {
                return this;
            }
            Next wider = next.reaching(rest.orderOf(key));
            return wider == next ? this : new LeafTags(column, lead, type, scale, prefix, alphabet, wider);
        }
        String text = v.toOrderedText();
        if (text.startsWith(prefix)) {
            return this;
        }
        return new LeafTags(column, lead, type, scale, commonPrefix(prefix, text), alphabet, null);
    }

    /** @return the order here of a key whose order was this in narrower, the tags that reaching made these from */
    long orderFrom(LeafTags narrower, long order) {
        Next before = narrower.next;
        if (before == null) {
            return pack(narrower.prefix, order ^ Long.MIN_VALUE) ^ Long.MIN_VALUE;
        }
        long number = order >> before.bits;
        if (next == null) {
            return number;
        }
        int rest = (int) order & before.highest();
        if (rest >= ORDERED) {
            long above = ((long) (rest - ORDERED) << before.shift) + before.base - next.base;
            rest = ORDERED + (int) (above >>> next.shift);
        }
        return number << next.bits | rest;
    }

    int tagOf(IndexKey key, long base, int shift) {
        return tagOf(key, base, shift, false);
    }

    /** @param isHigh for a partial key: the highest tag of all that start with it, not the lowest */
    int tagOf(IndexKey key, long base, int shift, boolean isHigh) {
        int rank = rankOf(key);
        return rank == ORDERED ? tagOf(orderOf(key, isHigh), base, shift, ABOVE) : rank;
    }

    /** @return true when a key of this length ends inside the columns of the tag */
    boolean isPartial(int keyLength) {
        return next != null && keyLength > column && (keyLength == column + 1 || next.tags.isPartial(keyLength));
    }

    /** @return true when the tags of a partial key, but for LOW and ABOVE, belong to no key that starts with another one */
    boolean isWhole(IndexKey key, long base, int shift) {
        return key.getValues().length == column + 1 && shift <= next.bits && (base & (1L << shift) - 1) == 0
                // the value has a number of its own
                && rankOf(key) == ORDERED && orderOf(key, true) - orderOf(key, false) == next.highest();
    }

    /** @return true when no tags tell the keys, which share one, apart but those that know the values of the leaf */
    boolean needsKnownValue(IndexKey a, IndexKey b) {
        if (next != null || type == null || column + 1 == a.getValues().length || rankOf(a) != ORDERED || rankOf(b) != ORDERED) {
            return false;
        }
        Value v = a.getValues()[column];
        return v.compareTo(b.getValues()[column]) == 0 && !(isExact(type) && !isTooLong(v.toOrderedLong(0)));
    }

    /** The limit is the same for any number of bits behind the number, so that these can grow. */
    private static boolean isTooLong(long number) {
        return number << 16 >> 16 != number;
    }

    /** @return true when the tags know no values, so that they may suit other leaves too */
    boolean isForAnyLeaf() {
        return next == null || next.known == null;
    }

    /** @param highest tag of all orders that are too high for one of their own */
    static int tagOf(long order, long base, int shift, int highest) {
        if (order < base) {
            return LOW;
        }
        long step = (order - base) >>> shift;
        return step < 0 || step >= highest - ORDERED ? highest : ORDERED + (int) step;
    }

    /** @return how many of the first count tags, which are in order, are smaller than tag */
    static int countBelow(char[] tags, int count, int tag) {
        return countBelow(tags, 0, count, tag);
    }

    /** @return how many are not above tag, when those before from are below it; quick when few have the tag itself */
    static int countUpTo(char[] tags, int from, int count, int tag) {
        int lo = from;
        int hi = from;
        for (int step = 1; hi < count && tags[hi] <= tag; step *= 2) {
            lo = hi + 1;
            hi += step;
        }
        return countBelow(tags, lo, Math.min(hi, count), tag + 1);
    }

    private static int countBelow(char[] tags, int from, int to, int tag) {
        int lo = from;
        int hi = to;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (tags[mid] < tag) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /** @return true when two keys with this tag are equal in their first keyLength values without looking at a row */
    boolean isDecisive(int keyLength, int tag, long base, int shift) {
        if (tag == NULL) {
            return keyLength == column + 1;
        }
        if (shift != 0 || tag < ORDERED || tag >= ABOVE) {
            return false;
        }
        if (next == null) {
            return keyLength == column + 1 && isExact(type);
        }
        int rest = (int) (base + tag - ORDERED) & next.highest();
        return rest != next.highest() && next.tags.isDecisive(keyLength, rest, next.base, next.shift);
    }

    /** @return true when orderOf loses nothing */
    static boolean isExact(DataType type) {
        return type == DataType.INT || type == DataType.BIGINT || type == DataType.DATE || type == DataType.BOOLEAN
                || type == DataType.TIME;
    }

    /** @return true when the order is packed from the characters of toOrderedText */
    private static boolean isText(DataType type) {
        return type == DataType.VARCHAR || type == DataType.BINARY;
    }

    /** @return tags of the same kind for a new last leaf that starts with key */
    LeafTags startingAt(IndexKey key) {
        if (next != null && next.known != null) {
            // most of the known values are behind for good
            return next.tags.startingAt(key);
        }
        int rank = rankOf(key);
        Value[] values = key.getValues();
        Value v = values[column];
        boolean isLed = lead.length == column;
        if (type == null || v.isNull() || !areOfType(values)) {
            return isLed ? this : new LeafTags(column, Arrays.copyOf(values, column), null, 0, "", null, null);
        }
        String text = isText(type) ? v.toOrderedText() : "";
        if (isLed && rank == ORDERED && text.startsWith(prefix)) {
            return this;
        }
        String newPrefix = text.substring(0, Math.min(prefix.length(), text.length()));
        return new LeafTags(column, Arrays.copyOf(values, column), type, scale, newPrefix, alphabet, next);
    }

    /** @return tags that only tell NULL from the rest */
    LeafTags withoutOrder() {
        return new LeafTags(column, lead, null, 0, "", null, null);
    }
}
