package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.LockManager.LockHandle;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;

/**
 * Transaction state. Used by one thread at a time (the owning connection serializes access), but another one may end it.
 * @implNote only the thread of a statement releases what the statement holds: when the statement ends or, if that ran
 * out of stack, when the transaction does. What the transaction holds is added before a look at isEnded, and taken after
 * markEnded: so one of the two threads finds it.
 */
public final class Transaction {
    /**
     * A point the user can go back to: all changes and row locks from the marks on are later than it.
     * @param id number by which the JDBC driver tells its savepoints apart, 0 for one set by SQL
     */
    public record UserSavepoint(String name, int id, int rowUndoMark, int rowLockMark, int tempUndoMark) {
    }

    private static final AtomicIntegerFieldUpdater<Transaction> STATE = AtomicIntegerFieldUpdater.newUpdater(Transaction.class, "state");
    private static final int ACTIVE = 0;
    private static final int ENDING = 1;
    private static final int ENDED = 2;
    private static final long[] NO_ROW_LOCKS = {};
    private static final RowChanges NO_ROW_CHANGES = new RowChanges();

    /** 0 until the transaction is about to change or lock a row: one that only reads never gets an id. */
    private volatile long txId;
    private final int isolationLevel;
    private volatile int state = ACTIVE;
    private volatile boolean writer;
    private volatile boolean exclusiveWriter;
    private volatile boolean failed;
    private int statementDepth;
    /** The thread whose statement may hold a snapshot or read locks, else null. A thread only looks for itself here. */
    private Thread statementThread;
    private StatementLimit limit = StatementLimit.NONE;
    private LockHandle writerPermit;
    private Savepoint txScope;
    private Savepoint stmtScope;
    private volatile Snapshot txSnapshot;
    private Snapshot stmtSnapshot;
    private boolean loggedWal;
    // the collections are made on first use: a transaction that only reads needs almost none of them
    private Set<Integer> dirtyPages = Set.of();
    private Set<Integer> loggedNewPages = Set.of();
    private RowChanges rowUndoLog = NO_ROW_CHANGES;
    private int stmtRowUndoMark;
    /** Keys of the locked rows in the order they were locked, followed by zeros. */
    private long[] rowLocks = NO_ROW_LOCKS;
    private int rowLockCount;
    /** Row locks from here on were added by the running statement. */
    private int stmtRowLockMark;
    /** Oldest first, null until the first one is set. */
    private List<UserSavepoint> userSavepoints;
    /** Null until a statement uses a global temporary table. */
    private TempRows tempRows;
    /** Replaced as a whole: the thread that ends the transaction may look into it at any time. */
    private volatile Map<String, LockHandle> tableWriteLocks = Map.of();
    private Map<String, LockHandle> statementReadLocks = Map.of();

    public Transaction(long txId) {
        this(txId, Connection.TRANSACTION_READ_COMMITTED);
    }

    public Transaction(long txId, int isolationLevel) {
        this.txId = txId;
        this.isolationLevel = isolationLevel;
    }

    /** @return 0 while the transaction has no id */
    public long getTxId() {
        return txId;
    }

    /** Sets the id, also in the snapshots that are open already, so that they show the changes about to be made. */
    public void setTxId(long txId) {
        for (Snapshot open : new Snapshot[] {txSnapshot, stmtSnapshot}) {
            if (open != null) {
                open.setSelfTxId(txId);
            }
        }
        this.txId = txId;
    }

    public int getIsolationLevel() {
        return isolationLevel;
    }

    public boolean isRepeatableRead() {
        return isolationLevel == Connection.TRANSACTION_REPEATABLE_READ;
    }

    /** @return false from the beginning of the commit or rollback on */
    public boolean isActive() {
        return state == ACTIVE;
    }

    /** @return true only for the first caller, who then has to commit or roll back */
    public boolean tryEnd() {
        return STATE.compareAndSet(this, ACTIVE, ENDING);
    }

    /** Must come after the changes are undone or handed over, and before the last look at what the transaction holds. */
    public void markEnded() {
        state = ENDED;
    }

