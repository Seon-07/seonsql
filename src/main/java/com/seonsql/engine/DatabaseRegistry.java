package com.seonsql.engine;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Open databases by key; a file database stays open until JVM shutdown, which checkpoints and closes it. */
public final class DatabaseRegistry {
    private static final Map<String, SeonDatabase> INSTANCES = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(DatabaseRegistry::closeAll));
    }

    private DatabaseRegistry() {
    }

    /**
     * Returns the shared instance; a poisoned file database is closed and reopened, which replays its WAL.
     * @implNote a poisoned in-memory database is kept as is: reopening it would silently drop all data
     */
    public static SeonDatabase getOrOpen(String canonicalKey, Path basePath) {
        return INSTANCES.compute(canonicalKey, (k, existing) -> {
            if (existing != null && !existing.isClosed()) {
                if (!existing.isPoisoned() || existing.isInMemory()) {
                    return existing;
                }
                existing.close();
            }
            return new SeonDatabase(canonicalKey, basePath, SeonDatabase.DEFAULT_BUFFER_POOL_SIZE);
        });
    }

    public static void closeAndRemove(String canonicalKey) {
        SeonDatabase db = INSTANCES.remove(canonicalKey);
        if (db != null) {
            db.close();
        }
    }

    public static void closeAll() {
        for (String key : INSTANCES.keySet()) {
            SeonDatabase db = INSTANCES.remove(key);
            if (db != null) {
                try {
                    db.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
