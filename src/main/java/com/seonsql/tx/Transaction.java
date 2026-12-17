package com.seonsql.tx;

import com.seonsql.tx.LockManager.LockHandle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Transaction state. Used by one thread at a time (the owning connection serializes access).
 * @implNote active/writer/failed are volatile because commit or rollback may come from another thread.
 */
public final class Transaction {
    private final long txId;
    private volatile boolean active = true;
    private volatile boolean writer;
    private volatile boolean failed;
    private int statementDepth;
    private LockHandle writerPermit;
    private Savepoint txScope;
    private Savepoint stmtScope;
    private final Set<Integer> dirtyPages = new LinkedHashSet<>();
    private final List<UndoEntry> indexJournal = new ArrayList<>();
    private final Map<String, LockHandle> tableWriteLocks = new LinkedHashMap<>();
    private final Map<String, LockHandle> statementReadLocks = new LinkedHashMap<>();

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

    public boolean isWriter() {
        return writer;
    }

    public boolean isFailed() {
        return failed;
    }

    public void markFailed() {
        this.failed = true;
    }

    public void becomeWriter(LockHandle permit, Savepoint scope) {
        this.writerPermit = permit;
        this.txScope = scope;
        this.writer = true;
    }

    public LockHandle takeWriterPermit() {
        LockHandle permit = writerPermit;
        writerPermit = null;
        return permit;
    }

    public Savepoint getTxScope() {
        return txScope;
    }

    public int enterStatement() {
        return ++statementDepth;
    }

    public int exitStatement() {
        statementDepth = Math.max(0, statementDepth - 1);
        return statementDepth;
    }

    public boolean isInStatement() {
        return statementDepth > 0;
    }

    public void setStatementScope(Savepoint scope) {
        this.stmtScope = scope;
    }

    public Savepoint getStatementScope() {
        return stmtScope;
    }

    public Savepoint takeStatementScope() {
        Savepoint scope = stmtScope;
        stmtScope = null;
        return scope;
    }

    public boolean needsBeforeImage(int pageId) {
        return (txScope != null && !txScope.covers(pageId)) || (stmtScope != null && !stmtScope.covers(pageId));
    }

    /** @return true when this is the first before-image of the page in the transaction scope */
    public boolean captureBeforeImage(int pageId, byte[] image) {
        dirtyPages.add(pageId);
        if (stmtScope != null) {
            stmtScope.captureImage(pageId, image);
        }
        return txScope != null && txScope.captureImage(pageId, image);
    }

    public void forgetTxImage(int pageId) {
        if (txScope != null) {
            txScope.forgetImage(pageId);
        }
    }

    public void recordNewPage(int pageId) {
        dirtyPages.add(pageId);
        if (txScope != null) {
            txScope.recordNewPage(pageId);
        }
        if (stmtScope != null) {
            stmtScope.recordNewPage(pageId);
        }
    }

    public void markSchemaChanged(String tableName) {
        String key = tableName.toLowerCase();
        if (txScope != null) {
            txScope.markSchemaChanged(key);
        }
        if (stmtScope != null) {
            stmtScope.markSchemaChanged(key);
        }
    }

    public Set<Integer> getDirtyPages() {
        return dirtyPages;
    }

    public void addIndexUndo(UndoEntry entry) {
        indexJournal.add(entry);
    }

    public List<UndoEntry> getIndexJournal() {
        return indexJournal;
    }

    public void truncateIndexJournal(int mark) {
        if (mark < indexJournal.size()) {
            indexJournal.subList(mark, indexJournal.size()).clear();
        }
    }

    public boolean hasWriteLock(String tableName) {
        return tableWriteLocks.containsKey(tableName.toLowerCase());
    }

    public void registerWriteLock(String tableName, LockHandle handle) {
        tableWriteLocks.put(tableName.toLowerCase(), handle);
    }

    public boolean hasStatementReadLock(String tableName) {
        return statementReadLocks.containsKey(tableName.toLowerCase());
    }

    public void registerStatementReadLock(String tableName, LockHandle handle) {
        statementReadLocks.put(tableName.toLowerCase(), handle);
    }

    public LockHandle removeStatementReadLock(String tableName) {
        return statementReadLocks.remove(tableName.toLowerCase());
    }

    /** @return lower-cased names of the tables whose read locks were released */
    public Set<String> releaseStatementLocks() {
        Set<String> released = new LinkedHashSet<>(statementReadLocks.keySet());
        RuntimeException first = releaseAll(statementReadLocks, null);
        if (first != null) {
            throw first;
        }
        return released;
    }

    /** @return lower-cased names of the tables whose locks were released */
    public Set<String> releaseAllLocks() {
        Set<String> released = new LinkedHashSet<>(statementReadLocks.keySet());
        released.addAll(tableWriteLocks.keySet());
        RuntimeException first = releaseAll(statementReadLocks, null);
        first = releaseAll(tableWriteLocks, first);
        if (first != null) {
            throw first;
        }
        return released;
    }

    private static RuntimeException releaseAll(Map<String, LockHandle> handles, RuntimeException first) {
        List<LockHandle> toRelease = new ArrayList<>(handles.values());
        handles.clear();
        for (int i = toRelease.size() - 1; i >= 0; i--) {
            try {
                toRelease.get(i).release();
            } catch (RuntimeException e) {
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        return first;
    }
}
