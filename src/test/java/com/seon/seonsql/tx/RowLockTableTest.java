package com.seon.seonsql.tx;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowLockTableTest {
    @ParameterizedTest
    @ValueSource(ints = {8, 40, 500, 20_000})
    @DisplayName("Random puts, replacements, removals and shrinks leave the same content as in a HashMap")
    void sameAsHashMap(int keyRange) {
        for (long seed = 0; seed < 10; seed++) {
            // given
            Random random = new Random(seed);
            RowLockTable table = new RowLockTable();
            Map<Long, Long> expected = new HashMap<>();

            // when
            for (int i = 0; i < 60_000; i++) {
                // long phases that mostly add and then mostly remove
                boolean isAdding = random.nextInt(10) < (i / 10_000 % 2 == 0 ? 8 : 2);
                long key = 1L << 42 | 1 + random.nextInt(keyRange);
                long id = 1 + random.nextInt(5);
                if (isAdding) {
                    Long present = expected.putIfAbsent(key, id);
                    assertEquals(present == null ? 0 : present, table.putIfAbsent(key, id));
                } else if (random.nextInt(4) == 0 && expected.containsKey(key)) {
                    expected.put(key, id);
                    table.replace(key, id);
                } else {
                    assertEquals(expected.remove(key, id), table.remove(key, id));
                }
                if (random.nextInt(500) == 0) {
                    table.shrink();
                }
                assertEquals(expected.getOrDefault(key, 0L), table.get(key));
                assertEquals(expected.size(), table.size());
            }

            // then
            for (long key = 1L << 42 | 1; key <= (1L << 42 | keyRange); key++) {
                assertEquals(expected.getOrDefault(key, 0L), table.get(key), "seed " + seed);
            }
        }
    }

    @Test
    @DisplayName("A table that has grown holds a lock in at most 32 bytes and gets small again once it is empty")
    void growsTightlyAndShrinks() {
        // given
        RowLockTable table = new RowLockTable();
        int locks = 200_000;

        // when
        for (int i = 1; i <= locks; i++) {
            table.putIfAbsent(1L << 42 | i, 7);
            assertTrue(table.capacity() <= 2 * i + 512, "capacity " + table.capacity() + " for " + i);
        }
        for (int i = 1; i <= locks; i++) {
            assertTrue(table.remove(1L << 42 | i, 7));
        }
        table.shrink();

        // then
        assertEquals(0, table.size());
        assertTrue(table.capacity() <= 512, "capacity " + table.capacity());
    }

    @Test
    @DisplayName("Removing half of the keys over and over does not leave traces that slow lookups down")
    void removalsLeaveNoTraces() {
        // given
        RowLockTable table = new RowLockTable();
        for (int i = 1; i <= 5000; i++) {
            table.putIfAbsent(i, 1);
        }
        int capacity = table.capacity();

        // when
        for (int i = 5001; i <= 1_000_000; i++) {
            table.putIfAbsent(i, 1);
            table.remove(i - 5000, 1);
        }

        // then
        assertEquals(5000, table.size());
        assertTrue(table.capacity() <= 2 * capacity, "capacity " + table.capacity());
        assertFalse(table.remove(1, 1));
        assertEquals(1, table.get(1_000_000));
    }
}
