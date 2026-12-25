package com.seon.seonsql.index;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Fills an empty tree at once. Sorts by 8 bytes of every key and reads again only the rows that those leave tied, in the
 * order they were added. Rows of deleted versions must be added after all others.
 */
public final class TreeLoader {
    private static final int SAMPLE_SIZE = 1024;
    /** Most tied entries whose keys are in memory together. */
    private static final int MOST_KEYS = 4096;

    private final BPlusTree tree;
    private final KeyReader reader;
    /** The first keys, until the tags are chosen from them. */
    private final List<IndexKey> sample = new ArrayList<>();
    private LeafTags tags;
    private int keyLength;
    private byte[] ranks = new byte[SAMPLE_SIZE];
    private long[] orders = new long[SAMPLE_SIZE];
    private long[] places = new long[SAMPLE_SIZE];
    private int count;
    private int liveCount;

    private final List<Leaf> leaves = new ArrayList<>();
    private final List<IndexKey> firstKeys = new ArrayList<>();
    private final byte[] leafRanks;
    private final long[] leafOrders;
    private final long[] leafPlaces;
    /** The tags that ranked the entries of the next leaf, null when there were several. */
    private LeafTags leafTags;
    /** Keys of the entries of the next leaf, null where the row was not read again. */
    private final IndexKey[] leafKeys;
    private int leafCount;

    public TreeLoader(BPlusTree tree) {
        this.tree = tree;
        this.reader = tree.reader();
        leafRanks = new byte[tree.leafSize()];
        leafOrders = new long[tree.leafSize()];
        leafPlaces = new long[tree.leafSize()];
        leafKeys = new IndexKey[tree.leafSize()];
    }

    public void add(IndexKey key, RecordId rid) {
        addDead(key, rid);
        liveCount = count;
    }

    /** Adds the entry of a deleted row version; it goes behind the live one of the same unique key. */
    public void addDead(IndexKey key, RecordId rid) {
        if (count == places.length) {
            int length = count + count / 2;
            ranks = Arrays.copyOf(ranks, length);
            orders = Arrays.copyOf(orders, length);
            places = Arrays.copyOf(places, length);
        }
        places[count] = Leaf.pack(rid);
        tree.countNulls(key, 1);
        if (tags != null) {
            rank(null, count++, key);
            return;
        }
        sample.add(key);
        count++;
        if (count == SAMPLE_SIZE) {
            chooseTags();
        }
    }

    /** @throws com.seon.seonsql.exception.SeonSqlException 23505 when two live rows have the same unique key */
    public BPlusTree build() {
        if (count == 0) {
            return tree;
        }
        if (tags == null) {
            chooseTags();
        }
        leafTags = tags;
        int[] entries = new int[count];
        Arrays.setAll(entries, i -> i);
        appendSorted(entries, Integer.MAX_VALUE);
        flushLeaf();
        tree.install(leaves, firstKeys, count);
        // the caller may keep this loader while it builds other trees
        ranks = null;
        orders = null;
        places = null;
        return tree;
    }

    /** @param fewer number of tied entries from which on it is no use to rank them again */
    private void appendSorted(int[] entries, int fewer) {
        int[] sorted = sort(entries);
        int to;
        for (int from = 0; from < sorted.length; from = to) {
            to = from + 1;
            while (to < sorted.length && compare(sorted[from], sorted[to]) == 0) {
                to++;
            }
            if (to - from == 1) {
                append(sorted[from], places[sorted[from]], null);
            } else {
                appendTies(Arrays.copyOfRange(sorted, from, to), fewer);
            }
        }
    }

    private void chooseTags() {
        IndexKey[] keys = sample.toArray(new IndexKey[0]);
        keyLength = keys[0].getValues().length;
        chooseTags(keys.clone());
        for (int i = 0; i < keys.length; i++) {
            rank(null, i, keys[i]);
        }
        sample.clear();
    }

    private void chooseTags(IndexKey[] keys) {
        Arrays.sort(keys);
        tags = LeafTags.forSample(keys);
    }

    /** @param entries the entries that share the tags, all up to number i with a rank already; null for all entries */
    private void rank(int[] entries, int i, IndexKey key) {
        int entry = entries == null ? i : entries[i];
        int rank = tags.rankOf(key);
        if (rank == LeafTags.UNKNOWN) {
            throw new IllegalStateException("Values of different types in one key column: " + key);
        }
        ranks[entry] = (byte) rank;
        if (rank != LeafTags.ORDERED) {
            return;
        }
        LeafTags wider = tags.reaching(key);
        for (int k = 0; wider != tags && k < i; k++) {
            int other = entries == null ? k : entries[k];
            orders[other] = ranks[other] == LeafTags.ORDERED ? wider.orderFrom(tags, orders[other]) : 0;
        }
        tags = wider;
        orders[entry] = tags.orderOf(key);
    }

    private int compare(int a, int b) {
        // ABOVE is stored as -1
        return ranks[a] != ranks[b] ? Integer.compare(ranks[a] & 0xFF, ranks[b] & 0xFF) : Long.compare(orders[a], orders[b]);
    }

