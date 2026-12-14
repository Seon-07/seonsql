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
import com.seonsql.storage.DiskManager;
import com.seonsql.storage.FileDiskManager;
import com.seonsql.storage.MemoryDiskManager;
import com.seonsql.storage.RecordId;
import com.seonsql.storage.TableHeap;
import com.seonsql.tx.LockManager;
import com.seonsql.tx.Transaction;
import com.seonsql.tx.UndoEntry;
import com.seonsql.type.RowCodec;
import com.seonsql.type.Value;
import com.seonsql.wal.WalManager;
import com.seonsql.wal.WalRecord;
import com.seonsql.wal.WalRecordType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
import java.util.concurrent.locks.Lock;

public final class SeonDatabase implements AutoCloseable {
    public static final int DEFAULT_BUFFER_POOL_SIZE = 512;
    private static final int CHECKPOINT_INTERVAL = 64;

    private final String key;
    private final boolean inMemory;
    private final Path catalogPath;
    private final DiskManager diskManager;
    private final WalManager walManager;
    private final BufferPoolManager bufferPool;
    private final CatalogManager catalog;
    private final LockManager lockManager;
    private final Map<String, TableHeap> tableHeaps;
    private final Map<String, Map<String, BPlusTree>> tableIndexes;
    private final AtomicLong txIdGenerator = new AtomicLong(0);
    private final AtomicInteger commitsSinceCheckpoint = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicLong indexHitCount = new AtomicLong(0);
    private final AtomicLong fullScanCount = new AtomicLong(0);

    public SeonDatabase(String key, Path basePath, int bufferPoolSize) {
        BannerPrinter.printOnce();
        this.key = key;
        this.inMemory = (basePath == null);
        this.lockManager = new LockManager();
        this.tableHeaps = new ConcurrentHashMap<>();
        this.tableIndexes = new ConcurrentHashMap<>();

        if (inMemory) {
            this.catalogPath = null;
            this.diskManager = new MemoryDiskManager();
            this.walManager = new WalManager(null);
            this.catalog = new CatalogManager(null);
            this.bufferPool = new BufferPoolManager(diskManager, bufferPoolSize);
        } else {
            Path dbPath = Path.of(basePath.toString() + ".db");
            Path walPath = Path.of(basePath.toString() + ".wal");
            this.catalogPath = Path.of(basePath.toString() + ".cat");
            this.diskManager = new FileDiskManager(dbPath);
            this.walManager = new WalManager(walPath);
            boolean recovered = recoverFromWal();
            this.catalog = new CatalogManager(catalogPath);
            this.bufferPool = new BufferPoolManager(diskManager, bufferPoolSize);
            initTablesAndIndexes();
            if (recovered) {
                checkpoint();
            }
        }
    }

