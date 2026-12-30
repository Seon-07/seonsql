package com.seon.seonsql.catalog;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(60)
class TablePageListTest {
    @Test
    @DisplayName("Random adds, removals and resets match a plain list, and lists handed out before stay as they were")
    void sameAsPlainList() {
        for (long seed = 0; seed < 200; seed++) {
            // given
            Random random = new Random(seed);
            List<Integer> expected = new ArrayList<>(List.of(4, 5, 9));
            if (seed % 3 == 0) {
                Collections.swap(expected, 0, 2);
            }
            TableMetadata table = table(expected);
            Map<List<Integer>, List<Integer>> handedOut = new HashMap<>();
            List<List<Integer>> lists = new ArrayList<>();
            int nextPage = 10;

            // when / then
            for (int i = 0; i < 600; i++) {
                int action = random.nextInt(20);
                // seeds divisible by 3 also add pages out of order, as concurrent inserts do
                int page = seed % 3 == 0 ? random.nextInt(80) : random.nextInt(nextPage);
                if (action < 9) {
                    page = seed % 3 == 0 ? page : nextPage++;
                    table.addPageId(page);
                    if (!expected.contains(page)) {
                        expected.add(page);
                    }
                } else if (action < 13) {
                    table.removePageId(page);
                    expected.remove(Integer.valueOf(page));
                } else if (action == 13) {
                    int count = random.nextInt(expected.size() + 3);
                    table.resetTo(count, 7);
                    expected = new ArrayList<>(expected.subList(0, Math.min(count, expected.size())));
                } else if (action < 16) {
                    lists.add(table.getPageIds());
                    lists.add(List.copyOf(expected));
                }
                assertEquals(expected.contains(page), table.hasPageId(page));
                assertEquals(expected.size(), table.pageCount());
                assertEquals(expected.isEmpty() ? -1 : expected.get(expected.size() - 1), table.lastPageId());
            }
            assertEquals(expected, table.getPageIds(), "seed " + seed);
            for (int i = 0; i < expected.size(); i++) {
                assertEquals(expected.get(i), table.pageIdAt(i));
            }
            for (int i = 0; i < lists.size(); i += 2) {
                assertEquals(lists.get(i + 1), lists.get(i), "seed " + seed);
            }
        }
    }

    @Test
    @DisplayName("Positions behind the last page are out of bounds and a list handed out cannot be changed")
    void bounds() {
        // given
        TableMetadata table = table(List.of(1, 2, 3));
        table.removePageId(3);
        List<Integer> pages = table.getPageIds();

        // when / then
        assertThrows(IndexOutOfBoundsException.class, () -> table.pageIdAt(2));
        assertThrows(IndexOutOfBoundsException.class, () -> pages.get(2));
        assertThrows(UnsupportedOperationException.class, () -> pages.add(4));
        assertThrows(UnsupportedOperationException.class, () -> pages.remove(0));
    }

    @Test
    @DisplayName("A reader that walks the pages while others are added and dropped sees one moment of the table")
    void readersSeeOneMoment() throws Exception {
        // given
        TableMetadata table = table(List.of(0));
        AtomicBoolean isDone = new AtomicBoolean();
        AtomicReference<String> failure = new AtomicReference<>();
        Thread reader = new Thread(() -> {
            while (!isDone.get()) {
                List<Integer> pages = table.getPageIds();
                int previous = -1;
                for (int page : pages) {
                    if (page <= previous) {
                        failure.set(page + " after " + previous);
                    }
                    previous = page;
                }
            }
        });
        reader.start();

        // when
        int nextPage = 1;
        for (int round = 0; round < 3000; round++) {
            int kept = table.pageCount();
            for (int i = 0; i < 20; i++) {
                table.addPageId(nextPage++);
            }
            if (round % 2 == 0) {
                table.resetTo(kept, 1);
            } else {
                for (int i = 1; i < 20; i++) {
                    table.removePageId(nextPage - i);
                }
            }
        }
        isDone.set(true);
        reader.join();

        // then
        assertNull(failure.get());
        assertEquals(1501, table.pageCount());
    }

    @Test
    @DisplayName("The number of pages can be asked for while another thread holds the page list")
    void pageCountDoesNotWait() throws Exception {
        // given
        TableMetadata table = table(List.of(4, 5, 9));
        table.addPageId(12);

        // when
        int count;
        synchronized (table) {
            count = CompletableFuture.supplyAsync(table::pageCount).get(20, TimeUnit.SECONDS);
        }

        // then
        assertEquals(4, count);
    }

    private static TableMetadata table(List<Integer> pageIds) {
        return new TableMetadata("t", List.of(), List.of(), List.of(), List.of(), pageIds, 0);
    }
}