    /** @return the entries in key order, tied ones as they were; the array itself may be used for others */
    private int[] sort(int[] entries) {
        int count = entries.length;
        int[] sorted = entries;
        boolean isInOrder = true;
        for (int i = 1; i < count && isInOrder; i++) {
            isInOrder = compare(sorted[i - 1], sorted[i]) <= 0;
        }
        int[] target = isInOrder ? sorted : new int[count];
        for (int width = 1; !isInOrder && width < count; width *= 2) {
            for (int start = 0; start < count; start += 2 * width) {
                int middle = Math.min(start + width, count);
                int end = Math.min(start + 2 * width, count);
                int a = start;
                int b = middle;
                for (int i = start; i < end; i++) {
                    target[i] = a < middle && (b == end || compare(sorted[a], sorted[b]) <= 0) ? sorted[a++] : sorted[b++];
                }
            }
            int[] source = sorted;
            sorted = target;
            target = source;
        }
        return sorted;
    }

    private IndexKey read(int entry) {
        return reader.read(Leaf.unpack(places[entry]));
    }

    private void appendTies(int[] tied, int fewer) {
        boolean isOneKey = tags.isDecisive(keyLength, ranks[tied[0]], orders[tied[0]], 0);
        if (!isOneKey && tied.length <= MOST_KEYS) {
            appendByKeys(tied);
            return;
        }
        IndexKey key = read(tied[0]);
        int same = isOneKey ? tied.length : 1;
        while (same < tied.length && reader.compare(Leaf.unpack(places[tied[same]]), key) == 0) {
            same++;
        }
        if (same == tied.length) {
            appendOneKey(tied, key);
        } else if (tied.length < fewer) {
            rankAgain(tied);
        } else {
            appendByKeys(tied);
        }
    }

    private void appendOneKey(int[] tied, IndexKey key) {
        if (tree.isUniqueKey(key)) {
            if (tied[1] < liveCount) {
                throw duplicate(key);
            }
            for (int entry : tied) {
                append(entry, places[entry], key);
            }
            return;
        }
        long[] ascending = Arrays.stream(tied).mapToLong(entry -> places[entry]).sorted().toArray();
        for (int i = ascending.length - 1; i >= 0; i--) {
            append(tied[0], ascending[i], key);
        }
    }

    /** Sorts tied entries by tags that are made for them alone, which needs no memory for their keys. */
    private void rankAgain(int[] tied) {
        LeafTags before = tags;
        IndexKey[] keys = new IndexKey[SAMPLE_SIZE];
        Arrays.setAll(keys, i -> read(tied[i]));
        chooseTags(keys);
        for (int i = 0; i < tied.length; i++) {
            rank(tied, i, read(tied[i]));
        }
        leafTags = leafCount == 0 ? tags : null;
        appendSorted(tied, tied.length);
        tags = before;
        leafTags = leafCount == 0 ? tags : null;
    }

    private void appendByKeys(int[] tied) {
        Tie[] ties = new Tie[tied.length];
        for (int i = 0; i < ties.length; i++) {
            IndexKey key = read(tied[i]);
            ties[i] = new Tie(i > 0 && key.equals(ties[i - 1].key) ? ties[i - 1].key : key, tied[i]);
        }
        Arrays.sort(ties, (a, b) -> {
            int cmp = a.key.compareTo(b.key);
            return cmp != 0 || tree.isUniqueKey(a.key) ? cmp : Long.compare(places[b.entry], places[a.entry]);
        });
        for (int i = 0; i < ties.length; i++) {
            Tie tie = ties[i];
            if (i > 0 && tie.entry < liveCount && tree.isUniqueKey(tie.key) && tie.key.compareTo(ties[i - 1].key) == 0) {
                throw duplicate(tie.key);
            }
            append(tie.entry, places[tie.entry], tie.key);
        }
    }

    private static SeonSqlException duplicate(IndexKey key) {
        return new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
    }

    private void append(int entry, long place, IndexKey key) {
        if (leafCount == leafPlaces.length) {
            flushLeaf();
        }
        leafRanks[leafCount] = ranks[entry];
        leafOrders[leafCount] = orders[entry];
        leafPlaces[leafCount] = place;
        leafKeys[leafCount] = key;
        leafCount++;
    }

    private void flushLeaf() {
        LeafTags hint = leaves.isEmpty() ? tags : leaves.get(leaves.size() - 1).tags();
        if (leafTags == null) {
            IndexKey[] keys = new IndexKey[leafCount];
            Arrays.setAll(keys, this::leafKey);
            leafTags = LeafTags.choose(keys, hint).tags();
            for (int i = 0; i < leafCount; i++) {
                leafRanks[i] = (byte) leafTags.rankOf(keys[i]);
                leafOrders[i] = leafRanks[i] == LeafTags.ORDERED ? leafTags.orderOf(keys[i]) : 0;
            }
        }
        Leaf leaf = Leaf.of(leafTags, leafRanks, leafOrders, leafPlaces, leafCount);
        leaf.spread(keyLength, this::leafKey, hint);
        leaf.compact();
        firstKeys.add(leaves.isEmpty() ? leafKeys[0] : leafKey(0));
        leaves.add(leaf);
        leafCount = 0;
        leafTags = tags;
    }

    private IndexKey leafKey(int i) {
        if (leafKeys[i] == null) {
            leafKeys[i] = reader.read(Leaf.unpack(leafPlaces[i]));
        }
        return leafKeys[i];
    }

    private record Tie(IndexKey key, int entry) {
    }
}
