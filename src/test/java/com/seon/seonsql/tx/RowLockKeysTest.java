package com.seon.seonsql.tx;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.RecordId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RowLockKeysTest {
    @Test
    @DisplayName("Rows of all tables get different positive keys, up to the last page and the last slot")
    void keysAreDistinct() {
        // given
        RowLockKeys keys = new RowLockKeys(RowLockKeys.MAX_TABLES);
        Set<Long> seen = new HashSet<>();

        // when
        for (int table = 0; table < 200; table++) {
            for (int page : new int[] {0, 1, 2, 1 << 20, Integer.MAX_VALUE}) {
                for (int slot : new int[] {0, 1, 1018, 2047}) {
                    long key = keys.keyOf("t" + table, new RecordId(page, slot));
                    keys.countLocked(key);
                    assertTrue(key > 0 && seen.add(key), "table " + table + " page " + page + " slot " + slot);
                }
            }
        }

        // then
        assertEquals(200 * 5 * 4, seen.size());
    }

    @Test
    @DisplayName("Names of tables without locked rows do not pile up, and a table with a locked row keeps its key")
    void unusedNumbersAreReused() {
        // given
        RowLockKeys keys = new RowLockKeys(RowLockKeys.MAX_TABLES);
        RecordId rid = new RecordId(3, 4);
        long kept = keys.keyOf("kept", rid);
        keys.countLocked(kept);

        // when
        for (int i = 0; i < 100_000; i++) {
            long key = keys.keyOf("dropped" + i, rid);
            assertNotEquals(kept, key);
            keys.countLocked(key);
            keys.countReleased(key);
        }

        // then
        assertEquals(kept, keys.keyOf("kept", rid));
        assertTrue(keys.trackedTableCount() <= 64, "names " + keys.trackedTableCount());
    }

    @Test
    @DisplayName("One table too many with locked rows is refused with 54000 until another one has none left")
    void tableLimit() {
        // given
        RowLockKeys keys = new RowLockKeys(3);
        RecordId rid = new RecordId(0, 0);
        List<Long> held = new ArrayList<>();
        for (String table : List.of("a", "b", "c")) {
            held.add(keys.keyOf(table, rid));
            keys.countLocked(held.get(held.size() - 1));
        }

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class, () -> keys.keyOf("d", rid));
        keys.countReleased(held.get(1));
        long reused = keys.keyOf("d", rid);

        // then
        assertEquals(SqlState.PROGRAM_LIMIT_EXCEEDED, refused.getSqlState());
        assertEquals(held.get(1), reused);
        assertEquals(held.get(0), keys.keyOf("a", rid));
        assertEquals(held.get(2), keys.keyOf("c", rid));
    }

    @Test
    @DisplayName("A position that does not fit into a key is refused instead of standing for another row")
    void positionOutOfRange() {
        // given
        RowLockKeys keys = new RowLockKeys(RowLockKeys.MAX_TABLES);

        // when / then
        for (RecordId rid : List.of(new RecordId(-1, 0), new RecordId(0, -1), new RecordId(0, 2048))) {
            assertThrows(IllegalArgumentException.class, () -> keys.keyOf("t", rid), rid.toString());
        }
    }
}
