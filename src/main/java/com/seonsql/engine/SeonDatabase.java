package com.seonsql.engine;

import com.seonsql.banner.BannerPrinter;
import com.seonsql.catalog.CatalogManager;
import com.seonsql.catalog.ColumnDefinition;
import com.seonsql.catalog.IndexDefinition;
import com.seonsql.catalog.TableMetadata;
import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.index.BPlusTree;
import com.seonsql.index.IndexKey;
import com.seonsql.storage.BufferFrame;
import com.seonsql.storage.BufferPoolManager;
import com.seonsql.storage.DatabaseFileLock;
import com.seonsql.storage.DiskManager;
import com.seonsql.storage.FileDiskManager;
import com.seonsql.storage.MemoryDiskManager;
import com.seonsql.storage.PageWriteListener;
import com.seonsql.storage.RecordId;
import com.seonsql.storage.TableHeap;
import com.seonsql.tx.LockManager;
import com.seonsql.tx.LockManager.LockHandle;
import com.seonsql.tx.Savepoint;
import com.seonsql.tx.Savepoint.TableMark;
import com.seonsql.tx.Transaction;
import com.seonsql.tx.UndoEntry;
import com.seonsql.type.RowCodec;
import com.seonsql.type.Value;
import com.seonsql.wal.WalManager;
import com.seonsql.wal.WalRecord;
import com.seonsql.wal.WalRecordType;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

public final class SeonDatabase implements AutoCloseable {
    public static final int DEFAULT_BUFFER_POOL_SIZE = 512;
    private static final int CHECKPOINT_INTERVAL = 64;
    private static final long DEFAULT_WAL_CHECKPOINT_BYTES = 64L * 1024 * 1024;
    private static final System.Logger LOG = System.getLogger(SeonDatabase.class.getName());
    private static volatile Consumer<String> crashHook;

    private final String key;
    private final boolean inMemory;
    private final Path catalogPath;
    private final DatabaseFileLock fileLock;
    private final DiskManager diskManager;
    private final WalManager walManager;
    private final BufferPoolManager bufferPool;
    private final CatalogManager catalog;
    private final LockManager lockManager;
    private final Map<String, TableHeap> tableHeaps;
    private final Map<String, Map<String, BPlusTree>> tableIndexes;
    private final long walCheckpointBytes = Long.getLong("seonsql.walCheckpointBytes", DEFAULT_WAL_CHECKPOINT_BYTES);
    private final AtomicLong txIdGenerator = new AtomicLong(0);
    private final AtomicInteger commitsSinceCheckpoint = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong indexHitCount = new AtomicLong(0);
    private final AtomicLong fullScanCount = new AtomicLong(0);
    private final Map<Integer, Long> unsyncedBeforeImages = new ConcurrentHashMap<>();
    private final AtomicLong sequenceAdvances = new AtomicLong(0);
    // written only while holding the writer permit
    private volatile long persistedSequenceAdvances;
    // replaced as a whole under the writer permit, so metadata reads need no lock
    private volatile Map<String, TableMetadata> committedTables = Map.of();
    private volatile Transaction currentWriter;
    private volatile String poisonReason;

    public SeonDatabase(String key, Path basePath, int bufferPoolSize) {
        BannerPrinter.printOnce();
        this.key = key;
        this.inMemory = (basePath == null);
        this.lockManager = new LockManager();
        this.tableHeaps = new ConcurrentHashMap<>();
        this.tableIndexes = new ConcurrentHashMap<>();

        if (inMemory) {
            this.catalogPath = null;
            this.fileLock = null;
            this.diskManager = new MemoryDiskManager();
            this.walManager = new WalManager(null);
            this.catalog = new CatalogManager(null);
            this.bufferPool = new BufferPoolManager(diskManager, bufferPoolSize);
            this.bufferPool.setPageWriteListener(new WriterPageListener());
            return;
        }
        this.catalogPath = Path.of(basePath + ".cat");
        // before any other file is opened: recovery and checkpoint already write to them
        this.fileLock = DatabaseFileLock.acquire(basePath);
        DiskManager disk = null;
        WalManager wal = null;
        try {
            disk = new FileDiskManager(Path.of(basePath + ".db"));
            wal = new WalManager(Path.of(basePath + ".wal"));
            boolean recovered = recoverFromWal(disk, wal);
            this.catalog = new CatalogManager(catalogPath);
            this.diskManager = disk;
            this.walManager = wal;
            this.bufferPool = new BufferPoolManager(diskManager, bufferPoolSize);
            this.bufferPool.setPageWriteListener(new WriterPageListener());
            initTablesAndIndexes();
            this.committedTables = catalog.copyTables();
            // a WAL holding only a torn tail or a bare CHECKPOINT must be emptied before new records follow it
            if (recovered || walManager.size() > 0) {
                checkpoint();
            }
        } catch (RuntimeException | Error e) {
            closeQuietly(wal, disk, fileLock, e);
            throw e;
        }
    }