    /** @return true when whoever gives the transaction something to hold has to release it as well */
    public boolean isEnded() {
        return state == ENDED;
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

    public synchronized void becomeDmlWriter(LockHandle permit) {
        this.writerPermit = permit;
        this.writer = true;
        this.exclusiveWriter = false;
    }

    public synchronized void becomeWriter(LockHandle permit, Savepoint scope) {
        this.writerPermit = permit;
        this.txScope = scope;
        this.writer = true;
        this.exclusiveWriter = true;
    }

    public synchronized LockHandle takeWriterPermit() {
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

    /** Two threads may get the same one: to release a snapshot twice is harmless. */
    public Snapshot takeTxSnapshot() {
        Snapshot snap = txSnapshot;
        if (snap != null) {
            txSnapshot = null;
        }
        return snap;
    }

    public Snapshot getStatementSnapshot() {
        return stmtSnapshot;
    }

    public void setStatementSnapshot(Snapshot snapshot) {
        this.stmtSnapshot = snapshot;
    }

    /** @return the active visibility snapshot for the current statement (tx snapshot in RR, stmt snapshot in RC) */
    public Snapshot activeSnapshot() {
        return isRepeatableRead() ? txSnapshot : stmtSnapshot;
    }

    /** Has to come before the statement of the current thread holds anything. */
    public void openStatement() {
        statementThread = Thread.currentThread();
    }

    /** @return true from openStatement until releaseStatementLocks, on the thread of the statement only */
    public boolean isStatementOpenHere() {
        return statementThread == Thread.currentThread();
    }

    /** Makes an open statement one of the current thread. The caller has to know that no thread runs it any more. */
    public void adoptStatement() {
        if (statementThread != null) {
            openStatement();
        }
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
        this.stmtRowLockMark = rowLockCount;
    }

    public int getStatementRowUndoMark() {
        return stmtRowUndoMark;
    }

    /** The marks stay right: a failed statement only takes back what it logged and locked itself. */
    public void addUserSavepoint(String name, int id) {
        if (userSavepoints == null) {
            userSavepoints = new ArrayList<>();
        }
        userSavepoints.add(new UserSavepoint(name, id, rowUndoLog.size(), rowLockCount, tempRows == null ? 0 : tempRows.undoMark()));
    }

    /**
     * @param id 0 for the latest savepoint of that name, else only the one with this number
     * @return its position, or -1
     */
    public int findUserSavepoint(String name, int id) {
        int at = userSavepoints == null ? -1 : userSavepoints.size() - 1;
        while (at >= 0 && (id == 0 ? !userSavepoints.get(at).name().equalsIgnoreCase(name) : userSavepoints.get(at).id() != id)) {
            at--;
        }
        return at;
    }

    public UserSavepoint getUserSavepoint(int position) {
        return userSavepoints.get(position);
    }

    /** Forgets the savepoints from a position on; the changes made since then stay. */
    public void dropUserSavepoints(int from) {
        userSavepoints.subList(from, userSavepoints.size()).clear();
    }

    public boolean hasUserSavepoint() {
        return userSavepoints != null && !userSavepoints.isEmpty();
    }

    /** @return null while the transaction has not used a global temporary table */
    public TempRows getTempRows() {
        return tempRows;
    }

    public TempRows openTempRows() {
        tempRows = tempRows == null ? new TempRows() : tempRows;
        return tempRows;
    }

    public void addRowUndo(String tableName, RecordId rid, boolean isDelete) {
        if (rowUndoLog == NO_ROW_CHANGES) {
            rowUndoLog = new RowChanges();
        }
        rowUndoLog.add(tableName, rid, isDelete);
    }

    public RowChanges getRowUndoLog() {
        return rowUndoLog;
    }

    /** @return the removed changes */
    public RowChanges truncateRowUndoLog(int mark) {
        return mark < rowUndoLog.size() ? rowUndoLog.cut(mark) : NO_ROW_CHANGES;
    }

    /** @param key as LockManager returned it: a negative one belongs to a row that is registered already */
    public synchronized void registerRowLock(long key) {
        if (key < 0) {
            return;
        }
        if (rowLocks.length == 0) {
            rowLocks = new long[8];
        }
        rowLocks[rowLockCount++] = key;
        if (statementDepth == 0) {
            stmtRowLockMark = rowLockCount;
        }
        // only now: running out of memory must not lose a lock that is held
        if (rowLockCount == rowLocks.length) {
            rowLocks = Arrays.copyOf(rowLocks, rowLockCount + rowLockCount / 2);
        }
    }

    public synchronized void unregisterRowLock(long key) {
        int at = rowLockCount - 1;
        while (at >= 0 && rowLocks[at] != key) {
            at--;
        }
        if (at < 0) {
            return;
        }
        System.arraycopy(rowLocks, at + 1, rowLocks, at, rowLockCount - at - 1);
        rowLocks[--rowLockCount] = 0;
        if (at < stmtRowLockMark) {
            stmtRowLockMark--;
        }
    }

    public synchronized long[] takeStatementAddedRowLocks() {
        return takeRowLocks(stmtRowLockMark);
    }

    /** @return the keys of the rows that were locked after the first mark ones */
    public synchronized long[] takeRowLocks(int mark) {
        if (mark >= rowLockCount) {
            return NO_ROW_LOCKS;
        }
        long[] added = Arrays.copyOfRange(rowLocks, mark, rowLockCount);
        Arrays.fill(rowLocks, mark, rowLockCount, 0);
        rowLockCount = mark;
        stmtRowLockMark = Math.min(stmtRowLockMark, mark);
        return added;
    }

    public void clearStatementAddedRowLocks() {
        stmtRowLockMark = rowLockCount;
    }

    /** @return the keys of all locked rows, possibly followed by zeros */
    public synchronized long[] takeAllRowLocks() {
        long[] all = rowLocks;
        rowLocks = NO_ROW_LOCKS;
        rowLockCount = 0;
        stmtRowLockMark = 0;
        return all;
    }

    public boolean needsBeforeImage(int pageId) {
        return loggedNewPages.contains(pageId)
                || (txScope != null && !txScope.covers(pageId))
                || (stmtScope != null && !stmtScope.covers(pageId));
    }

    /** @return true when recovery needs this image: the first one of the page in the transaction scope */
    public boolean captureBeforeImage(int pageId, byte[] bytes) {
        addDirtyPage(pageId);
        Savepoint.PageImage image = new Savepoint.PageImage(bytes, rowUndoLog.size());
        if (stmtScope != null) {
            stmtScope.captureImage(pageId, image);
        }
        boolean isFirstImage = txScope != null && txScope.captureImage(pageId, image);
        return (loggedNewPages.contains(pageId) && loggedNewPages.remove(pageId)) || isFirstImage;
    }

    public void forgetTxImage(int pageId) {
        if (txScope != null) {
            txScope.forgetImage(pageId);
            if (txScope.covers(pageId)) {
                addLoggedNewPage(pageId);
            }
        }
    }

    /** Marks a page allocated by this writer that recovery adds to its table even when this transaction is undone. */
    public void recordLoggedNewPage(int pageId) {
        if (txScope != null) {
            addLoggedNewPage(pageId);
        }
    }

    private void addLoggedNewPage(int pageId) {
        if (loggedNewPages.isEmpty()) {
            loggedNewPages = new HashSet<>();
        }
        loggedNewPages.add(pageId);
    }

    private void addDirtyPage(int pageId) {
        if (dirtyPages.isEmpty()) {
            dirtyPages = new LinkedHashSet<>();
        }
        dirtyPages.add(pageId);
    }

    public void recordNewPage(int pageId) {
        addDirtyPage(pageId);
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

    public boolean hasWriteLock(String tableName) {
        return tableWriteLocks.containsKey(tableName.toLowerCase());
    }

    public synchronized void registerWriteLock(String tableName, LockHandle handle) {
        Map<String, LockHandle> locks = new LinkedHashMap<>(tableWriteLocks);
        locks.put(tableName.toLowerCase(), handle);
        tableWriteLocks = locks;
    }

    public boolean hasStatementReadLock(String tableName) {
        LockHandle handle = statementReadLocks.get(tableName.toLowerCase());
        return handle != null && handle.isHeld();
    }

    public void registerStatementReadLock(String tableName, LockHandle handle) {
        if (statementReadLocks.isEmpty()) {
            statementReadLocks = new LinkedHashMap<>();
        }
        statementReadLocks.put(tableName.toLowerCase(), handle);
    }

    public LockHandle removeStatementReadLock(String tableName) {
        return statementReadLocks.isEmpty() ? null : statementReadLocks.remove(tableName.toLowerCase());
    }

    /**
     * The last step of a statement, which holds nothing afterwards. Can be repeated when it ran out of stack.
     * @return lower-case names of the tables whose statement read locks were just released
     */
    public Set<String> releaseStatementLocks() {
        Map<String, LockHandle> released = statementReadLocks;
        for (LockHandle handle : released.values()) {
            handle.release();
        }
        statementReadLocks = Map.of();
        statementThread = null;
        return released.keySet();
    }

    /** @return lower-case names of the tables whose write locks were just released */
    public synchronized Set<String> releaseWriteLocks() {
        Map<String, LockHandle> released = tableWriteLocks;
        released.values().forEach(LockHandle::release);
        tableWriteLocks = Map.of();
        return released.keySet();
    }
}
