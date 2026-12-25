package com.seon.seonsql.storage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FreeSpaceHintsTest {
    private static final int LARGEST_STEP = 29;

    private final FreeSpaceHints hints = new FreeSpaceHints();

    @Test
    @DisplayName("A page that is found always has the room, and one with enough room is always found")
    void searchMatchesModel() {
        Random random = new Random(20261225);
        for (int bits = 3; bits <= 31; bits += 4) {
            hints.clear();
            assertEquals(-1, hints.findPage(1));
            Map<Integer, Integer> model = new HashMap<>();
            for (int step = 0; step < 3000; step++) {
                int pageId = random.nextInt() >>> 32 - bits;
                int free = random.nextInt(8) == 0 ? -random.nextInt(5) : random.nextInt(random.nextBoolean() ? 60 : 4090);
                hints.record(pageId, free);
                model.put(pageId, free);
                int needed = 1 + random.nextInt(random.nextBoolean() ? 60 : 4090);
                int found = hints.findPage(needed);
                if (found == -1) {
                    int most = model.values().stream().mapToInt(Integer::intValue).max().orElseThrow();
                    assertTrue(most < needed + LARGEST_STEP, needed + " bytes not found, though a page has " + most);
                } else {
                    assertTrue(model.getOrDefault(found, -1) >= needed, "page " + found + " for " + needed);
                }
            }
        }
    }

    @Test
    @DisplayName("A short row does not take the room a long row needs while a fuller page has room for it")
    void tightestPageIsPreferred() {
        // given
        hints.record(1, 4000);
        hints.record(2, 100);
        hints.record(3, 900);

        // when, then
        assertEquals(2, hints.findPage(100));
        assertEquals(3, hints.findPage(101));
        assertEquals(1, hints.findPage(901));
        hints.record(1, 0);
        assertEquals(-1, hints.findPage(901));
    }
}
