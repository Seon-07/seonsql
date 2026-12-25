package com.seon.seonsql.index;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compares trees that keep no keys with sorted lists that do. */
class BPlusTreeModelTest {
    @Test
    @DisplayName("모든 타입과 여러 컬럼, NULL, 겹치는 키를 넣고 지우고 모아서 다시 만들어도 정답 모델과 같게 읽는다")
    void matchesModel() {
        assertMatchesModel(400, random -> new RandomKeys(random, 1 + random.nextInt(3), random.nextInt(3) * 15));
    }

    @Test
    @DisplayName("Keys with few leading values match the model while leaves split, merge and are loaded again, for searches by leading values too")
    void fewLeadingValuesMatchModel() {
        int withNext = assertMatchesModel(400, random -> RandomKeys.withFewLeadingValues(random, 2 + random.nextInt(2), random.nextInt(3) * 10));
        assertTrue(withNext > 2000, "precondition: " + withNext + " leaves tell the next column by their tags");
    }

    /** @return number of leaves seen whose tags tell the next column */
    private static int assertMatchesModel(int seeds, Function<Random, RandomKeys> kinds) {
        int withNext = 0;
        for (int seed = 0; seed < seeds; seed++) {
            Random random = new Random(seed);
            boolean isUnique = random.nextBoolean();
            RandomKeys keys = kinds.apply(random);
            KeyedTree tree = new KeyedTree(List.of(5, 9, 40, 129).get(random.nextInt(4)), isUnique);
            tree.isCached = random.nextInt(4) != 0;
            TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
            String message = "seed " + seed + " " + keys;
            for (int i = 0; i < 2500; i++) {
                boolean isGrowing = i / 700 % 2 == 0;
                RecordId rid = new RecordId(random.nextInt(70) * (seed % 2 == 0 ? 1 : 100_000), random.nextInt(20));
                IndexKey key = tree.rows.getOrDefault(rid, keys.key(false));
                change(tree, model, key, rid, random.nextInt(4) == 0 == isGrowing, random, message);
                if (i % 40 == 0) {
                    assertReadsLikeModel(tree, model, () -> keys.key(random.nextBoolean()), random, message);
                }
                if (i % 300 == 0) {
                    withNext += (int) leaves(tree.tree).stream().filter(leaf -> leaf.size() > 0 && LeafTagsTest.hasNext(leaf.tags())).count();
                }
                if (i % 900 == 899) {
                    rebuild(tree, model, random);
                    assertReadsLikeModel(tree, model, () -> keys.key(random.nextBoolean()), random, message);
                }
            }
        }
        return withNext;
    }

    private static void change(KeyedTree tree, TreeMap<IndexKey, List<RecordId>> model, IndexKey key, RecordId rid, boolean isDelete,
                               Random random, String message) {
        List<RecordId> bucket = model.computeIfAbsent(key, k -> new ArrayList<>());
        if (isDelete) {
            assertEquals(bucket.remove(rid), tree.delete(key, rid), message);
        } else if (!bucket.contains(rid)) {
            bucket.add(0, rid);
            if (random.nextInt(4) == 0) {
                tree.insertUnchecked(key, rid);
            } else {
                assertNull(tree.insertUniqueChecking(key, rid, other -> false), message);
            }
        }
        if (!tree.tree.isUnique() || key.hasNull()) {
            bucket.sort(Comparator.reverseOrder());
        }
        if (bucket.isEmpty()) {
            model.remove(key);
        }
        assertEquals(bucket, tree.get(key), message);
        assertEquals(!bucket.isEmpty(), tree.containsKey(key), message);
    }

