package com.seonsql.engine;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class DatabaseRegistry {
    private static final Map<String, SeonDatabase> INSTANCES = new ConcurrentHashMap<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(DatabaseRegistry::closeAll));
    }

    private DatabaseRegistry() {
    }

    public static SeonDatabase getOrOpen(String canonicalKey, Path basePath) {
        return INSTANCES.compute(canonicalKey, (k, existing) -> {
            if (existing != null && !existing.isClosed()) {
                return existing;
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

    public static void simulateCrashAndRemove(String canonicalKey) {
        SeonDatabase db = INSTANCES.remove(canonicalKey);
        if (db != null) {
            db.simulateCrashForTest();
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
