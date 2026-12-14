package com.seonsql.tx;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public final class LockManager {
    private final Map<String, ReentrantReadWriteLock> locks = new ConcurrentHashMap<>();

    public ReentrantReadWriteLock getLock(String tableName) {
        return locks.computeIfAbsent(tableName.toLowerCase(), k -> new ReentrantReadWriteLock(true));
    }

    public Lock acquireRead(String tableName) {
        Lock lock = getLock(tableName).readLock();
        lock.lock();
        return lock;
    }

    public Lock acquireWrite(String tableName) {
        Lock lock = getLock(tableName).writeLock();
        lock.lock();
        return lock;
    }
}
