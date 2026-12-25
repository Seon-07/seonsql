package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RowChangesTest {
    private record Change(String table, RecordId rid, boolean isDelete) {
    }

    @Test
    @DisplayName("Changes come back as they were added, also after some were cut off or left out")
    void changesFollowModel() {
        for (int seed = 0; seed < 200; seed++) {
            // given
            Random random = new Random(seed);
            RowChanges changes = new RowChanges();
            List<Change> model = new ArrayList<>();
            for (int step = 0; step < 300; step++) {
                // when
                if (random.nextInt(20) == 0) {
                    int from = random.nextInt(model.size() + 1);
                    List<Change> cut = new ArrayList<>(model.subList(from, model.size()));
                    model.subList(from, model.size()).clear();
                    assertChanges(cut, changes.cut(from));
                } else {
                    int pageId = random.nextBoolean() ? random.nextInt(5) : Integer.MAX_VALUE - random.nextInt(5);
                    Change change = new Change("t" + random.nextInt(9), new RecordId(pageId, random.nextInt(2048)), random.nextBoolean());
                    changes.add(change.table().toUpperCase(), change.rid(), change.isDelete());
                    model.add(change);
                }
            }

            // then
            assertChanges(model, changes);
            Set<String> leftOut = Set.of("t1", "t4", "t8");
            assertChanges(model.stream().filter(change -> !leftOut.contains(change.table())).toList(), changes.without(leftOut));
        }
    }

    private static void assertChanges(List<Change> expected, RowChanges changes) {
        List<Change> actual = new ArrayList<>();
        for (int i = 0; i < changes.size(); i++) {
            actual.add(new Change(changes.tableKey(i), changes.rid(i), changes.isDelete(i)));
        }
        assertEquals(expected, actual);
        assertEquals(expected.stream().filter(Change::isDelete).count(), changes.deleteCount());
        assertEquals(expected.isEmpty(), changes.isEmpty());
    }
}
