package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.type.Value;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BPlusTreeConcurrencyTest {
    /** Every tenth key is there all the time. */
    private static final int KEYS = 20_000;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(60)
    @DisplayName("While other keys are inserted and deleted and leaves split and merge, no search misses a key that is there all the time")
    void searchesFindEveryLastingKey(boolean unique) throws Exception {
        // given
        BPlusTree tree = new BPlusTree(6, 8, unique, new KeyReader() {
            @Override
            public IndexKey read(RecordId rid) {
                return key(rid.pageId());
            }

            @Override
            public IndexKey readCached(RecordId rid) {
                return read(rid);
            }
        });
        for (int k = 0; k < KEYS; k += 10) {
            tree.insertUnchecked(key(k), rid(k));
        }
        AtomicInteger writers = new AtomicInteger(2);
        AtomicInteger searches = new AtomicInteger();

        // when
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            List<Future<?>> results = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                int own = t + 1;
                results.add(threads.submit(() -> {
                    try {
                        for (int round = 0; round < 100; round++) {
                            for (int k = own; k < KEYS; k += 5) {
                                tree.insertUniqueChecking(key(k), rid(k), other -> true);
                            }
                            for (int k = own; k < KEYS; k += 5) {
                                assertTrue(tree.delete(key(k), rid(k)), "key " + k);
                            }
                        }
                    } finally {
                        writers.decrementAndGet();
                    }
                    return null;
                }));
            }
            for (int t = 0; t < 6; t++) {
                Random random = new Random(t);
                results.add(threads.submit(() -> {
                    while (writers.get() > 0) {
                        int k = random.nextInt(KEYS / 10 - 10) * 10;
                        assertEquals(List.of(rid(k)), tree.get(key(k)));
                        BPlusTree.KeyRange range = new BPlusTree.KeyRange(key(k), true, key(k + 90), true);
                        boolean isDescending = random.nextBoolean();
                        List<RecordId> lasting = tree.read(range, null, isDescending, Integer.MAX_VALUE).rids().stream()
                                .filter(rid -> rid.pageId() % 10 == 0).toList();
                        assertEquals(10, lasting.size());
                        assertEquals(rid(isDescending ? k + 90 : k), lasting.get(0));
                        assertTrue(tree.countUpTo(range, KEYS) >= 10);
                        searches.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> result : results) {
                result.get();
            }
        }

        // then
        assertTrue(searches.get() > 0, "precondition: searches ran beside the changes");
        assertEquals(KEYS / 10, tree.size());
        assertEquals(KEYS / 10, tree.scanAll().size());
    }

    private static IndexKey key(int k) {
        return new IndexKey(Value.ofInt(k));
    }

    private static RecordId rid(int k) {
        return new RecordId(k, 0);
    }
}