    private boolean recoverFromWal() {
        List<WalRecord> records = walManager.readRecordsSinceLastCheckpoint();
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
                if (r.pageId() >= 0 && r.pageId() < diskManager.getTotalPageCount()) {
                    diskManager.writePage(r.pageId(), r.payload());
                }
            }
        }
        byte[] latestCatalog = null;
        for (WalRecord r : records) {
            if (!committed.contains(r.txId())) {
                continue;
            }
            if (r.type() == WalRecordType.PAGE_AFTER && r.payload().length == DiskManager.PAGE_SIZE) {
                diskManager.writePage(r.pageId(), r.payload());
            } else if (r.type() == WalRecordType.CATALOG_SNAPSHOT && r.payload().length > 0) {
                latestCatalog = r.payload();
            }
        }
        diskManager.sync();
        if (latestCatalog != null && catalogPath != null) {
            try {
                Path parent = catalogPath.getParent();
                if (parent != null && !Files.exists(parent)) {
                    Files.createDirectories(parent);
                }
                Path tmp = catalogPath.resolveSibling(catalogPath.getFileName() + ".rec");
                Files.write(tmp, latestCatalog);
                Files.move(tmp, catalogPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to recover catalog from WAL", e);
            }
        }
        return true;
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
        String tKey = tableName.toLowerCase();
        TableHeap heap = tableHeaps.get(tKey);
        if (heap == null) {
            TableMetadata meta = catalog.getTable(tableName);
            heap = new TableHeap(bufferPool, meta);
            tableHeaps.put(tKey, heap);
        }
        return heap;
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
        List<IndexDefinition> inserted = new ArrayList<>();
        try {
            for (IndexDefinition def : defs) {
                IndexKey key = extractIndexKey(meta, def, values);
                if (key.hasNull()) {
                    continue;
                }
                BPlusTree tree = idxMap.computeIfAbsent(def.getName().toLowerCase(), k -> new BPlusTree(def.isUnique()));
                tree.insert(key, rid);
                inserted.add(def);
            }
        } catch (RuntimeException e) {
            for (IndexDefinition def : inserted) {
                IndexKey key = extractIndexKey(meta, def, values);
                BPlusTree tree = idxMap.get(def.getName().toLowerCase());
                if (tree != null) {
                    tree.delete(key, rid);
                }
            }
            throw e;
        }
    }

    public void deleteFromIndexes(TableMetadata meta, Value[] values, RecordId rid) {
        Map<String, BPlusTree> idxMap = getIndexesForTable(meta.getTableName());
        for (IndexDefinition def : collectEffectiveIndexes(meta)) {
            IndexKey key = extractIndexKey(meta, def, values);
            if (key.hasNull()) {
                continue;
            }
            BPlusTree tree = idxMap.get(def.getName().toLowerCase());
            if (tree != null) {
                tree.delete(key, rid);
            }
        }
    }

    public Transaction beginTransaction() {
        long txId = txIdGenerator.incrementAndGet();
        Transaction tx = new Transaction(txId);
        if (walManager.isEnabled()) {
            walManager.append(txId, WalRecordType.BEGIN, -1, null, false);
        }
        return tx;
    }

    public void acquireWriteLock(Transaction tx, String tableName) {
        if (!tx.hasWriteLock(tableName)) {
            Lock lock = lockManager.acquireWrite(tableName);
            tx.registerWriteLock(tableName, lock);
        }
    }

    public Lock acquireStatementReadLock(Transaction tx, String tableName) {
        if (tx.hasWriteLock(tableName)) {
            return null;
        }
        return lockManager.acquireRead(tableName);
    }

    public void captureBeforePage(Transaction tx, int pageId) {
        if (!walManager.isEnabled()) {
            return;
        }
        if (pageId >= 0 && tx.markBeforeImageLogged(pageId)) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                walManager.append(tx.getTxId(), WalRecordType.PAGE_BEFORE, pageId, frame.getData().clone(), false);
            } finally {
                bufferPool.unpinPage(pageId, false);
            }
        }
    }

    public void recordTouchedPages(Transaction tx, TableMetadata meta) {
        for (int pid : meta.getPageIds()) {
            tx.recordDirtyPage(pid);
        }
    }

    public void commit(Transaction tx) {
        if (tx == null || !tx.isActive()) {
            return;
        }
        try {
            if (walManager.isEnabled() && (!tx.getDirtyPages().isEmpty() || tx.isCatalogModified())) {
                for (int pageId : tx.getDirtyPages()) {
                    BufferFrame frame = bufferPool.fetchPage(pageId);
                    try {
                        walManager.append(tx.getTxId(), WalRecordType.PAGE_AFTER, pageId, frame.getData().clone(), false);
                    } finally {
                        bufferPool.unpinPage(pageId, false);
                    }
                }
                if (tx.isCatalogModified()) {
                    walManager.append(tx.getTxId(), WalRecordType.CATALOG_SNAPSHOT, -1, catalog.serializeToBytes(), false);
                }
                walManager.append(tx.getTxId(), WalRecordType.COMMIT, -1, null, true);
                if (commitsSinceCheckpoint.incrementAndGet() >= CHECKPOINT_INTERVAL) {
                    checkpoint();
                }
            }
        } finally {
            tx.markInactive();
            tx.releaseAllLocks();
        }
    }

    public void rollback(Transaction tx) {
        if (tx == null || !tx.isActive()) {
            return;
        }
        try {
            List<UndoEntry> undo = tx.getUndoLog();
            for (int i = undo.size() - 1; i >= 0; i--) {
                UndoEntry entry = undo.get(i);
                applyUndo(entry);
            }
            if (walManager.isEnabled()) {
                walManager.append(tx.getTxId(), WalRecordType.ROLLBACK, -1, null, false);
            }
        } finally {
            tx.markInactive();
            tx.releaseAllLocks();
        }
    }

    private void applyUndo(UndoEntry entry) {
        if (entry instanceof UndoEntry.InsertUndo ins) {
            TableMetadata meta = catalog.getTable(ins.tableName());
            TableHeap heap = getTableHeap(ins.tableName());
            deleteFromIndexes(meta, ins.insertedValues(), ins.insertedRid());
            heap.delete(ins.insertedRid());
        } else if (entry instanceof UndoEntry.UpdateUndo upd) {
            TableMetadata meta = catalog.getTable(upd.tableName());
            TableHeap heap = getTableHeap(upd.tableName());
            deleteFromIndexes(meta, upd.newValues(), upd.currentRid());
            RecordId restored = heap.update(upd.currentRid(), upd.oldRowBytes());
            if (restored != null) {
                insertIntoIndexes(meta, upd.oldValues(), restored);
            }
        } else if (entry instanceof UndoEntry.DeleteUndo del) {
            TableMetadata meta = catalog.getTable(del.tableName());
            TableHeap heap = getTableHeap(del.tableName());
            RecordId restored = heap.insert(del.deletedRowBytes());
            insertIntoIndexes(meta, del.deletedValues(), restored);
        } else if (entry instanceof UndoEntry.CreateTableUndo ct) {
            catalog.dropTable(ct.tableName());
            unregisterTableRuntime(ct.tableName());
        } else if (entry instanceof UndoEntry.DropTableUndo dt) {
            catalog.putTableForce(dt.metadata());
            registerTableRuntime(dt.metadata());
        }
    }

    public synchronized void checkpoint() {
        if (inMemory) {
            return;
        }
        bufferPool.flushAll();
        catalog.save();
        walManager.append(0L, WalRecordType.CHECKPOINT, -1, null, true);
        walManager.truncate();
        commitsSinceCheckpoint.set(0);
    }

    public synchronized void simulateCrashForTest() {
        if (closed.compareAndSet(false, true)) {
            walManager.close();
            diskManager.close();
        }
    }

    @Override
    public synchronized void close() {
        if (closed.compareAndSet(false, true)) {
            if (!inMemory) {
                checkpoint();
            }
            walManager.close();
            diskManager.close();
        }
    }
}