    @Test
    @DisplayName("Growing keys leave compacted leaves, which match the model through deletes, repeats, moved rows and reloads")
    void compactedLeavesMatchModel() throws ReflectiveOperationException {
        int compacted = 0;
        int expanded = 0;
        for (int seed = 0; seed < 200; seed++) {
            // given
            Random random = new Random(seed);
            KeyedTree tree = new KeyedTree(List.of(20, 40, 129).get(random.nextInt(3)), random.nextBoolean());
            tree.isCached = random.nextInt(4) != 0;
            TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
            int kind = random.nextInt(5);
            int perPage = List.of(5, 40, 100, 1024).get(random.nextInt(4));
            // the second one is the last page whose places fit 32 bits
            int firstPage = List.of(0, (1 << 22) - 1, 1_000_000_000).get(random.nextInt(3));
            int direction = random.nextInt(6) == 0 ? -1 : 1;
            int place = direction < 0 ? 100_000 : perPage - 1;
            int start = place;
            int number = 0;
            String message = "seed " + seed + ", kind " + kind + ", " + perPage + " rows per page from " + firstPage;

            for (int step = 0; step < 50; step++) {
                // when
                int action = random.nextInt(6);
                int middle = start + direction * random.nextInt(Math.abs(place - start) + 1);
                boolean isEvery = random.nextBoolean();
                for (int i = random.nextInt(150); i >= 0; i--) {
                    if (action < 3) {
                        change(tree, model, growingKey(kind, number++), rid(firstPage, perPage, place), false, random, message);
                        place += direction;
                        continue;
                    }
                    RecordId rid = rid(firstPage, perPage, middle + direction * i);
                    IndexKey key = tree.rows.get(rid);
                    if (key != null && (isEvery || random.nextInt(5) == 0)) {
                        if (action != 4) {
                            change(tree, model, key, rid, true, random, message);
                        }
                        if (action > 3) {
                            // the row moves behind the others, or its key comes a second time
                            change(tree, model, key, rid(firstPage, perPage, place), false, random, message);
                            place += direction;
                        } else if (random.nextInt(3) > 0) {
                            change(tree, model, key, rid, false, random, message);
                        }
                    }
                }
                if (random.nextInt(10) == 0) {
                    rebuild(tree, model, random);
                }

                // then
                int numbers = number;
                assertReadsLikeModel(tree, model, () -> growingKey(kind, random.nextInt(numbers + 3) - 1), random, message);
                for (Leaf leaf : leaves(tree.tree)) {
                    if (isCompacted(leaf)) {
                        compacted++;
                    } else {
                        expanded++;
                    }
                }
            }
        }
        assertTrue(compacted > 5_000 && expanded > 5_000, "precondition: " + compacted + " leaves compacted, " + expanded + " not");
    }

    private static RecordId rid(int firstPage, int perPage, int place) {
        return new RecordId(firstPage + place / perPage, place % perPage);
    }

