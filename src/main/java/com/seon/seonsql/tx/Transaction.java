package com.seon.seonsql.tx;

import com.seon.seonsql.tx.LockManager.LockHandle;
import com.seon.seonsql.tx.LockManager.RowLockKey;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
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
    private final int isolationLevel;
    private volatile boolean active = true;
    private volatile boolean writer;
    private volatile boolean exclusiveWriter;
    private volatile boolean failed;
    private int statementDepth;
    private StatementLimit limit = StatementLimit.NONE;
    private LockHandle writerPermit;
    private Savepoint txScope;
    private Savepoint stmtScope;
    private Snapshot txSnapshot;
    private Snapshot stmtSnapshot;
    private boolean loggedWal;
    private final Set<Integer> dirtyPages = new LinkedHashSet<>();
    private final Set<Integer> loggedNewPages = new HashSet<>();
    private final List<UndoEntry> indexJournal = new ArrayList<>();
    private final List<RowUndo> rowUndoLog = new ArrayList<>();
    private int stmtRowUndoMark;
    private final Set<RowLockKey> rowLocks = new LinkedHashSet<>();
    private final List<RowLockKey> stmtAddedRowLocks = new ArrayList<>();
    private final Map<String, LockHandle> tableWriteLocks = new LinkedHashMap<>();
    private final Map<String, LockHandle> statementReadLocks = new LinkedHashMap<>();

    public Transaction(long txId) {
        this(txId, Connection.TRANSACTION_READ_COMMITTED);
    }

    public Transaction(long txId, int isolationLevel) {
        this.txId = txId;
        this.isolationLevel = isolationLevel;
    }

    public long getTxId() {
        return txId;
    }

    public int getIsolationLevel() {
        return isolationLevel;
    }

    public boolean isRepeatableRead() {
        return isolationLevel == Connection.TRANSACTION_REPEATABLE_READ;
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

    public boolean isExclusiveWriter() {
        return exclusiveWriter;
    }

    public boolean isFailed() {
        return failed;
    }

    public void markFailed() {
        this.failed = true;
    }

    /** @return the limit of the running statement, NONE between statements and while one is undone */
    public StatementLimit getLimit() {
        return limit;
    }

    public void setLimit(StatementLimit limit) {
        this.limit = limit;
    }

    public boolean hasLoggedWal() {
        return loggedWal;
    }

    public void markLoggedWal() {
        this.loggedWal = true;
    }

    public void becomeDmlWriter(LockHandle permit) {
        this.writerPermit = permit;
        this.writer = true;
        this.exclusiveWriter = false;
    }

    public void becomeWriter(LockHandle permit, Savepoint scope) {
        this.writerPermit = permit;
        this.txScope = scope;
        this.writer = true;
        this.exclusiveWriter = true;
    }

    public LockHandle takeWriterPermit() {
        LockHandle permit = writerPermit;
        writerPermit = null;
        return permit;
    }

    public Savepoint getTxScope() {
        return txScope;
    }

    public Snapshot getTxSnapshot() {
        return txSnapshot;
    }

    public void setTxSnapshot(Snapshot snapshot) {
        this.txSnapshot = snapshot;
    }

    public Snapshot takeTxSnapshot() {
        Snapshot snap = txSnapshot;
        txSnapshot = null;
        return snap;
    }

    public Snapshot getStatementSnapshot() {
        return stmtSnapshot;
    }

    public void setStatementSnapshot(Snapshot snapshot) {
        this.stmtSnapshot = snapshot;
    }

    public Snapshot takeStatementSnapshot() {
        Snapshot snap = stmtSnapshot;
        stmtSnapshot = null;
        return snap;
    }

    /** @return the active visibility snapshot for the current statement (tx snapshot in RR, stmt snapshot in RC) */
    public Snapshot activeSnapshot() {
        return isRepeatableRead() ? txSnapshot : stmtSnapshot;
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

    public void markStatementUndo() {
        this.stmtRowUndoMark = rowUndoLog.size();
        this.stmtAddedRowLocks.clear();
    }

    public int getStatementRowUndoMark() {
        return stmtRowUndoMark;
    }

    public void addRowUndo(RowUndo undo) {
        rowUndoLog.add(undo);
    }

    public List<RowUndo> getRowUndoLog() {
        return rowUndoLog;
    }

    public void truncateRowUndoLog(int mark) {
        if (mark < rowUndoLog.size()) {
            rowUndoLog.subList(mark, rowUndoLog.size()).clear();
        }
    }

    public boolean registerRowLock(RowLockKey key) {
        boolean added = rowLocks.add(key);
        if (added && statementDepth > 0) {
            stmtAddedRowLocks.add(key);
        }
        return added;
    }

    public boolean hasRowLock(RowLockKey key) {
        return rowLocks.contains(key);
    }

    public void unregisterRowLock(RowLockKey key) {
        rowLocks.remove(key);
        stmtAddedRowLocks.remove(key);
    }

    public List<RowLockKey> takeStatementAddedRowLocks() {
        if (stmtAddedRowLocks.isEmpty()) {
            return List.of();
        }
        List<RowLockKey> added = new ArrayList<>(stmtAddedRowLocks);
        stmtAddedRowLocks.clear();
        for (RowLockKey key : added) {
            rowLocks.remove(key);
        }
        return added;
    }

    public void clearStatementAddedRowLocks() {
        stmtAddedRowLocks.clear();
    }

    public List<RowLockKey> takeAllRowLocks() {
        if (rowLocks.isEmpty()) {
            return List.of();
        }
        List<RowLockKey> all = new ArrayList<>(rowLocks);
        rowLocks.clear();
        stmtAddedRowLocks.clear();
        return all;
    }

    public boolean needsBeforeImage(int pageId) {
        return loggedNewPages.contains(pageId)
                || (txScope != null && !txScope.covers(pageId))
                || (stmtScope != null && !stmtScope.covers(pageId));
    }

    /** @return true when recovery needs this image: the first one of the page in the transaction scope */
    public boolean captureBeforeImage(int pageId, byte[] bytes) {
        dirtyPages.add(pageId);
        Savepoint.PageImage image = new Savepoint.PageImage(bytes, rowUndoLog.size());
        if (stmtScope != null) {
            stmtScope.captureImage(pageId, image);
        }
        boolean isFirstImage = txScope != null && txScope.captureImage(pageId, image);
        return loggedNewPages.remove(pageId) || isFirstImage;
    }

    public void forgetTxImage(int pageId) {
        if (txScope != null) {
            txScope.forgetImage(pageId);
            if (txScope.covers(pageId)) {
                loggedNewPages.add(pageId);
            }
        }
    }

    /** Marks a page allocated by this writer that recovery adds to its table even when this transaction is undone. */
    public void recordLoggedNewPage(int pageId) {
        if (txScope != null) {
            loggedNewPages.add(pageId);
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

    /** @return lower-case names of the tables whose statement read locks were just released */
    public Set<String> releaseStatementLocks() {
        if (statementReadLocks.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> names = new LinkedHashSet<>(statementReadLocks.keySet());
        for (LockHandle handle : statementReadLocks.values()) {
            handle.release();
        }
        statementReadLocks.clear();
        return names;
    }

    /** @return lower-case names of every table whose lock was just released */
    public Set<String> releaseAllLocks() {
        Set<String> names = new LinkedHashSet<>(releaseStatementLocks());
        if (!tableWriteLocks.isEmpty()) {
            names.addAll(tableWriteLocks.keySet());
            for (LockHandle handle : tableWriteLocks.values()) {
                handle.release();
            }
            tableWriteLocks.clear();
        }
        return names;
    }
}