    private boolean recoverFromWal(DiskManager disk, WalManager wal) {
        List<WalRecord> records = wal.readRecordsSinceLastCheckpoint();
        if (records.isEmpty()) {
            return false;
        }
        Set<Long> committed = new HashSet<>();
        for (WalRecord r : records) {
            if (r.type() == WalRecordType.COMMIT) {
                committed.add(r.txId());
            }
        }
        for (int i = records.size() - 1; i >= 0; i--) {
            WalRecord r = records.get(i);
            if (!committed.contains(r.txId()) && r.type() == WalRecordType.PAGE_BEFORE && r.payload().length == DiskManager.PAGE_SIZE) {
                if (r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                    disk.writePage(r.pageId(), r.payload());
                }
            }
        }
        byte[] latestCatalog = null;
        for (WalRecord r : records) {
            if (!committed.contains(r.txId())) {
                continue;
            }
            if (r.type() == WalRecordType.PAGE_AFTER && r.payload().length == DiskManager.PAGE_SIZE) {
                disk.writePage(r.pageId(), r.payload());
            } else if (r.type() == WalRecordType.CATALOG_SNAPSHOT && r.payload().length > 0) {
                latestCatalog = r.payload();
            }
        }
        disk.sync();
        fireCrashHook("recovery.afterPages");
        if (latestCatalog != null) {
            CatalogManager.writeAtomically(catalogPath, latestCatalog);
        }
        return true;
    }

