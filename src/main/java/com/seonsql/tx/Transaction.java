package com.seonsql.tx;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.Lock;

public final class Transaction {
    private final long txId;
    private final List<UndoEntry> undoLog = new ArrayList<>();
    private final Map<String, Lock> heldWriteLocks = new LinkedHashMap<>();
    private final Map<String, Lock> heldReadLocks = new LinkedHashMap<>();
    private final Set<Integer> dirtyPages = new LinkedHashSet<>();
    private final Set<Integer> loggedBeforePages = new LinkedHashSet<>();
    private boolean catalogModified = false;
    private boolean active = true;

    public Transaction(long txId) {
        this.txId = txId;
    }

    public long getTxId() {
        return txId;
    }

    public boolean isActive() {
        return active;
    }

    public void markInactive() {
        this.active = false;
    }

    public void addUndo(UndoEntry entry) {
        undoLog.add(entry);
    }

    public List<UndoEntry> getUndoLog() {
        return undoLog;
    }

    public boolean hasWriteLock(String tableName) {
        return heldWriteLocks.containsKey(tableName.toLowerCase());
    }

    public boolean hasReadLock(String tableName) {
        return heldReadLocks.containsKey(tableName.toLowerCase()) || heldWriteLocks.containsKey(tableName.toLowerCase());
    }

    public void registerWriteLock(String tableName, Lock lock) {
        heldWriteLocks.put(tableName.toLowerCase(), lock);
    }

    public void registerReadLock(String tableName, Lock lock) {
        heldReadLocks.put(tableName.toLowerCase(), lock);
    }

    public void recordDirtyPage(int pageId) {
        dirtyPages.add(pageId);
    }

    public Set<Integer> getDirtyPages() {
        return dirtyPages;
    }

    public boolean markBeforeImageLogged(int pageId) {
        return loggedBeforePages.add(pageId);
    }

    public boolean isCatalogModified() {
        return catalogModified;
    }

    public void markCatalogModified() {
        this.catalogModified = true;
    }

    public void releaseAllLocks() {
        List<Lock> reads = new ArrayList<>(heldReadLocks.values());
        heldReadLocks.clear();
        for (int i = reads.size() - 1; i >= 0; i--) {
            reads.get(i).unlock();
        }
        List<Lock> writes = new ArrayList<>(heldWriteLocks.values());
        heldWriteLocks.clear();
        for (int i = writes.size() - 1; i >= 0; i--) {
            writes.get(i).unlock();
        }
    }
}
