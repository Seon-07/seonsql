package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BPlusTreeTest {
    private static final int KEY_COUNT = 2000;

    @Test
    @DisplayName("작은 order 에 무작위 순서로 넣어 분할을 일으켜도 모든 키를 찾는다")
    void insertAndSearchAfterSplits() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 1L)) {
            tree.insertUnchecked(key(k), rid(k));
        }

        assertEquals(KEY_COUNT, tree.size());
        for (int k = 0; k < KEY_COUNT; k++) {
            assertEquals(List.of(rid(k)), tree.get(key(k)), "key " + k);
        }
        assertTrue(tree.get(key(-1)).isEmpty());
        assertFalse(tree.containsKey(key(KEY_COUNT)));
    }

    @Test
    @DisplayName("scanAll 은 리프 연결을 따라 키 오름차순으로 돌려준다")
    void scanAllIsOrdered() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 2L)) {
            tree.insertUnchecked(key(k), rid(k));
        }

        assertEquals(ridsOf(0, KEY_COUNT - 1), tree.scanAll());
    }

    @Test
    @DisplayName("오름차순 순차 삽입으로 기본 order 에서도 분할이 일어나고 정렬이 유지된다")
    void sequentialInsertWithDefaultOrder() {
        KeyedTree tree = new KeyedTree(true);
        int n = 10_000;
        for (int k = 0; k < n; k++) {
            tree.insertUnchecked(key(k), rid(k));
        }

        assertEquals(n, tree.size());
        assertEquals(List.of(rid(0)), tree.get(key(0)));
        assertEquals(List.of(rid(n - 1)), tree.get(key(n - 1)));
        assertEquals(ridsOf(4990, 5010), tree.rangeScan(key(4990), true, key(5010), true));
    }

    @Test
    @DisplayName("rangeScan 은 포함/제외 경계와 열린 경계를 지킨다")
    void rangeScanBounds() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 3L)) {
            tree.insertUnchecked(key(k), rid(k));
        }

        assertEquals(ridsOf(100, 200), tree.rangeScan(key(100), true, key(200), true));
        assertEquals(ridsOf(101, 199), tree.rangeScan(key(100), false, key(200), false));
        assertEquals(ridsOf(0, 9), tree.rangeScan(null, true, key(10), false));
        assertEquals(ridsOf(1990, KEY_COUNT - 1), tree.rangeScan(key(1990), true, null, true));
        assertTrue(tree.rangeScan(key(500), false, key(501), false).isEmpty());
        assertTrue(tree.rangeScan(key(KEY_COUNT + 10), true, null, true).isEmpty());
    }

    @Test
    @DisplayName("키 사이 값으로 범위를 주면 존재하는 키만 낸다")
    void rangeScanWithGaps() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k = 0; k < 500; k += 10) {
            tree.insertUnchecked(key(k), rid(k));
        }

        List<RecordId> expected = List.of(rid(50), rid(60), rid(70));
        assertEquals(expected, tree.rangeScan(key(45), true, key(75), true));
    }

    @Test
    @DisplayName("비유일 트리는 같은 키에 여러 rid 를 큰 것부터 담고 같은 rid 는 한 번만 센다")
    void nonUniqueDuplicates() {
        KeyedTree tree = new KeyedTree(4, false);
        tree.insertUnchecked(key(7), new RecordId(1, 1));
        tree.insertUnchecked(key(7), new RecordId(1, 2));
        tree.insertUnchecked(key(7), new RecordId(1, 2));

        assertEquals(2, tree.size());
        assertEquals(List.of(new RecordId(1, 2), new RecordId(1, 1)), tree.get(key(7)));
    }

    @Test
    @DisplayName("유일 트리는 중복 키를 넣지 않고 부딪힌 행을 알려 주지만 NULL 키는 허용한다")
    void uniqueViolation() {
        KeyedTree tree = new KeyedTree(4, true);
        tree.insertUnchecked(key(1), rid(1));

        assertEquals(rid(1), tree.insertUniqueChecking(key(1), rid(2), other -> true));
        assertEquals(1, tree.size());

        IndexKey nullKey = new IndexKey(Value.NULL);
        assertNull(tree.insertUniqueChecking(nullKey, rid(10), other -> true));
        assertNull(tree.insertUniqueChecking(nullKey, rid(11), other -> true));
        assertEquals(3, tree.size());
    }

    @Test
    @DisplayName("delete 후 검색과 범위 조회가 남은 키만 낸다")
    void deleteAfterSplits() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 4L)) {
            tree.insertUnchecked(key(k), rid(k));
        }

        for (int k = 0; k < KEY_COUNT; k += 2) {
            assertTrue(tree.delete(key(k), rid(k)), "key " + k);
        }
        assertFalse(tree.delete(key(0), rid(0)));
        assertFalse(tree.delete(key(1), rid(999_999)));

        assertEquals(KEY_COUNT / 2, tree.size());
        assertTrue(tree.get(key(10)).isEmpty());
        assertEquals(List.of(rid(11)), tree.get(key(11)));

        List<RecordId> odds = new ArrayList<>();
        for (int k = 101; k < 200; k += 2) {
            odds.add(rid(k));
        }
        assertEquals(odds, tree.rangeScan(key(100), true, key(200), true));
    }

    @Test
    @DisplayName("모든 키를 지운 뒤 다시 넣어도 동작한다")
    void deleteAllThenReinsert() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k = 0; k < 200; k++) {
            tree.insertUnchecked(key(k), rid(k));
        }
        for (int k = 0; k < 200; k++) {
            tree.delete(key(k), rid(k));
        }
        assertEquals(0, tree.size());
        assertTrue(tree.scanAll().isEmpty());

        for (int k : shuffledKeys(200, 5L)) {
            tree.insertUnchecked(key(k), rid(k));
        }
        assertEquals(ridsOf(0, 199), tree.scanAll());
    }

    @Test
    @DisplayName("복합 키는 앞 컬럼부터 비교한다")
    void compositeKeyOrdering() {
        KeyedTree tree = new KeyedTree(4, false);
        tree.insertUnchecked(new IndexKey(Value.ofInt(2), Value.ofVarchar("a")), rid(3));
        tree.insertUnchecked(new IndexKey(Value.ofInt(1), Value.ofVarchar("b")), rid(2));
        tree.insertUnchecked(new IndexKey(Value.ofInt(1), Value.ofVarchar("a")), rid(1));

        assertEquals(List.of(rid(1), rid(2), rid(3)), tree.scanAll());
        assertEquals(List.of(rid(2)), tree.get(new IndexKey(Value.ofInt(1), Value.ofVarchar("b"))));
    }

    @Test
    @DisplayName("clear 는 트리를 비운다")
    void clear() {
        KeyedTree tree = new KeyedTree(4, false);
        for (int k = 0; k < 100; k++) {
            tree.insertUnchecked(key(k), rid(k));
        }
        tree.clear();

        assertEquals(0, tree.size());
        assertTrue(tree.scanAll().isEmpty());
        assertFalse(tree.containsKey(key(5)));
    }

    private static IndexKey key(int k) {
        return new IndexKey(Value.ofInt(k));
    }

    private static RecordId rid(int k) {
        return new RecordId(k / 100, k % 100);
    }

    private static List<RecordId> ridsOf(int fromInclusive, int toInclusive) {
        List<RecordId> out = new ArrayList<>();
        for (int k = fromInclusive; k <= toInclusive; k++) {
            out.add(rid(k));
        }
        return out;
    }

    private static List<Integer> shuffledKeys(int n, long seed) {
        List<Integer> keys = new ArrayList<>(n);
        for (int k = 0; k < n; k++) {
            keys.add(k);
        }
        Collections.shuffle(keys, new Random(seed));
        return keys;
    }

    @Test
    @DisplayName("read 는 앞부분 키 경계를 뒤 컬럼과 상관없이 지킨다")
    void readWithPrefixBounds() {
        KeyedTree tree = new KeyedTree(8, false);
        for (int a = 0; a < 20; a++) {
            for (int b = 0; b < 20; b++) {
                tree.insertUnchecked(new IndexKey(Value.ofInt(a), Value.ofInt(b)), new RecordId(a, b));
            }
        }
        IndexKey five = new IndexKey(Value.ofInt(5));
        IndexKey fiveSeven = new IndexKey(Value.ofInt(5), Value.ofInt(7));

        assertEquals(20, readAll(tree, new BPlusTree.KeyRange(five, true, five, true), false, 3).size());
        assertEquals(new RecordId(5, 8), readAll(tree, new BPlusTree.KeyRange(fiveSeven, false, five, true), false, 3).get(0));
        assertEquals(12, readAll(tree, new BPlusTree.KeyRange(fiveSeven, false, five, true), true, 3).size());
        assertEquals(new RecordId(6, 0), readAll(tree, new BPlusTree.KeyRange(five, false, null, true), false, 3).get(0));
        assertEquals(new RecordId(4, 19), readAll(tree, new BPlusTree.KeyRange(null, true, five, false), true, 3).get(0));
    }

    @Test
    @DisplayName("나눠 읽는 사이 키가 늘고 줄어도 남아 있던 키는 한 번씩만 나온다")
    void readInBatchesWhileKeysChange() {
        for (boolean isDescending : new boolean[]{false, true}) {
            KeyedTree tree = new KeyedTree(8, false);
            for (int k = 0; k < 2000; k += 2) {
                tree.insertUnchecked(new IndexKey(Value.ofInt(k)), new RecordId(k, 0));
            }
            BPlusTree.KeyRange all = new BPlusTree.KeyRange(null, true, null, true);
            Random random = new Random(7);
            List<Integer> stable = new ArrayList<>();
            BPlusTree.Batch batch = tree.read(all, null, isDescending, 5);
            while (true) {
                batch.rids().stream().map(RecordId::pageId).filter(k -> k % 10 == 0).forEach(stable::add);
                if (batch.isLast()) {
                    break;
                }
                for (int i = 0; i < 40; i++) {
                    int k = random.nextInt(2000);
                    if (k % 10 != 0) {
                        IndexKey key = new IndexKey(Value.ofInt(k));
                        if (!tree.delete(key, new RecordId(k, 0))) {
                            tree.insertUnchecked(key, new RecordId(k, 0));
                        }
                    }
                }
                batch = tree.read(all, batch.last(), isDescending, 5);
            }
            List<Integer> expected = new ArrayList<>();
            for (int k = 0; k < 2000; k += 10) {
                expected.add(isDescending ? 1990 - k : k);
            }
            assertEquals(expected, stable);
        }
    }

    @Test
    @DisplayName("read 는 삭제로 비어 있는 리프를 양쪽 방향 모두 건너뛴다")
    void readSkipsEmptyLeaves() {
        KeyedTree tree = new KeyedTree(8, false);
        for (int k = 0; k < 1000; k++) {
            tree.insertUnchecked(new IndexKey(Value.ofInt(k)), new RecordId(k, 0));
        }
        for (int k = 10; k < 990; k++) {
            tree.delete(new IndexKey(Value.ofInt(k)), new RecordId(k, 0));
        }
        BPlusTree.KeyRange all = new BPlusTree.KeyRange(null, true, null, true);
        assertEquals(20, readAll(tree, all, false, 7).size());
        assertEquals(new RecordId(9, 0), readAll(tree, all, true, 7).get(10));
    }

    @Test
    @DisplayName("무작위로 넣고 지운 뒤에도 내용, 항목 수, NULL 유무, 순서가 기준 목록과 같다")
    void matchesModelUnderRandomChanges() {
        for (boolean isUnique : new boolean[]{false, true}) {
            KeyedTree tree = new KeyedTree(5, isUnique);
            TreeMap<IndexKey, List<RecordId>> model = new TreeMap<>();
            Random random = new Random(11);
            for (int i = 0; i < 30_000; i++) {
                // long phases of mostly inserting and mostly deleting, so nodes split and go away again
                boolean isGrowing = i / 3000 % 2 == 0;
                Value first = random.nextInt(3) == 0 ? Value.NULL : Value.ofInt(random.nextInt(6));
                IndexKey key = new IndexKey(first, random.nextInt(4) == 0 ? Value.NULL : Value.ofInt(random.nextInt(3)));
                RecordId rid = new RecordId(random.nextInt(8), random.nextInt(60));
                // a row that is in the tree has one key
                key = tree.rows.getOrDefault(rid, key);
                List<RecordId> bucket = model.computeIfAbsent(key, k -> new ArrayList<>());
                if (random.nextInt(4) == 0 == isGrowing) {
                    assertEquals(bucket.remove(rid), tree.delete(key, rid));
                } else if (!bucket.contains(rid)) {
                    bucket.add(0, rid);
                    if (random.nextInt(4) == 0) {
                        tree.insertUnchecked(key, rid);
                    } else {
                        assertNull(tree.insertUniqueChecking(key, rid, other -> false));
                    }
                } else {
                    tree.insertUnchecked(key, rid);
                }
                if (!isUnique || key.hasNull()) {
                    bucket.sort(Comparator.reverseOrder());
                }
                assertEquals(bucket, tree.get(key));
                if (i % 200 == 0) {
                    List<RecordId> all = new ArrayList<>();
                    model.values().forEach(all::addAll);
                    BPlusTree.KeyRange open = new BPlusTree.KeyRange(null, true, null, true);
                    assertEquals(all.size(), tree.size());
                    assertEquals(all, readAll(tree, open, false, 1 + random.nextInt(9)));
                    Collections.reverse(all);
                    assertEquals(all, readAll(tree, open, true, 1 + random.nextInt(9)));
                    for (int position = 0; position < 2; position++) {
                        int at = position;
                        assertEquals(model.entrySet().stream()
                                .anyMatch(e -> e.getKey().getValues()[at].isNull() && !e.getValue().isEmpty()), tree.hasNull(at));
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("한 키의 항목을 나눠 읽는 사이 같은 키가 늘고 줄어도 남아 있던 항목은 한 번씩만 나온다")
    void readInBatchesInsideOneKey() {
        for (IndexKey key : List.of(key(1), new IndexKey(Value.NULL))) {
            for (boolean isDescending : new boolean[]{false, true}) {
                KeyedTree tree = new KeyedTree(8, key.hasNull());
                for (int i = 0; i < 2000; i += 2) {
                    tree.insertUnchecked(key, rid(i));
                }
                BPlusTree.KeyRange range = new BPlusTree.KeyRange(key, true, key, true);
                Random random = new Random(3);
                List<RecordId> stable = new ArrayList<>();
                BPlusTree.Batch batch = tree.read(range, null, isDescending, 7);
                while (true) {
                    assertTrue(batch.rids().size() <= 7);
                    batch.rids().stream().filter(r -> r.slotId() % 10 == 0).forEach(stable::add);
                    if (batch.isLast()) {
                        break;
                    }
                    for (int i = 0; i < 30; i++) {
                        RecordId changed = rid(random.nextInt(2000));
                        if (changed.slotId() % 10 != 0 && !tree.delete(key, changed)) {
                            tree.insertUnchecked(key, changed);
                        }
                    }
                    batch = tree.read(range, batch.last(), isDescending, 7);
                }
                assertEquals(200, stable.size());
                assertEquals(200, new HashSet<>(stable).size());
            }
        }
    }

    @Test
    @DisplayName("유일 키는 늦게 온 버전을 앞에 두고, 나눠 읽어도 한 키를 끊지 않는다")
    void uniqueKeyKeepsNewestFirst() {
        KeyedTree tree = new KeyedTree(4, true);
        List<RecordId> expected = new ArrayList<>();
        for (int k = 0; k < 40; k++) {
            RecordId rid = rid(k * 37 % 40);
            if (k % 4 == 3) {
                tree.insertUnchecked(key(5), rid);
            } else {
                assertNull(tree.insertUniqueChecking(key(5), rid, other -> false));
            }
            expected.add(0, rid);
            tree.insertUnchecked(key(k < 20 ? k - 30 : k), rid(100 + k));
        }
        assertEquals(expected, tree.get(key(5)));

        List<RecordId> probed = new ArrayList<>();
        assertEquals(expected.get(12), tree.insertUniqueChecking(key(5), rid(999), other -> {
            probed.add(other);
            return other.equals(expected.get(12));
        }));
        assertEquals(expected.subList(0, 13), probed);
        assertFalse(tree.get(key(5)).contains(rid(999)));

        BPlusTree.Batch batch = tree.read(new BPlusTree.KeyRange(key(5), true, null, true), null, false, 1);
        assertEquals(expected, batch.rids());
        assertEquals(List.of(rid(120)), tree.read(new BPlusTree.KeyRange(key(5), true, null, true), batch.last(), false, 1).rids());

        for (RecordId rid : expected) {
            assertTrue(tree.delete(key(5), rid));
        }
        assertEquals(40, tree.size());
    }

    @Test
    @DisplayName("유일 키의 지난 버전이 앞 리프에만 남아 있어도 같은 키를 다시 넣지 못함")
    void uniqueKeyLeftInTheLeafBefore() {
        for (int deleted = 0; deleted <= 12; deleted++) {
            KeyedTree tree = new KeyedTree(4, true);
            for (int i = 0; i < 12; i++) {
                tree.insertUnchecked(key(1), rid(11 - i));
            }
            tree.insertUnchecked(key(5), rid(50));
            for (int i = 0; i < deleted; i++) {
                assertTrue(tree.delete(key(1), rid(11 - i)));
            }
            assertEquals(deleted < 12, tree.containsKey(key(1)));
            if (deleted < 12) {
                assertEquals(rid(0), tree.insertUniqueChecking(key(1), rid(99), other -> true));
                assertEquals(13 - deleted, tree.size());
            } else {
                assertNull(tree.insertUniqueChecking(key(1), rid(99), other -> true));
                assertEquals(List.of(rid(99)), tree.get(key(1)));
            }
        }
    }

    @Test
    @DisplayName("한 키에 행이 아주 많아도 넣기와 지우기가 행 수의 제곱으로 느려지지 않는다")
    void manyRowsOfOneKey() {
        int n = 300_000;
        KeyedTree tree = new KeyedTree(false);
        tree.insertUnchecked(key(0), rid(n));
        tree.insertUnchecked(key(2), rid(n + 1));
        // takes about a second; with a list per key, or with the emptied leaves left in place, it takes minutes
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (int i = 0; i < n; i++) {
                tree.insertUnchecked(key(1), rid(i));
            }
            assertEquals(n + 2, tree.size());
            for (int i = 0; i < n; i++) {
                assertTrue(tree.delete(key(1), rid((int) (i * 7919L % n))));
            }
            for (int i = 0; i < 2_000_000; i++) {
                assertFalse(tree.containsKey(key(1)));
            }
        });
        assertEquals(2, tree.size());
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
}