    private static void closeQuietly(WalManager wal, DiskManager disk, DatabaseFileLock fileLock, Throwable cause) {
        try {
            if (wal != null) {
                wal.close();
            }
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
        try {
            if (disk != null) {
                disk.close();
            }
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
        try {
            fileLock.close();
        } catch (RuntimeException e) {
            cause.addSuppressed(e);
        }
    }

    private void initTablesAndIndexes() {
        for (TableMetadata meta : catalog.getAllTables()) {
            String tKey = meta.getTableName().toLowerCase();
            TableHeap heap = new TableHeap(bufferPool, meta);
            tableHeaps.put(tKey, heap);
            rebuildIndexesForTable(meta);
        }
    }

    public String getKey() {
        return key;
    }

    public boolean isInMemory() {
        return inMemory;
    }

    public boolean isClosed() {
        return closed.get();
    }

    public CatalogManager getCatalog() {
        return catalog;
    }

    /** Table definitions as of the last committed DDL, by lower-case name. */
    Map<String, TableMetadata> committedTables() {
        return committedTables;
    }

    public BufferPoolManager getBufferPool() {
        return bufferPool;
    }

    public LockManager getLockManager() {
        return lockManager;
    }

    public long getIndexHitCount() {
        return indexHitCount.get();
    }

    public long getFullScanCount() {
        return fullScanCount.get();
    }

    public void recordIndexHit() {
        indexHitCount.incrementAndGet();
    }

    public void recordFullScan() {
        fullScanCount.incrementAndGet();
    }

    public TableHeap getTableHeap(String tableName) {
        return tableHeaps.computeIfAbsent(tableName.toLowerCase(), k -> new TableHeap(bufferPool, catalog.getTable(tableName)));
    }

    public void registerTableRuntime(TableMetadata meta) {
        String tKey = meta.getTableName().toLowerCase();
        tableHeaps.put(tKey, new TableHeap(bufferPool, meta));
        rebuildIndexesForTable(meta);
    }

    public void unregisterTableRuntime(String tableName) {
        String tKey = tableName.toLowerCase();
        tableHeaps.remove(tKey);
        tableIndexes.remove(tKey);
    }

    public Map<String, BPlusTree> getIndexesForTable(String tableName) {
        return tableIndexes.computeIfAbsent(tableName.toLowerCase(), k -> new ConcurrentHashMap<>());
    }

    public void rebuildIndexesForTable(TableMetadata meta) {
        String tKey = meta.getTableName().toLowerCase();
        Map<String, BPlusTree> idxMap = new ConcurrentHashMap<>();
        List<IndexDefinition> defs = collectEffectiveIndexes(meta);
        for (IndexDefinition def : defs) {
            idxMap.put(def.getName().toLowerCase(), new BPlusTree(def.isUnique()));
        }
        tableIndexes.put(tKey, idxMap);

        TableHeap heap = getTableHeap(meta.getTableName());
        List<TableHeap.HeapRow> rows = heap.scanAll();
        for (TableHeap.HeapRow hr : rows) {
            Value[] values = RowCodec.decode(hr.data(), meta.getColumns());
            for (IndexDefinition def : defs) {
                IndexKey key = extractIndexKey(meta, def, values);
                if (!key.hasNull()) {
                    idxMap.get(def.getName().toLowerCase()).insert(key, hr.rid());
                }
            }
        }
    }

    /**
     * Builds a tree for def from the heap without installing it, so a failure leaves the table untouched.
     * @throws SeonSqlException 23505 when a unique index meets a duplicate key
     */
    public BPlusTree buildIndex(TableMetadata meta, IndexDefinition def) {
        BPlusTree tree = new BPlusTree(def.isUnique());
        for (TableHeap.HeapRow hr : getTableHeap(meta.getTableName()).scanAll()) {
            IndexKey key = extractIndexKey(meta, def, RowCodec.decode(hr.data(), meta.getColumns()));
            if (key.hasNull()) {
                continue;
            }
            try {
                tree.insert(key, hr.rid());
            } catch (SeonSqlException e) {
                if (e.getSqlState() != SqlState.UNIQUE_VIOLATION) {
                    throw e;
                }
                throw new SeonSqlException(SqlState.UNIQUE_VIOLATION,
                        "Could not create unique index " + def.getName() + ": " + e.getMessage(), e);
            }
        }
        return tree;
    }

    public List<IndexDefinition> collectEffectiveIndexes(TableMetadata meta) {
        List<IndexDefinition> defs = new ArrayList<>();
        if (!meta.getPrimaryKeyColumns().isEmpty()) {
            defs.add(new IndexDefinition("__pk", meta.getTableName(), meta.getPrimaryKeyColumns(), true));
        }
        for (ColumnDefinition col : meta.getColumns()) {
            if (col.isUnique() && !col.isPrimaryKey()) {
                defs.add(new IndexDefinition("__uq_" + col.getName().toLowerCase(), meta.getTableName(), List.of(col.getName()), true));
            }
        }
        defs.addAll(meta.getIndexes());
        return defs;
    }

    public IndexKey extractIndexKey(TableMetadata meta, IndexDefinition def, Value[] values) {
        List<String> cols = def.getColumns();
        Value[] keyVals = new Value[cols.size()];
        for (int i = 0; i < cols.size(); i++) {
            int colIdx = meta.getColumnIndex(cols.get(i));
            keyVals[i] = values[colIdx];
        }
        return new IndexKey(keyVals);
    }

    public void insertIntoIndexes(TableMetadata meta, Value[] values, RecordId rid) {
        Map<String, BPlusTree> idxMap = getIndexesForTable(meta.getTableName());
        List<IndexDefinition> defs = collectEffectiveIndexes(meta);
        Transaction writer = currentWriter;
        List<IndexDefinition> inserted = new ArrayList<>();
        try {
            for (IndexDefinition def : defs) {
                IndexKey key = extractIndexKey(meta, def, values);
                if (key.hasNull()) {
                    continue;
                }
                String idxName = def.getName().toLowerCase();
                BPlusTree tree = idxMap.computeIfAbsent(idxName, k -> new BPlusTree(def.isUnique()));
                tree.insert(key, rid);
                if (writer != null) {
                    writer.addIndexUndo(new UndoEntry.IndexInsert(meta.getTableName(), idxName, key, rid));
                }
                inserted.add(def);
            }
        } catch (RuntimeException e) {
            for (IndexDefinition def : inserted) {
                IndexKey key = extractIndexKey(meta, def, values);
                String idxName = def.getName().toLowerCase();
                BPlusTree tree = idxMap.get(idxName);
                if (tree != null && tree.delete(key, rid) && writer != null) {
                    writer.addIndexUndo(new UndoEntry.IndexDelete(meta.getTableName(), idxName, key, rid));
                }
            }
            throw e;
        }
    }

    public void deleteFromIndexes(TableMetadata meta, Value[] values, RecordId rid) {
        Map<String, BPlusTree> idxMap = getIndexesForTable(meta.getTableName());
        Transaction writer = currentWriter;
        for (IndexDefinition def : collectEffectiveIndexes(meta)) {
            IndexKey key = extractIndexKey(meta, def, values);
            if (key.hasNull()) {
                continue;
            }
            String idxName = def.getName().toLowerCase();
            BPlusTree tree = idxMap.get(idxName);
            if (tree != null && tree.delete(key, rid) && writer != null) {
                writer.addIndexUndo(new UndoEntry.IndexDelete(meta.getTableName(), idxName, key, rid));
            }
        }
    }

    public Transaction beginTransaction() {
        return new Transaction(txIdGenerator.incrementAndGet());
    }

    /**
     * Promotes the transaction to the single database writer, waiting up to the lock timeout.
     * @throws SeonSqlException LOCK_TIMEOUT while another transaction holds the writer permit
     */
    public void ensureWriter(Transaction tx) {
        checkUsable(tx);
        if (tx.isWriter()) {
            return;
        }
        LockHandle permit = lockManager.acquireWriterPermit();
        Savepoint txScope;
        Savepoint statementScope;
        try {
            checkOpen();
            checkNotPoisoned();
            fireCrashHook("writer.begin");
            Map<String, TableMark> marks = tableMarks();
            txScope = new Savepoint(marks, 0);
            statementScope = tx.isInStatement() ? new Savepoint(marks, 0) : null;
            if (walManager.isEnabled()) {
                walManager.append(tx.getTxId(), WalRecordType.BEGIN, -1, null, false);
            }
        } catch (RuntimeException | Error e) {
            permit.release();
            throw e;
        }
        tx.becomeWriter(permit, txScope);
        if (statementScope != null) {
            tx.setStatementScope(statementScope);
        }
        currentWriter = tx;
    }

    /**
     * Must run before every DDL, CREATE/DROP SEQUENCE included: snapshots the catalog once per enclosing scope.
     * @param tableName table whose schema is about to change, or null for a sequence DDL
     */
    public void beforeCatalogChange(Transaction tx, String tableName) {
        ensureWriter(tx);
        CatalogManager.Snapshot image = null;
        for (Savepoint scope : new Savepoint[] {tx.getTxScope(), tx.getStatementScope()}) {
            if (scope != null && scope.getCatalogImage() == null) {
                if (image == null) {
                    image = catalog.snapshot();
                }
                scope.captureCatalogImage(image);
            }
        }
        if (tableName != null) {
            tx.markSchemaChanged(tableName);
        }
    }

    /**
     * NEXT VALUE FOR without the writer permit; the value stays consumed when the caller rolls back.
     * @implNote durable with the next writer commit, checkpoint or close; a crash before that may reissue it
     */
    public long nextSequenceValue(String sequenceName) {
        long value = catalog.nextSequenceValue(sequenceName);
        sequenceAdvances.incrementAndGet();
        return value;
    }

    private Map<String, TableMark> tableMarks() {
        Map<String, TableMark> marks = new HashMap<>();
        for (TableMetadata meta : catalog.getAllTables()) {
            marks.put(meta.getTableName().toLowerCase(), new TableMark(meta.pageCount(), meta.getAutoIncrementCounter()));
        }
        return marks;
    }

    private static void checkUsable(Transaction tx) {
        if (!tx.isActive()) {
            throw new SeonSqlException(SqlState.INVALID_TRANSACTION_STATE, "Transaction " + tx.getTxId() + " is no longer active");
        }
        if (tx.isFailed()) {
            throw new SeonSqlException(SqlState.INVALID_TRANSACTION_STATE,
                    "Transaction " + tx.getTxId() + " is aborted because a statement rollback failed; roll it back");
        }
    }

    /** @return true once the in-memory state or the WAL can no longer be trusted; only a reopen recovers */
    public boolean isPoisoned() {
        return poisonReason != null || walManager.isBroken();
    }

    void checkOpen() {
        if (closed.get()) {
            throw new SeonSqlException(SqlState.CONNECTION_CLOSED, "Database is closed: " + key);
        }
    }

    void checkNotPoisoned() {
        if (isPoisoned()) {
            throw poisonedError();
        }
    }

    private SeonSqlException poisonedError() {
        String reason = poisonReason != null ? poisonReason : "a WAL write or fsync failed";
        if (inMemory) {
            return new SeonSqlException(SqlState.DATABASE_POISONED, "In-memory database " + key
                    + " is unusable and is not reopened, because reopening would lose all of its data: " + reason);
        }
        return new SeonSqlException(SqlState.DATABASE_POISONED, "Database " + key + " must be reopened: " + reason);
    }

    private void poison(String reason, Throwable cause) {
        if (poisonReason == null) {
            poisonReason = reason;
        }
        LOG.log(System.Logger.Level.ERROR, "Database " + key + " poisoned (" + reason + "); reopen required", cause);
    }

    public void acquireWriteLock(Transaction tx, String tableName) {
        ensureWriter(tx);
        if (tx.hasWriteLock(tableName)) {
            return;
        }
        // Semaphore permits are not reentrant: drop our own read permit before asking for all of them
        LockHandle ownRead = tx.removeStatementReadLock(tableName);
        if (ownRead != null) {
            ownRead.release();
        }
        tx.registerWriteLock(tableName, lockManager.acquireWrite(tableName));
        checkNotPoisoned();
    }

    public void acquireStatementReadLock(Transaction tx, String tableName) {
        if (tx.hasWriteLock(tableName) || tx.hasStatementReadLock(tableName)) {
            return;
        }
        tx.registerStatementReadLock(tableName, lockManager.acquireRead(tableName));
        // a poisoned writer hands its table locks over without undoing its pages
        checkNotPoisoned();
    }

    private void discardMissingTables(Set<String> releasedTables) {
        for (String table : releasedTables) {
            if (!catalog.hasTable(table)) {
                lockManager.discardIfUnused(table);
            }
        }
    }

    public void beginStatement(Transaction tx) {
        checkNotPoisoned();
        checkOpen();
        checkUsable(tx);
        Savepoint scope = !tx.isInStatement() && tx.isWriter()
                ? new Savepoint(tableMarks(), tx.getIndexJournal().size())
                : null;
        tx.enterStatement();
        if (scope != null) {
            tx.setStatementScope(scope);
        }
    }

    /** Ends the outermost statement: undoes its effects when it failed, then releases its read locks. */
    public void endStatement(Transaction tx, boolean success) {
        if (tx.exitStatement() > 0) {
            return;
        }
        Savepoint scope = tx.takeStatementScope();
        // an interrupt left by a lock wait must not close the WAL or data FileChannel during cleanup
        boolean interrupted = Thread.interrupted();
        try {
            if (!success && scope != null && tx.isActive() && !isPoisoned()) {
                try {
                    restore(tx, scope);
                } catch (RuntimeException | Error e) {
                    tx.markFailed();
                    poison("statement rollback of transaction " + tx.getTxId() + " failed", e);
                }
            }
        } finally {
            try {
                discardMissingTables(tx.releaseStatementLocks());
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void restore(Transaction tx, Savepoint scope) {
        fireCrashHook("restore.begin");
        for (Map.Entry<Integer, byte[]> image : scope.getPageImages().entrySet()) {
            bufferPool.restorePage(image.getKey(), image.getValue());
        }
        if (scope.getCatalogImage() != null) {
            catalog.restore(scope.getCatalogImage());
            Set<String> liveTables = new HashSet<>();
            for (TableMetadata meta : catalog.getAllTables()) {
                String tKey = meta.getTableName().toLowerCase();
                liveTables.add(tKey);
                tableHeaps.put(tKey, new TableHeap(bufferPool, meta));
            }
            tableHeaps.keySet().retainAll(liveTables);
            tableIndexes.keySet().retainAll(liveTables);
        }
        // marks predate the lazily taken catalog image, so they win over it
        for (Map.Entry<String, TableMark> mark : scope.getTableMarks().entrySet()) {
            if (catalog.hasTable(mark.getKey())) {
                catalog.getTable(mark.getKey()).resetTo(mark.getValue().pageCount(), mark.getValue().autoIncrementCounter());
            }
        }
        for (String tKey : scope.getSchemaChangedTables()) {
            if (catalog.hasTable(tKey)) {
                rebuildIndexesForTable(catalog.getTable(tKey));
            }
        }
        List<UndoEntry> journal = tx.getIndexJournal();
        for (int i = journal.size() - 1; i >= scope.getIndexJournalMark(); i--) {
            UndoEntry entry = journal.get(i);
            String tKey = entry.tableName().toLowerCase();
            if (scope.getSchemaChangedTables().contains(tKey)) {
                continue;
            }
            Map<String, BPlusTree> idxMap = tableIndexes.get(tKey);
            BPlusTree tree = idxMap == null ? null : idxMap.get(entry.indexName());
            if (tree == null) {
                continue;
            }
            if (entry instanceof UndoEntry.IndexInsert) {
                tree.delete(entry.key(), entry.rid());
            } else {
                tree.insert(entry.key(), entry.rid());
            }
        }
        tx.truncateIndexJournal(scope.getIndexJournalMark());
    }

    /**
     * Makes the transaction durable and releases its locks.
     * @throws SeonSqlException DATABASE_POISONED when the COMMIT record may or may not be durable (outcome unknown)
     */
    public void commit(Transaction tx) {
        if (tx == null || !tx.isActive()) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (tx.isFailed() || (tx.isWriter() && isPoisoned())) {
                SeonSqlException rejected = isPoisoned() ? poisonedError()
                        : new SeonSqlException(SqlState.INVALID_TRANSACTION_STATE,
                                "Transaction " + tx.getTxId() + " was rolled back because a statement rollback had failed");
                try {
                    rollback(tx);
                } catch (RuntimeException rollbackFailure) {
                    rejected.addSuppressed(rollbackFailure);
                }
                throw rejected;
            }
            if (tx.isWriter() && walManager.isEnabled()) {
                boolean logged;
                // read before the snapshot is serialized: a later NEXT VALUE FOR stays pending for the next commit
                long sequenceMark = sequenceAdvances.get();
                try {
                    Savepoint txScope = tx.getTxScope();
                    boolean catalogChanged = txScope.getCatalogImage() != null
                            || sequenceMark != persistedSequenceAdvances
                            || !tableMarks().equals(txScope.getTableMarks());
                    logged = catalogChanged || !tx.getDirtyPages().isEmpty();
                    if (logged) {
                        for (int pageId : tx.getDirtyPages()) {
                            BufferFrame frame = bufferPool.fetchPage(pageId);
                            try {
                                walManager.append(tx.getTxId(), WalRecordType.PAGE_AFTER, pageId, frame.getData().clone(), false);
                            } finally {
                                bufferPool.unpinPage(pageId, false);
                            }
                        }
                        if (catalogChanged) {
                            walManager.append(tx.getTxId(), WalRecordType.CATALOG_SNAPSHOT, -1, catalog.serializeToBytes(), false);
                        }
                        fireCrashHook("commit.beforeCommitRecord");
                    }
                } catch (RuntimeException | Error e) {
                    try {
                        rollback(tx);
                    } catch (RuntimeException rollbackFailure) {
                        e.addSuppressed(rollbackFailure);
                    }
                    throw e;
                }
                if (logged) {
                    try {
                        walManager.append(tx.getTxId(), WalRecordType.COMMIT, -1, null, true);
                        fireCrashHook("commit.afterCommitRecord");
                    } catch (RuntimeException | Error e) {
                        poison("COMMIT record of transaction " + tx.getTxId() + " may or may not be durable", e);
                        finishAfterFailure(tx, e);
                        if (e instanceof Error error) {
                            throw error;
                        }
                        throw new SeonSqlException(SqlState.DATABASE_POISONED, "Outcome of the commit of transaction "
                                + tx.getTxId() + " is unknown; reopen the database to recover it", e);
                    }
                    persistedSequenceAdvances = sequenceMark;
                }
                boolean isCheckpointDue = (logged && commitsSinceCheckpoint.incrementAndGet() >= CHECKPOINT_INTERVAL)
                        || walManager.size() > walCheckpointBytes;
                if (isCheckpointDue) {
                    try {
                        checkpointLocked();
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "Checkpoint after commit failed; WAL is kept for the next checkpoint", e);
                    } catch (Error e) {
                        // the COMMIT is durable: a caller must not be able to roll this transaction back in memory
                        finishAfterFailure(tx, e);
                        throw e;
                    }
                }
            }
            finishTransaction(tx);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Undoes the transaction in memory; on a poisoned database only releases its locks (reopen recovers). */
    public void rollback(Transaction tx) {
        if (tx == null || !tx.isActive()) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (tx.isWriter() && !isPoisoned()) {
                try {
                    restore(tx, tx.getTxScope());
                } catch (RuntimeException | Error e) {
                    poison("rollback of transaction " + tx.getTxId() + " failed", e);
                    throw e;
                }
                if (walManager.isEnabled()) {
                    try {
                        walManager.append(tx.getTxId(), WalRecordType.ROLLBACK, -1, null, false);
                    } catch (RuntimeException e) {
                        // recovery treats a transaction without COMMIT as rolled back, so this record is advisory
                        LOG.log(System.Logger.Level.WARNING, "Could not log ROLLBACK of transaction " + tx.getTxId(), e);
                    }
                    if (walManager.size() > walCheckpointBytes) {
                        try {
                            checkpointLocked();
                        } catch (RuntimeException e) {
                            LOG.log(System.Logger.Level.WARNING, "Checkpoint after rollback failed; WAL is kept for the next checkpoint", e);
                        }
                    }
                }
            }
        } finally {
            try {
                finishTransaction(tx);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void finishAfterFailure(Transaction tx, Throwable failure) {
        try {
            finishTransaction(tx);
        } catch (RuntimeException finishFailure) {
            failure.addSuppressed(finishFailure);
        }
    }

    private void finishTransaction(Transaction tx) {
        tx.markInactive();
        try {
            if (currentWriter == tx && tx.getTxScope().getCatalogImage() != null && !isPoisoned()) {
                committedTables = catalog.copyTables();
            }
        } finally {
            try {
                discardMissingTables(tx.releaseAllLocks());
            } finally {
                if (tx.isWriter()) {
                    if (currentWriter == tx) {
                        currentWriter = null;
                        // committed pages are covered by the forced COMMIT, rolled back pages hold committed bytes again
                        if (!isPoisoned()) {
                            unsyncedBeforeImages.clear();
                        }
                    }
                    LockHandle permit = tx.takeWriterPermit();
                    if (permit != null) {
                        permit.release();
                    }
                }
            }
        }
    }

    /**
     * Flushes committed pages and empties the WAL.
     * @throws SeonSqlException LOCK_TIMEOUT while a writer transaction stays active past the lock timeout
     */
    public void checkpoint() {
        if (inMemory) {
            return;
        }
        checkNotPoisoned();
        LockHandle permit = lockManager.acquireWriterPermit();
        boolean interrupted = Thread.interrupted();
        try {
            checkNotPoisoned();
            checkpointLocked();
        } finally {
            permit.release();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void checkpointLocked() {
        if (inMemory) {
            return;
        }
        long sequenceMark = sequenceAdvances.get();
        try {
            bufferPool.flushAll();
        } catch (RuntimeException | Error e) {
            // after a failed write or fsync the OS may drop the dirty data; only the WAL still has it, so keep it
            if (!isPoisoned()) {
                poison("data file flush or fsync failed during a checkpoint", e);
            }
            if (e instanceof Error error) {
                throw error;
            }
            if (e instanceof SeonSqlException se && se.getSqlState() == SqlState.DATABASE_POISONED) {
                throw se;
            }
            throw new SeonSqlException(SqlState.DATABASE_POISONED, "Checkpoint of " + key
                    + " could not write the data file; reopen the database to recover from the WAL", e);
        }
        fireCrashHook("checkpoint.afterFlush");
        catalog.save();
        fireCrashHook("checkpoint.afterCatalogSave");
        walManager.append(0L, WalRecordType.CHECKPOINT, -1, null, true);
        walManager.truncate();
        commitsSinceCheckpoint.set(0);
        persistedSequenceAdvances = sequenceMark;
    }

    static void crashHookForTest(Consumer<String> hook) {
        crashHook = hook;
    }

    private static void fireCrashHook(String point) {
        Consumer<String> hook = crashHook;
        if (hook != null) {
            hook.accept(point);
        }
    }

    /** Closes the files without a checkpoint and drops WAL bytes that were never forced, like a power loss. */
    void simulateCrashForTest() {
        if (closed.compareAndSet(false, true)) {
            try {
                walManager.truncateToSyncedForTest();
            } finally {
                closeFiles(null);
            }
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        LockHandle permit = inMemory ? null : lockManager.tryAcquireWriterPermitNow();
        boolean interrupted = Thread.interrupted();
        try {
            if (permit != null && !isPoisoned()) {
                checkpointLocked();
            } else if (!inMemory) {
                LOG.log(System.Logger.Level.WARNING, (isPoisoned() ? "Database is poisoned" : "Writer transaction still active")
                        + " while closing " + key + "; checkpoint skipped, WAL replays on next open");
            }
        } finally {
            try {
                closeFiles(permit);
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void closeFiles(LockHandle permit) {
        try {
            walManager.close();
        } finally {
            try {
                diskManager.close();
            } finally {
                try {
                    if (fileLock != null) {
                        fileLock.close();
                    }
                } finally {
                    if (permit != null) {
                        permit.release();
                    }
                }
            }
        }
    }

    private final class WriterPageListener implements PageWriteListener {
        @Override
        public boolean needsBeforeImage(int pageId) {
            Transaction writer = currentWriter;
            return writer != null && writer.needsBeforeImage(pageId);
        }

        @Override
        public void beforePageModify(int pageId, byte[] beforeImage) {
            Transaction writer = currentWriter;
            if (writer == null || !writer.captureBeforeImage(pageId, beforeImage) || !walManager.isEnabled()) {
                return;
            }
            try {
                walManager.append(writer.getTxId(), WalRecordType.PAGE_BEFORE, pageId, beforeImage, false);
            } catch (RuntimeException e) {
                // without its PAGE_BEFORE the page must be captured (and logged) again on the next change
                writer.forgetTxImage(pageId);
                throw e;
            }
            unsyncedBeforeImages.put(pageId, walManager.size());
        }

        @Override
        public void onPageAllocated(int pageId) {
            Transaction writer = currentWriter;
            if (writer != null) {
                writer.recordNewPage(pageId);
            }
        }

        @Override
        public void beforePageFlush(int pageId) {
            // after a poison a dirty page may hold changes without an undo record; reopen replays the WAL instead
            checkNotPoisoned();
            Long requiredWalSize = unsyncedBeforeImages.get(pageId);
            if (requiredWalSize != null) {
                walManager.syncTo(requiredWalSize);
                unsyncedBeforeImages.remove(pageId, requiredWalSize);
            }
        }

        @Override
        public void beforeFlushAll() {
            checkNotPoisoned();
            walManager.sync();
        }
    }
}
