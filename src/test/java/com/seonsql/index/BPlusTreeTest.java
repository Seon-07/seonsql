package com.seonsql.index;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.storage.RecordId;
import com.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BPlusTreeTest {
    private static final int KEY_COUNT = 2000;

    @Test
    @DisplayName("작은 order 에 무작위 순서로 넣어 분할을 일으켜도 모든 키를 찾는다")
    void insertAndSearchAfterSplits() {
        BPlusTree tree = new BPlusTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 1L)) {
            tree.insert(key(k), rid(k));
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
        BPlusTree tree = new BPlusTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 2L)) {
            tree.insert(key(k), rid(k));
        }

        assertEquals(ridsOf(0, KEY_COUNT - 1), tree.scanAll());
    }

    @Test
    @DisplayName("오름차순 순차 삽입으로 기본 order 에서도 분할이 일어나고 정렬이 유지된다")
    void sequentialInsertWithDefaultOrder() {
        BPlusTree tree = new BPlusTree(true);
        int n = 10_000;
        for (int k = 0; k < n; k++) {
            tree.insert(key(k), rid(k));
        }

        assertEquals(n, tree.size());
        assertEquals(List.of(rid(0)), tree.get(key(0)));
        assertEquals(List.of(rid(n - 1)), tree.get(key(n - 1)));
        assertEquals(ridsOf(4990, 5010), tree.rangeScan(key(4990), true, key(5010), true));
    }

    @Test
    @DisplayName("rangeScan 은 포함/제외 경계와 열린 경계를 지킨다")
    void rangeScanBounds() {
        BPlusTree tree = new BPlusTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 3L)) {
            tree.insert(key(k), rid(k));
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
        BPlusTree tree = new BPlusTree(4, false);
        for (int k = 0; k < 500; k += 10) {
            tree.insert(key(k), rid(k));
        }

        List<RecordId> expected = List.of(rid(50), rid(60), rid(70));
        assertEquals(expected, tree.rangeScan(key(45), true, key(75), true));
    }

    @Test
    @DisplayName("비유일 트리는 같은 키에 여러 rid 를 담고 같은 rid 는 한 번만 센다")
    void nonUniqueDuplicates() {
        BPlusTree tree = new BPlusTree(4, false);
        tree.insert(key(7), new RecordId(1, 1));
        tree.insert(key(7), new RecordId(1, 2));
        tree.insert(key(7), new RecordId(1, 2));

        assertEquals(2, tree.size());
        assertEquals(List.of(new RecordId(1, 1), new RecordId(1, 2)), tree.get(key(7)));
    }

    @Test
    @DisplayName("유일 트리는 중복 키를 UNIQUE_VIOLATION 으로 거부하지만 NULL 키는 허용한다")
    void uniqueViolation() {
        BPlusTree tree = new BPlusTree(4, true);
        tree.insert(key(1), rid(1));

        SeonSqlException ex = assertThrows(SeonSqlException.class, () -> tree.insert(key(1), rid(2)));
        assertEquals(SqlState.UNIQUE_VIOLATION, ex.getSqlState());
        assertEquals(1, tree.size());

        IndexKey nullKey = new IndexKey(Value.NULL);
        tree.insert(nullKey, rid(10));
        tree.insert(nullKey, rid(11));
        assertEquals(3, tree.size());
    }

    @Test
    @DisplayName("delete 후 검색과 범위 조회가 남은 키만 낸다")
    void deleteAfterSplits() {
        BPlusTree tree = new BPlusTree(4, false);
        for (int k : shuffledKeys(KEY_COUNT, 4L)) {
            tree.insert(key(k), rid(k));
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
        BPlusTree tree = new BPlusTree(4, false);
        for (int k = 0; k < 200; k++) {
            tree.insert(key(k), rid(k));
        }
        for (int k = 0; k < 200; k++) {
            tree.delete(key(k), rid(k));
        }
        assertEquals(0, tree.size());
        assertTrue(tree.scanAll().isEmpty());

        for (int k : shuffledKeys(200, 5L)) {
            tree.insert(key(k), rid(k));
        }
        assertEquals(ridsOf(0, 199), tree.scanAll());
    }

    @Test
    @DisplayName("복합 키는 앞 컬럼부터 비교한다")
    void compositeKeyOrdering() {
        BPlusTree tree = new BPlusTree(4, false);
        tree.insert(new IndexKey(Value.ofInt(2), Value.ofVarchar("a")), rid(3));
        tree.insert(new IndexKey(Value.ofInt(1), Value.ofVarchar("b")), rid(2));
        tree.insert(new IndexKey(Value.ofInt(1), Value.ofVarchar("a")), rid(1));

        assertEquals(List.of(rid(1), rid(2), rid(3)), tree.scanAll());
        assertEquals(List.of(rid(2)), tree.get(new IndexKey(Value.ofInt(1), Value.ofVarchar("b"))));
    }

    @Test
    @DisplayName("clear 는 트리를 비운다")
    void clear() {
        BPlusTree tree = new BPlusTree(4, false);
        for (int k = 0; k < 100; k++) {
            tree.insert(key(k), rid(k));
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
}
