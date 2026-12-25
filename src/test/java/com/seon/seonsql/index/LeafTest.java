package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares a compacted leaf with one that got the same entries and changes and never was. */
class LeafTest {
    /** Keys around 0 start with the base of startAt: the first with a tag of its own is -4096, the last 61435. */
    private static final int LOWEST = -4096;
    private static final int HIGHEST = 61_435;
    /** The first page whose places need more than 32 bits. */
    private static final int HIGH_PAGE = 1 << 22;

    private final Map<RecordId, IndexKey> rows = new HashMap<>();
    private final KeyReader reader = new KeyReader() {
        @Override
        public IndexKey read(RecordId rid) {
            return rows.get(rid);
        }

        @Override
        public IndexKey readCached(RecordId rid) {
            return rows.get(rid);
        }
    };

    @Test
    @DisplayName("A compacted leaf reads and changes like one that was not, with places over 16 GB and tags at both ends too")
    void behavesLikeItsTwin() throws ReflectiveOperationException {
        int[] shapes = new int[4];
        for (int seed = 0; seed < 6000; seed++) {
            // given
            Random random = new Random(seed);
            rows.clear();
            int count = random.nextInt(5) == 0 ? random.nextInt(3) : random.nextInt(130);
            List<RecordId> rids = entries(random, count);
            Leaf plain = leaf(rids);
            Leaf compact = leaf(rids);

            // when
            assertEquals(0, compact.moveTail(count).size());

            // then
            shapes[(isNull(compact, "values") ? 1 : 0) + (get(compact, "isInRuns").equals(true) ? 2 : 0)]++;
            assertSame(plain, compact, random, "seed " + seed);
            for (int i = 0; i < 4; i++) {
                change(plain, compact, random, "seed " + seed + ", change " + i);
                assertSame(plain, compact, random, "seed " + seed + ", change " + i);
            }
        }
        for (int shape : shapes) {
            assertTrue(shape > 400, "precondition: every mix of compact and full arrays, not " + List.of(shapes[0], shapes[1], shapes[2], shapes[3]));
        }
    }

    /** @return places of new rows in the order of their keys, which are mostly regular */
    private List<RecordId> entries(Random random, int count) {
        boolean isRegular = random.nextInt(3) > 0;
        int number = List.of(LOWEST - 1, LOWEST, 0, HIGHEST + 1 - count, HIGHEST + 2 - count).get(random.nextInt(5));
        int perPage = List.of(1024, 100, 20, 3).get(random.nextInt(4));
        int firstPage = List.of(0, HIGH_PAGE - 1, 2_000_000_000).get(random.nextInt(3));
        boolean isDown = random.nextInt(5) == 0;
        // so that runs go on from the last place of the lower 16 GB to the first one above
        int slot = isDown ? 2 * count : perPage - random.nextInt(Math.min(perPage, count + 1)) - 1;
        List<RecordId> rids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RecordId rid = new RecordId(firstPage + slot / perPage, slot % perPage);
            rids.add(rid);
            rows.put(rid, new IndexKey(i == 0 && random.nextInt(4) == 0 ? Value.NULL : Value.ofInt(number)));
            slot += isDown ? -1 : random.nextInt(60) == 0 ? 2 : 1;
            number += isRegular ? 1 : random.nextInt(3);
        }
        return rids;
    }

    private Leaf leaf(List<RecordId> rids) {
        Leaf leaf = new Leaf();
        leaf.prepareFor(new IndexKey(Value.ofInt(0)));
        leaf.startAt(new IndexKey(Value.ofInt(0)));
        for (RecordId rid : rids) {
            leaf.add(leaf.size(), rows.get(rid), rid);
        }
        return leaf;
    }

    private void change(Leaf plain, Leaf compact, Random random, String message) {
        int size = plain.size();
        switch (random.nextInt(7)) {
            case 0, 1 -> {
                if (size > 0) {
                    int pos = random.nextInt(size);
                    plain.remove(pos);
                    compact.remove(pos);
                }
            }
            case 2, 3 -> {
                IndexKey key = nearbyKey(plain, random);
                RecordId rid = new RecordId(random.nextInt(2 * HIGH_PAGE), random.nextInt(200));
                rows.putIfAbsent(rid, key);
                int pos = plain.probe(rows.get(rid), reader).countUpTo(Leaf.pack(rid), false);
                plain.add(pos, rows.get(rid), rid);
                compact.add(pos, rows.get(rid), rid);
            }
            case 4 -> {
                int from = random.nextInt(size + 1);
                Leaf right = plain.moveTail(from);
                Leaf other = compact.moveTail(from);
                assertSame(right, other, random, message);
                if (random.nextBoolean()) {
                    compact.moveTail(compact.size());
                    other.moveTail(other.size());
                    assertEquals(plain.append(right, reader), compact.append(other, reader), message);
                }
            }
            case 5 -> {
                LeafTags other = LeafTags.choose(new IndexKey[] {new IndexKey(Value.ofInt(random.nextInt(100)))}, null).tags();
                plain.spread(1, i -> rows.get(Leaf.unpack(plain.ridAt(i))), other);
                compact.spread(1, i -> rows.get(Leaf.unpack(compact.ridAt(i))), other);
            }
            default -> {
                // a value of another type leaves only the tags for NULL
                if (random.nextInt(4) == 0) {
                    plain.prepareFor(new IndexKey(Value.ofVarchar("x")));
                    compact.prepareFor(new IndexKey(Value.ofVarchar("x")));
                }
            }
        }
    }

    private IndexKey nearbyKey(Leaf leaf, Random random) {
        IndexKey key = leaf.size() == 0 ? new IndexKey(Value.ofInt(0)) : rows.get(Leaf.unpack(leaf.ridAt(random.nextInt(leaf.size()))));
        return key.hasNull() ? key : new IndexKey(Value.ofInt(key.first().asInt() + random.nextInt(5) - 2));
    }

    private void assertSame(Leaf plain, Leaf compact, Random random, String message) {
        assertEquals(plain.size(), compact.size(), message);
        for (int i = 0; i < plain.size(); i++) {
            assertEquals(plain.tagAt(i), compact.tagAt(i), message);
            assertEquals(plain.ridAt(i), compact.ridAt(i), message);
        }
        for (int k = 0; k < 6; k++) {
            IndexKey key = nearbyKey(plain, random);
            RecordId rid = plain.size() == 0 ? new RecordId(5, 5) : Leaf.unpack(plain.ridAt(random.nextInt(plain.size())));
            assertEquals(plain.find(key, rid), compact.find(key, rid), message);
            if (key.first().isNull() || plain.tags().rankOf(key) != LeafTags.UNKNOWN) {
                Leaf.Probe probe = plain.probe(key, reader);
                Leaf.Probe other = compact.probe(key, reader);
                for (boolean isInclusive : new boolean[] {false, true}) {
                    assertEquals(probe.countUpTo(Leaf.pack(rid), isInclusive), other.countUpTo(Leaf.pack(rid), isInclusive), message);
                }
            }
        }
    }

    private static boolean isNull(Leaf leaf, String field) throws ReflectiveOperationException {
        return get(leaf, field) == null;
    }

    static Object get(Leaf leaf, String name) throws ReflectiveOperationException {
        Field field = Leaf.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(leaf);
    }
}
