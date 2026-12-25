package com.seon.seonsql.storage;

import com.seon.seonsql.storage.PageBounds.Answer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PageBoundsTest {
    private static final long MIN = Long.MIN_VALUE;
    private static final long MAX = Long.MAX_VALUE;

    private final PageBounds bounds = new PageBounds();
    private final PageBounds.Column column = bounds.of(3, 1000);

    private void fill(int pageId, long low, long high) {
        column.fill(pageId, column.open(pageId), low, high, true);
    }

    @Test
    @DisplayName("A page is excluded when no number between its bounds is asked for, up to both ends of a long")
    void excluded() {
        long[] numbers = {MIN, MIN + 1, -2, -1, 0, 1, 2, MAX - 1, MAX};
        for (long low : numbers) {
            for (long high : numbers) {
                if (low > high) {
                    continue;
                }
                fill(70, low, high);
                for (long from : numbers) {
                    for (long to : numbers) {
                        boolean isOverlap = from <= to && from <= high && low <= to;
                        boolean isInside = from <= low && high <= to;
                        assertEquals(isOverlap ? Answer.MAY_MATCH : Answer.EXCLUDED, column.look(70, from, to, false),
                                () -> from + ".." + to);
                        assertEquals(isInside ? Answer.EXCLUDED : Answer.MAY_MATCH, column.look(70, from, to, true),
                                () -> "not " + from + ".." + to);
                    }
                }
            }
        }
    }

    @Test
    @DisplayName("A page of NULL matches nothing, one with a number left out may match everything")
    void withoutNumbers() {
        fill(1, MAX, MIN);
        column.fill(2, column.open(2), 5, 5, false);
        column.fill(3, column.open(3), MAX, MIN, false);

        for (boolean isNegated : new boolean[] {false, true}) {
            assertEquals(Answer.EXCLUDED, column.look(1, MIN, MAX, isNegated));
            assertEquals(Answer.MAY_MATCH, column.look(2, 6, 7, isNegated));
            assertEquals(Answer.MAY_MATCH, column.look(3, 6, 7, isNegated));
        }
    }

    @Test
    @DisplayName("A box is only filled by the reader that opened it last, and not once a writer removed it")
    void tickets() {
        long first = column.open(5);
        assertEquals(Answer.UNKNOWN, column.look(5, 0, 0, false));
        long second = column.open(5);
        column.fill(5, first, 100, 100, true);
        assertEquals(Answer.UNKNOWN, column.look(5, 0, 0, false));

        bounds.forget(5);
        column.fill(5, second, 100, 100, true);
        assertEquals(Answer.UNKNOWN, column.look(5, 0, 0, false));

        long third = column.open(5);
        bounds.forget(6);
        column.fill(5, third, 100, 100, true);
        assertEquals(Answer.EXCLUDED, column.look(5, 0, 0, false));
        column.fill(5, third, 0, 100, true);
        assertEquals(Answer.EXCLUDED, column.look(5, 0, 0, false));

        bounds.forget(5);
        assertEquals(Answer.UNKNOWN, column.look(5, 0, 0, false));
        assertEquals(Answer.UNKNOWN, column.look(100_000, 0, 0, false));
    }

    @Test
    @DisplayName("Pages far apart and in any order keep their own boxes")
    void scatteredPages() {
        Random random = new Random(29);
        Map<Integer, Long> expected = new HashMap<>();
        for (int i = 0; i < 20_000; i++) {
            int pageId = random.nextInt(3) == 0 ? random.nextInt(1_000_000) : 5000 + random.nextInt(300);
            if (random.nextInt(4) == 0) {
                bounds.forget(pageId);
                expected.remove(pageId);
            } else {
                fill(pageId, i, i);
                expected.put(pageId, (long) i);
            }
            int asked = random.nextInt(3) == 0 ? random.nextInt(1_000_000) : 5000 + random.nextInt(300);
            Long number = expected.get(asked);
            assertEquals(number == null ? Answer.UNKNOWN : Answer.MAY_MATCH, column.look(asked, number == null ? 0 : number, i, false));
            assertEquals(number == null ? Answer.UNKNOWN : Answer.EXCLUDED, column.look(asked, i + 1, MAX, false));
        }
        expected.forEach((pageId, number) -> assertEquals(Answer.EXCLUDED, column.look(pageId, number, number, true)));
    }

    @Test
    @DisplayName("After clear a reader that goes on neither skips nor fills, and the column starts anew")
    void clear() {
        fill(5, 100, 100);
        long ticket = column.open(6);
        bounds.clear();

        assertEquals(Answer.MAY_MATCH, column.look(5, 0, 0, false));
        assertFalse(column.fill(6, ticket, 100, 100, true));
        PageBounds.Column anew = bounds.of(3, 1000);
        assertEquals(Answer.UNKNOWN, anew.look(5, 0, 0, false));
        assertEquals(Answer.UNKNOWN, anew.look(6, 0, 0, false));
        assertFalse(anew.fill(6, ticket, 100, 100, true));
    }

    @Test
    @DisplayName("A column whose pages all hold the same range is dropped until the table has doubled, others stay")
    void dropped() {
        PageBounds.Column mixed = bounds.of(7, 10);
        PageBounds.Column sorted = bounds.of(8, 10);
        for (int pageId = 0; pageId < 10; pageId++) {
            assertEquals(pageId >= 7, mixed.fill(pageId, mixed.open(pageId), pageId, 1000 - pageId, true));
            assertEquals(pageId >= 7, sorted.fill(pageId, sorted.open(pageId), 100 * pageId, 100 * pageId + 99, true));
        }
        mixed.dropUnlessUseful(1001, 2000, false);
        sorted.dropUnlessUseful(0, 2000, false);
        assertSame(mixed, bounds.of(7, 10), "every page was skipped");
        assertSame(sorted, bounds.of(8, 10), "a search for one value skips nine pages");

        for (int pageId = 0; pageId < 10; pageId++) {
            mixed.fill(pageId, mixed.open(pageId), pageId, 1000 - pageId, true);
        }
        mixed.dropUnlessUseful(500, 500, false);
        assertNull(bounds.of(7, 10));
        assertEquals(Answer.MAY_MATCH, mixed.look(1, 5000, 5000, false));
        assertNull(bounds.of(7, 19));
        assertNotNull(bounds.of(7, 20));
        assertEquals(Answer.UNKNOWN, bounds.of(7, 20).look(1, 5000, 5000, false));
        assertTrue(bounds.of(8, 20) == sorted);
    }
}
