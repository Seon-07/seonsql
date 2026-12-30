package com.seon.seonsql.catalog;

import com.seon.seonsql.type.DataType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogLookupTest {
    @Test
    @Timeout(60)
    @DisplayName("While tables are created, dropped and restored, a lookup never misses a table that stays")
    void lookupFindsLastingTable() throws Exception {
        // given
        CatalogManager catalog = new CatalogManager(null);
        catalog.registerTable(table("Lasting"));
        byte[] image = catalog.serializeToBytes();
        CatalogManager.Snapshot snapshot = catalog.snapshot();
        AtomicBoolean isDone = new AtomicBoolean();

        // when
        try (ExecutorService threads = Executors.newFixedThreadPool(2)) {
            List<Future<?>> readers = List.of(
                    threads.submit(() -> {
                        while (!isDone.get()) {
                            assertTrue(catalog.hasTable("lasting"));
                        }
                    }),
                    threads.submit(() -> {
                        while (!isDone.get()) {
                            assertEquals("Lasting", catalog.getTable("LASTING").getTableName());
                        }
                    }));
            try {
                for (int i = 0; i < 5_000; i++) {
                    catalog.registerTable(table("t" + i));
                    assertTrue(catalog.hasTable("T" + i));
                    if (i % 3 == 0) {
                        catalog.dropTable("t" + i);
                    } else if (i % 3 == 1) {
                        catalog.restore(snapshot);
                    } else {
                        catalog.restoreAll(image);
                    }
                    assertFalse(catalog.hasTable("t" + i));
                }
            } finally {
                isDone.set(true);
            }
            for (Future<?> reader : readers) {
                reader.get();
            }
        }

        // then
        assertEquals(List.of("Lasting"), catalog.getAllTables().stream().map(TableMetadata::getTableName).toList());
    }

    private static TableMetadata table(String name) {
        return new TableMetadata(name, List.of(new ColumnDefinition("id", DataType.INT, false, false, false, false, null, 0, 0, 0)), List.of("id"),
                List.of(), List.of(), List.of(), 1);
    }
}