    private static IndexKey growingKey(int kind, int number) {
        return switch (kind) {
            case 0 -> new IndexKey(Value.ofBigInt(number));
            case 1 -> new IndexKey(Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(60L * number + number * 7919L % 50)));
            case 2 -> new IndexKey(Value.ofVarchar("ORD-2026-" + String.format("%07d", number + 1)));
            case 3 -> new IndexKey(Value.ofInt(number / 300), number % 300 == 0 ? Value.NULL : Value.ofInt(number % 300));
            default -> new IndexKey(Value.ofInt(number / 3));
        };
    }

    @Test
    @DisplayName("Ordered inserts compact every leaf they leave behind, a change expands its own leaf for good, and random keys stay as they are")
    void whichLeavesAreCompacted() throws ReflectiveOperationException {
        // given
        KeyedTree ids = new KeyedTree(true);
        TreeLoader loader = new TreeLoader(new BPlusTree(true, ids));
        int n = 128 * 40 + 10;
        for (int i = 0; i < n; i++) {
            IndexKey key = new IndexKey(Value.ofBigInt(i));
            ids.insertUniqueChecking(key, new RecordId(i / 40, i % 40), other -> true);
            loader.add(key, new RecordId(i / 40, i % 40));
        }
        KeyedTree uuids = new KeyedTree(true);
        for (int i = 0; i < n; i++) {
            uuids.insertUnchecked(new IndexKey(Value.ofVarchar(UUID.nameUUIDFromBytes(new byte[] {(byte) i, (byte) (i >> 8)}).toString())),
                    new RecordId(i / 40, i % 40));
        }

        // then
        assertEquals(41, leaves(ids.tree).size());
        assertEquals(List.of(40), expandedLeaves(ids.tree));
        assertEquals(leaves(uuids.tree).size(), expandedLeaves(uuids.tree).size());

        // when
        ids.delete(new IndexKey(Value.ofBigInt(128 * 7 + 5)), new RecordId((128 * 7 + 5) / 40, (128 * 7 + 5) % 40));
        ids.insertUnchecked(new IndexKey(Value.ofBigInt(128 * 7 + 5)), new RecordId((128 * 7 + 5) / 40, (128 * 7 + 5) % 40));

        // then
        assertEquals(List.of(7, 40), expandedLeaves(ids.tree));

        // when
        ids.tree = loader.build();

        // then
        assertEquals(List.of(), expandedLeaves(ids.tree));
        for (int i = n; i < 128 * 41 + 1; i++) {
            ids.insertUnchecked(new IndexKey(Value.ofBigInt(i)), new RecordId(i / 40, i % 40));
            assertEquals(List.of(i < 128 * 41 ? 40 : 41), expandedLeaves(ids.tree), "after " + i);
        }
    }

    @Test
    @DisplayName("Two versions of a unique key with the end of a leaf between them are read, checked and deleted like any others")
    void versionsOnBothSidesOfALeafEnd() {
        for (boolean isLoaded : new boolean[] {false, true}) {
            int split = 0;
            for (int order : new int[] {5, 6, 9, 40, 129}) {
                // given
                Random random = new Random(order);
                String message = "loaded " + isLoaded + ", order " + order;
                KeyedTree tree = new KeyedTree(order, true);
                TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
                int n = 700;
                for (int i = 0; i < n; i++) {
                    change(tree, model, growingKey(0, i), new RecordId(i / 40, i % 40), false, random, message);
                }
                for (int i = 1; i < n; i++) {
                    // the new row of an UPDATE that kept the key, while the old one is still there
                    RecordId updated = new RecordId(1000 + i / 40, i % 40);
                    assertNull(tree.insertUniqueChecking(growingKey(0, i), updated, other -> false), message);
                    model.get(growingKey(0, i)).add(0, updated);
                }
                if (isLoaded) {
                    tree.tree = new BPlusTree(order, order - 1, true, tree);
                    TreeLoader loader = new TreeLoader(tree.tree);
                    model.forEach((key, rids) -> loader.add(key, rids.get(0)));
                    model.forEach((key, rids) -> rids.stream().skip(1).forEach(rid -> loader.addDead(key, rid)));
                    loader.build();
                }
                List<IndexKey> onBothSides = new ArrayList<>();
                List<Leaf> leaves = leaves(tree.tree);
                for (int i = 1; i < leaves.size(); i++) {
                    IndexKey last = tree.rows.get(Leaf.unpack(leaves.get(i - 1).ridAt(leaves.get(i - 1).size() - 1)));
                    if (last.compareTo(tree.rows.get(Leaf.unpack(leaves.get(i).ridAt(0)))) == 0) {
                        onBothSides.add(last);
                    }
                }
                split += onBothSides.size();

                for (IndexKey key : onBothSides) {
                    // then: both versions, the new one first, whichever way and in however small parts they are read
                    List<RecordId> versions = model.get(key);
                    RecordId updated = versions.get(0);
                    RecordId old = versions.get(1);
                    assertEquals(List.of(updated, old), tree.get(key), message);
                    for (boolean isInclusive : new boolean[] {true, false}) {
                        for (int enough = 1; enough <= 3; enough++) {
                            List<RecordId> up = new ArrayList<>();
                            model.tailMap(key, isInclusive).values().stream().limit(4).forEach(up::addAll);
                            assertEquals(up, readAll(tree, new BPlusTree.KeyRange(key, isInclusive, null, true), false, enough).subList(0, up.size()), message);
                            List<RecordId> down = new ArrayList<>();
                            model.headMap(key, isInclusive).descendingMap().values().stream().limit(4).forEach(rids -> rids.reversed().forEach(down::add));
                            assertEquals(down, readAll(tree, new BPlusTree.KeyRange(null, true, key, isInclusive), true, enough).subList(0, down.size()), message);
                        }
                    }

                    // then: a check finds each of the two, and a duplicate is refused
                    RecordId another = new RecordId(5000, 0);
                    assertEquals(updated, tree.tree.insertUniqueChecking(key, another, updated::equals), message);
                    assertEquals(old, tree.tree.insertUniqueChecking(key, another, old::equals), message);
                    assertEquals(updated, tree.tree.insertUniqueChecking(key, another, other -> true), message);

                    // when: a read stops behind the key and goes on after one version, or both, went away
                    BPlusTree.KeyRange fromKey = new BPlusTree.KeyRange(key, true, null, true);
                    BPlusTree.KeyRange toKey = new BPlusTree.KeyRange(null, true, key, true);
                    BPlusTree.Entry behind = tree.read(fromKey, null, false, 1).last();
                    BPlusTree.Entry before = tree.read(toKey, null, true, 1).last();
                    int kept = random.nextInt(3);
                    for (int i = 0; i < 2; i++) {
                        if (i != kept) {
                            change(tree, model, key, i == 0 ? updated : old, true, random, message);
                        }
                    }
                    if (behind != null && model.higherEntry(key) != null) {
                        assertEquals(model.higherEntry(key).getValue(), tree.read(fromKey, behind, false, 1).rids(), message);
                    }
                    if (before != null && model.lowerEntry(key) != null) {
                        assertEquals(model.lowerEntry(key).getValue().reversed(), tree.read(toKey, before, true, 1).rids(), message);
                    }
                    assertEquals(kept < 2, tree.containsKey(key), message);
                }
                assertReadsLikeModel(tree, model, () -> growingKey(0, random.nextInt(n)), random, message);
                for (IndexKey key : List.copyOf(model.keySet())) {
                    for (RecordId rid : List.copyOf(model.get(key))) {
                        change(tree, model, key, rid, true, random, message);
                    }
                }
                assertEquals(0, tree.size(), message);
            }
            assertTrue(split > 50, "precondition: " + split + " keys with the end of a leaf inside, loaded " + isLoaded);
        }
    }

    private static List<Integer> expandedLeaves(BPlusTree tree) throws ReflectiveOperationException {
        List<Leaf> leaves = leaves(tree);
        List<Integer> expanded = new ArrayList<>();
        for (int i = 0; i < leaves.size(); i++) {
            if (!isCompacted(leaves.get(i))) {
                expanded.add(i);
            }
        }
        return expanded;
    }

    private static boolean isCompacted(Leaf leaf) throws ReflectiveOperationException {
        return LeafTest.get(leaf, "values") == null || LeafTest.get(leaf, "isInRuns").equals(true);
    }

    @Test
    @DisplayName("Threads that add growing ids, move and delete some, and read both ways never see a wrong order or lose an entry")
    void threadsOnCompactedLeaves() throws Exception {
        // given
        BPlusTree tree = new BPlusTree(true, new KeyReader() {
            @Override
            public IndexKey read(RecordId rid) {
                return new IndexKey(Value.ofBigInt(idAt(rid)));
            }

            @Override
            public IndexKey readCached(RecordId rid) {
                return read(rid);
            }
        });
        AtomicInteger next = new AtomicInteger();
        AtomicInteger writers = new AtomicInteger(4);
        Map<Integer, RecordId> expected = new ConcurrentSkipListMap<>();

        // when
        try (ExecutorService threads = Executors.newFixedThreadPool(6)) {
            List<Future<?>> results = new ArrayList<>();
            for (int t = 0; t < 4; t++) {
                Random random = new Random(t);
                results.add(threads.submit(() -> {
                    try {
                        List<Integer> own = new ArrayList<>();
                        for (int i = 0; i < 30_000; i++) {
                            int id = next.getAndIncrement();
                            own.add(id);
                            expected.put(id, new RecordId(id / 40, id % 40));
                            assertNull(tree.insertUniqueChecking(new IndexKey(Value.ofBigInt(id)), expected.get(id), other -> true));
                            int old = own.get(random.nextInt(own.size()));
                            RecordId rid = expected.get(old);
                            if (random.nextInt(50) == 0 && rid != null) {
                                RecordId moved = new RecordId(1_000_000 + rid.pageId(), rid.slotId());
                                if (random.nextBoolean()) {
                                    tree.insertUnchecked(new IndexKey(Value.ofBigInt(old)), moved);
                                    expected.put(old, moved);
                                } else {
                                    expected.remove(old);
                                }
                                assertTrue(tree.delete(new IndexKey(Value.ofBigInt(old)), rid));
                            }
                        }
                    } finally {
                        writers.decrementAndGet();
                    }
                    return null;
                }));
            }
            for (boolean isDescending : new boolean[] {false, true}) {
                results.add(threads.submit(() -> {
                    Random random = new Random(9);
                    while (writers.get() > 0) {
                        IndexKey bound = new IndexKey(Value.ofBigInt(random.nextInt(next.get() + 1)));
                        BPlusTree.KeyRange range = isDescending ? new BPlusTree.KeyRange(null, true, bound, true) : new BPlusTree.KeyRange(bound, true, null, true);
                        BPlusTree.Batch batch = tree.read(range, null, isDescending, 300);
                        long before = isDescending ? Long.MAX_VALUE : -1;
                        for (RecordId rid : batch.rids()) {
                            long id = idAt(rid);
                            // both places of a row that moves right now are there for a moment
                            assertTrue(isDescending ? id <= before : id >= before, id + " behind " + before);
                            before = id;
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> result : results) {
                result.get();
            }
        }

        // then
        assertEquals(List.copyOf(expected.values()), tree.scanAll());
        assertEquals(expected.size(), tree.size());
        assertTrue(expandedLeaves(tree).size() < leaves(tree).size(), "precondition: some leaves are compacted");
    }

    /** Rows of the threads move by a million pages. */
    private static long idAt(RecordId rid) {
        return rid.pageId() % 1_000_000 * 40L + rid.slotId();
    }

    private static void assertReadsLikeModel(KeyedTree tree, TreeMap<IndexKey, List<RecordId>> model, Supplier<IndexKey> keys,
                                             Random random, String message) {
        BPlusTree.KeyRange range = new BPlusTree.KeyRange(bound(keys, random), random.nextBoolean(), bound(keys, random), random.nextBoolean());
        List<RecordId> expected = new ArrayList<>();
        int size = 0;
        for (Map.Entry<IndexKey, List<RecordId>> entry : model.entrySet()) {
            size += entry.getValue().size();
            if (!range.isBelow(entry.getKey()) && !range.isAbove(entry.getKey())) {
                expected.addAll(entry.getValue());
            }
        }
        assertEquals(size, tree.size(), message);
        assertEquals(expected, readAll(tree, range, false, 1 + random.nextInt(30)), message + range);
        assertEquals(expected, readAll(tree, range, false, Integer.MAX_VALUE), message + range);
        for (int limit : new int[] {0, Math.max(0, expected.size() - 1), expected.size(), random.nextInt(expected.size() + 2), Integer.MAX_VALUE}) {
            assertEquals(Math.min(expected.size(), limit + 1L), tree.tree.countUpTo(range, limit), message + range + " up to " + limit);
        }
        Collections.reverse(expected);
        assertEquals(expected, readAll(tree, range, true, 1 + random.nextInt(30)), message + range);
        for (int position = 0; position < 3; position++) {
            int at = position;
            assertEquals(model.keySet().stream().anyMatch(key -> at < key.getValues().length && key.getValues()[at].isNull()), tree.hasNull(at), message);
        }
    }

    /** @return a key, its leading values or null */
    private static IndexKey bound(Supplier<IndexKey> keys, Random random) {
        Value[] values = keys.get().getValues();
        return random.nextInt(4) == 0 ? null : new IndexKey(Arrays.copyOf(values, 1 + random.nextInt(values.length)));
    }

    private static List<RecordId> readAll(KeyedTree tree, BPlusTree.KeyRange range, boolean isDescending, int enough) {
        List<RecordId> rids = new ArrayList<>();
        BPlusTree.Batch batch = tree.read(range, null, isDescending, enough);
        rids.addAll(batch.rids());
        while (!batch.isLast()) {
            batch = tree.read(range, batch.last(), isDescending, enough);
            rids.addAll(batch.rids());
        }
        return rids;
    }

    private static void rebuild(KeyedTree tree, TreeMap<IndexKey, List<RecordId>> model, Random random) {
        tree.tree = new BPlusTree(5 + random.nextInt(60), 4 + random.nextInt(125), tree.tree.isUnique(), tree);
        TreeLoader loader = new TreeLoader(tree.tree);
        List<IndexKey> shuffled = new ArrayList<>(model.keySet());
        Collections.shuffle(shuffled, random);
        for (IndexKey key : shuffled) {
            loader.add(key, model.get(key).get(0));
        }
        for (IndexKey key : shuffled) {
            model.get(key).stream().skip(1).forEach(rid -> loader.addDead(key, rid));
        }
        assertEquals(tree.tree, loader.build());
    }

    @Test
    @DisplayName("같은 키 수천 개가 이웃 키와 섞여 있어도 앞뒤로 이어 읽는 결과가 같다")
    void thousandsOfOneKey() {
        for (boolean isUnique : new boolean[] {false, true}) {
            for (boolean isLoaded : new boolean[] {false, true}) {
                Random random = new Random(5);
                KeyedTree tree = new KeyedTree(isUnique);
                TreeLoader loader = new TreeLoader(tree.tree);
                List<IndexKey> few = List.of(new IndexKey(Value.ofVarchar("CANCEL"), Value.NULL),
                        new IndexKey(Value.ofVarchar("PAID"), Value.NULL), new IndexKey(Value.ofVarchar("PAID"), Value.ofInt(1)),
                        new IndexKey(Value.ofVarchar("READY"), Value.NULL));
                TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
                List<Integer> order = new ArrayList<>();
                for (int i = 0; i < 20_000; i++) {
                    order.add(i);
                }
                Collections.shuffle(order, random);
                for (int i : order) {
                    IndexKey key = i % 100 == 0 ? new IndexKey(Value.ofVarchar("P" + i), Value.ofInt(i)) : few.get(isUnique ? i % 2 : i % 4);
                    RecordId rid = new RecordId(i / 50, i % 50);
                    model.computeIfAbsent(key, k -> new ArrayList<>()).add(rid);
                    if (isLoaded) {
                        tree.rows.put(rid, key);
                        loader.add(key, rid);
                    } else {
                        tree.insertUnchecked(key, rid);
                    }
                }
                if (isLoaded) {
                    loader.build();
                }
                model.values().forEach(bucket -> bucket.sort(Comparator.reverseOrder()));
                List<IndexKey> present = List.copyOf(model.keySet());
                for (int i = 0; i < 40; i++) {
                    assertReadsLikeModel(tree, model, () -> present.get(random.nextInt(4) == 0 ? random.nextInt(present.size())
                            : present.indexOf(few.get(random.nextInt(isUnique ? 2 : 4)))), random, "unique " + isUnique + ", loaded " + isLoaded);
                }
                for (IndexKey key : model.keySet()) {
                    assertEquals(model.get(key), tree.get(key));
                }
            }
        }
    }

    @Test
    @DisplayName("행을 읽다 실패하면 삽입 전 그대로이고, 다시 넣으면 들어간다")
    void failedReadLeavesTheTreeAsItWas() {
        int failures = 0;
        for (int seed = 0; seed < 60; seed++) {
            Random random = new Random(seed);
            RandomKeys keys = new RandomKeys(random, 1 + random.nextInt(2), 20);
            KeyedTree tree = new KeyedTree(5, false);
            TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
            for (int i = 0; i < 600; i++) {
                IndexKey key = keys.key(false);
                RecordId rid = new RecordId(i, 0);
                tree.failAt = tree.reads + 1 + random.nextInt(4);
                try {
                    tree.insertUnchecked(key, rid);
                } catch (IllegalStateException e) {
                    failures++;
                    tree.failAt = -1;
                    assertReadsLikeModel(tree, model, () -> keys.key(random.nextBoolean()), random, "seed " + seed);
                    tree.insertUnchecked(key, rid);
                }
                tree.failAt = -1;
                model.computeIfAbsent(key, k -> new ArrayList<>()).add(0, rid);
            }
            assertReadsLikeModel(tree, model, () -> keys.key(random.nextBoolean()), random, "seed " + seed);
        }
        assertTrue(failures > 1000, failures + " failed reads");
    }

    @Test
    @DisplayName("모아서 만들 때 살아 있는 행의 유일 키가 겹치면 23505 이고, 지워진 행이나 NULL 이 겹치면 만들어진다")
    void loaderRejectsDuplicates() {
        for (IndexKey key : List.of(new IndexKey(Value.ofInt(5)), new IndexKey(Value.ofVarchar("x")))) {
            KeyedTree tree = new KeyedTree(true);
            TreeLoader loader = new TreeLoader(tree.tree);
            for (int i = 0; i < 3; i++) {
                tree.rows.put(new RecordId(i, 0), key);
            }
            loader.add(key, new RecordId(1, 0));
            loader.addDead(key, new RecordId(0, 0));
            loader.addDead(key, new RecordId(2, 0));
            assertEquals(List.of(new RecordId(1, 0), new RecordId(0, 0), new RecordId(2, 0)), loader.build().get(key));

            TreeLoader second = new TreeLoader(new BPlusTree(true, tree));
            second.add(key, new RecordId(0, 0));
            second.add(key, new RecordId(1, 0));
            SeonSqlException failure = assertThrows(SeonSqlException.class, second::build);
            assertEquals(SqlState.UNIQUE_VIOLATION, failure.getSqlState());
            assertEquals("Duplicate key value: " + key, failure.getMessage());
        }
    }

    @Test
    @DisplayName("트리 가운데에서 이어지는 삽입은 오르든 내리든 잎을 채워 나간다")
    void runsInsideTheTreeFillTheirLeaves() {
        KeyedTree tree = new KeyedTree(false);
        int n = 60_000;
        for (int i = 0; i < n; i++) {
            // five runs side by side, each going up day by day and down by rid within a day
            tree.insertUnchecked(new IndexKey(Value.ofInt(i * 7 % 5), Value.ofInt(i / 1500)), new RecordId(i / 40, i % 40));
        }
        assertTrue(leaves(tree.tree).size() < n / 128 * 1.7, leaves(tree.tree).size() + " leaves");
        tree.reads = 0;
        for (int i = 0; i < 200; i++) {
            assertEquals(300, tree.get(new IndexKey(Value.ofInt(i % 5), Value.ofInt(i / 5))).size());
        }
        assertTrue(tree.reads < 300, tree.reads + " rows read to find 200 keys");
        for (int step : new int[] {1, -1}) {
            KeyedTree middle = new KeyedTree(true);
            for (int i = 0; i < 20_000; i++) {
                middle.insertUnchecked(new IndexKey(Value.ofInt(i < 100 ? i * 1_000_000 : 50_500_000 + step * i)), new RecordId(i / 40, i % 40));
            }
            assertTrue(leaves(middle.tree).size() < 165, leaves(middle.tree).size() + " leaves");
        }
    }

    private static List<Leaf> leaves(BPlusTree tree) {
        List<Leaf> leaves = new ArrayList<>();
        addLeaves((BPlusTree.Node) get(tree, "root"), leaves);
        return leaves;
    }

    private static void addLeaves(BPlusTree.Node node, List<Leaf> leaves) {
        if (node instanceof Leaf leaf) {
            leaves.add(leaf);
            return;
        }
        for (Object child : (List<?>) get(node, "children")) {
            addLeaves((BPlusTree.Node) child, leaves);
        }
    }

    private static Object get(Object from, String name) {
        try {
            Field field = from.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(from);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    @DisplayName("Numbers in a text that outgrow the prefix of the first ones are loaded without a look at their rows")
    void loaderFollowsGrowingNumbers() {
        // given
        KeyedTree tree = new KeyedTree(true);
        TreeLoader loader = new TreeLoader(tree.tree);
        int n = 20_000;
        for (int i = 0; i < n; i++) {
            int number = i * 7_919 % n;
            IndexKey key = new IndexKey(Value.ofVarchar("ORD-2026-" + String.format("%09d", i < 1100 ? i : 1100 + number)));
            if (i < 1100 || number >= 1100) {
                tree.rows.put(new RecordId(i / 40, i % 40), key);
                loader.add(key, new RecordId(i / 40, i % 40));
            }
        }

        // when
        loader.build();

        // then
        assertTrue(tree.reads < n / 10, tree.reads + " rows read");
        tree.rows.forEach((rid, key) -> assertEquals(List.of(rid), tree.get(key)));
        assertEquals(tree.rows.entrySet().stream().sorted(Map.Entry.comparingByValue()).map(Map.Entry::getKey).toList(), tree.scanAll());
    }

    @Test
    @DisplayName("행은 구별값으로 답이 나오지 않을 때만 읽는다")
    void readsFewRows() {
        int n = 100_000;
        KeyedTree ids = new KeyedTree(true);
        for (int i = 0; i < n; i++) {
            ids.insertUniqueChecking(new IndexKey(Value.ofBigInt(i)), new RecordId(i / 40, i % 40), other -> true);
        }
        assertEquals(0, ids.reads, "ascending ids");
        for (int i = -5; i < n + 5; i++) {
            assertEquals(i < 0 || i >= n ? 0 : 1, ids.get(new IndexKey(Value.ofBigInt(i))).size());
        }
        assertEquals(0, ids.reads, "lookups by id");

        KeyedTree uuids = new KeyedTree(true);
        Random random = new Random(9);
        List<IndexKey> keys = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            keys.add(new IndexKey(Value.ofVarchar(new UUID(random.nextLong(), random.nextLong()).toString())));
            uuids.insertUniqueChecking(keys.get(i), new RecordId(i / 40, i % 40), other -> true);
        }
        assertTrue(uuids.reads < 0.8 * n, uuids.reads + " rows read to insert UUIDs");
        uuids.reads = 0;
        for (IndexKey key : keys) {
            assertEquals(1, uuids.get(key).size());
        }
        assertTrue(uuids.reads < 1.2 * n, uuids.reads + " rows read to find UUIDs");
    }

    @Test
    @DisplayName("Rows in the order of time are loaded sorted by two or three columns, with versions of deleted rows behind and duplicates refused")
    void loadsManyRowsOfFewLeadingValues() {
        int n = 30_000;
        Random random = new Random(4);
        LocalDateTime start = LocalDateTime.of(2026, 1, 1, 0, 0);
        List<IntFunction<IndexKey>> kinds = List.of(
                i -> new IndexKey(Value.ofVarchar(List.of("PENDING", "PAID", "CANCELLED").get(random.nextInt(3))), Value.ofTimestamp(start.plusSeconds(60L * i))),
                i -> new IndexKey(Value.ofBigInt(random.nextInt(600)), Value.ofTimestamp(start.plusSeconds(60L * i + i % 7))),
                i -> new IndexKey(Value.ofBigInt(random.nextInt(600)), Value.ofTimestamp(start.minusSeconds(60L * i))),
                i -> new IndexKey(Value.ofInt(random.nextInt(3)), Value.ofInt(random.nextInt(4)), Value.ofBigInt(i * 7_919L % n)),
                i -> new IndexKey(Value.ofBigInt(i < 5000 ? i / 5 : i * 0x1234567890L), Value.ofInt(i % 5)),
                i -> new IndexKey(Value.ofVarchar("the same long beginning of all texts " + (i < 2000 ? "" : "and more ") + i % 3), i % 50 == 0 ? Value.NULL : Value.ofInt(i)),
                i -> new IndexKey(Value.ofInt(i % 40), Value.ofBigInt(i % 1000 == 999 ? Long.MIN_VALUE + i : i)),
                i -> new IndexKey(Value.ofInt(i % 4), Value.ofBigInt(i % 3000 == 2999 ? -(1L << 25 + i / 3000) : i * 7L)),
                i -> new IndexKey(Value.ofVarchar(i % 10 == 0 ? "RARE" : "USUAL")));
        for (int kind = 0; kind < kinds.size(); kind++) {
            for (boolean isUnique : new boolean[] {false, true}) {
                // given
                String message = "kind " + kind + ", unique " + isUnique;
                KeyedTree tree = new KeyedTree(isUnique);
                TreeLoader loader = new TreeLoader(tree.tree);
                TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
                List<RecordId> dead = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    RecordId rid = new RecordId(i / 40, i % 40);
                    IndexKey key = i % 1000 == 500 ? tree.rows.get(new RecordId(i / 80, 7)) : kinds.get(kind).apply(i);
                    List<RecordId> bucket = model.computeIfAbsent(key, k -> new ArrayList<>());
                    if (isUnique && !bucket.isEmpty()) {
                        dead.add(rid);
                    } else {
                        loader.add(key, rid);
                        bucket.add(rid);
                    }
                    tree.rows.put(rid, key);
                }
                for (RecordId rid : dead) {
                    loader.addDead(tree.rows.get(rid), rid);
                    model.get(tree.rows.get(rid)).add(rid);
                }

                // when
                loader.build();

                // then
                long reads = tree.reads;
                model.forEach((key, bucket) -> {
                    if (!isUnique || key.hasNull()) {
                        bucket.sort(Comparator.reverseOrder());
                    }
                });
                assertEquals(model.values().stream().flatMap(List::stream).toList(), tree.scanAll(), message);
                List<IndexKey> present = List.copyOf(model.keySet());
                for (int i = 0; i < 100; i++) {
                    assertReadsLikeModel(tree, model, () -> present.get(random.nextInt(present.size())), random, message);
                }
                if (kind == 1 || kind == 2) {
                    assertTrue(reads < n / 10, message + ": " + reads + " rows read again to load them");
                }
            }
        }

        // given
        KeyedTree tree = new KeyedTree(true);
        TreeLoader loader = new TreeLoader(tree.tree);
        for (int i = 0; i < n; i++) {
            RecordId rid = new RecordId(i / 40, i % 40);
            tree.rows.put(rid, new IndexKey(Value.ofVarchar("CANCELLED"), Value.ofInt(i == n - 1 ? 77 : i)));
            loader.add(tree.rows.get(rid), rid);
        }

        // then
        assertEquals(SqlState.UNIQUE_VIOLATION, assertThrows(SeonSqlException.class, loader::build).getSqlState());
    }

    @Test
    @DisplayName("Rows of a few per leading value are found and inserted with few reads, and leaves that no tags can help stop trying")
    void readsFewRowsOfTwoColumns() {
        int n = 60_000;
        for (int perValue : new int[] {5, 50, 500}) {
            for (int kind = 0; kind < 3; kind++) {
                // given
                Random random = new Random(3);
                List<IndexKey> keys = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    long number = i / perValue;
                    Value first = kind == 0 ? Value.ofBigInt(number) : kind == 1 ? Value.ofBigInt(number * 0x123456789AL)
                            : Value.ofVarchar(UUID.nameUUIDFromBytes(new byte[] {(byte) number, (byte) (number >> 8)}).toString());
                    keys.add(new IndexKey(first, Value.ofTimestamp(LocalDateTime.of(2026, 1, 1, 0, 0).plusSeconds(random.nextInt(20_000_000)))));
                }
                Collections.shuffle(keys, random);
                KeyedTree tree = new KeyedTree(false);

                // when
                for (int i = 0; i < n; i++) {
                    tree.insertUnchecked(keys.get(i), new RecordId(i / 40, i % 40));
                }
                double inserted = tree.reads / (double) n;
                tree.reads = 0;
                for (int i = 0; i < n; i++) {
                    assertEquals(List.of(new RecordId(i / 40, i % 40)), tree.get(keys.get(i)));
                }
                double found = tree.reads / (double) n;

                // then
                String message = perValue + " per value, kind " + kind + ": " + inserted + " rows read to insert one, " + found + " to find one";
                // a list of 26 values for a leaf of 128 entries would be too long
                boolean isListTooLong = kind > 0 && perValue == 5;
                assertTrue(inserted < (kind == 0 ? 1 : isListTooLong ? 2.2 : 4) && (found < 1.5 || isListTooLong), message);
            }
        }
    }
}
