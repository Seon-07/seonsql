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
import com.seonsql.storage.OverflowPage;
import com.seonsql.storage.PageWriteListener;
import com.seonsql.storage.RecordId;
import com.seonsql.storage.SlottedPage;
import com.seonsql.storage.TableHeap;
import com.seonsql.tx.LockManager;
import com.seonsql.tx.LockManager.LockHandle;
import com.seonsql.tx.LockManager.RowLockKey;
import com.seonsql.tx.LockManager.RowLockMode;
import com.seonsql.tx.MvccVersionStore;
import com.seonsql.tx.MvccVersionStore.DeadVersion;
import com.seonsql.tx.MvccVersionStore.VersionNode;
import com.seonsql.tx.RowUndo;
import com.seonsql.tx.Savepoint;
import com.seonsql.tx.Savepoint.TableMark;
import com.seonsql.tx.Snapshot;
import com.seonsql.tx.Transaction;
import com.seonsql.tx.TransactionManager;
import com.seonsql.tx.UndoEntry;
import com.seonsql.type.RowCodec;
import com.seonsql.type.Value;
import com.seonsql.wal.WalManager;
import com.seonsql.wal.WalRecord;
import com.seonsql.wal.WalRecordType;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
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

    public record LockedRow(RecordId rid, byte[] rowBytes) {
    }

    private final String key;
    private final boolean inMemory;
    private final Path catalogPath;
    private final DatabaseFileLock fileLock;
    private final DiskManager diskManager;
    private final WalManager walManager;
    private final BufferPoolManager bufferPool;
    private final CatalogManager catalog;
    private final LockManager lockManager;
    private final TransactionManager txManager = new TransactionManager();
    private final MvccVersionStore versionStore = new MvccVersionStore();
    private final Map<String, TableHeap> tableHeaps;
    private final Map<String, Map<String, BPlusTree>> tableIndexes;
    private final long walCheckpointBytes = Long.getLong("seonsql.walCheckpointBytes", DEFAULT_WAL_CHECKPOINT_BYTES);
    private final AtomicInteger commitsSinceCheckpoint = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean gcRunning = new AtomicBoolean(false);
    private final Object gcLock = new Object();
    private final List<RetiredTombstone> retiredTombstones = new ArrayList<>();
    private final Set<VersionNode> retiredHeads = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    private record RetiredTombstone(String tableKey, RecordId rid, VersionNode head, long retiredAtTxId) {
    }
    private final AtomicLong indexHitCount = new AtomicLong(0);
    private final AtomicLong fullScanCount = new AtomicLong(0);
    /** Highest WAL end-offset covering modifications to each dirty page; synced before the page is flushed to disk. */
    private final Map<Integer, Long> unsyncedPageWalPos = new ConcurrentHashMap<>();
    private final AtomicLong sequenceAdvances = new AtomicLong(0);
    private final Object sequenceWalLock = new Object();
    private volatile long persistedSequenceAdvances;
    // replaced as a whole under the exclusive DDL barrier, so metadata reads need no lock
    private volatile Map<String, TableMetadata> committedTables = Map.of();
    /** Set only while an exclusive DDL writer holds the database barrier. */
    private volatile Transaction currentExclusiveWriter;
    private volatile String poisonReason;
    /** Tracks table pages allocated by each active DML transaction so empty pages can be trimmed on rollback. */
    private final Map<Long, List<AllocatedTablePage>> txAllocatedPages = new ConcurrentHashMap<>();
    /** Tracks auto-increment counter advances by active DML transactions for rollback restoration. */
    private final Map<Long, List<AutoIncMark>> txAutoIncMarks = new ConcurrentHashMap<>();

    private record AllocatedTablePage(String tableName, int pageId) {
    }

    private record AutoIncMark(String tableName, long previous, long advancedTo) {
    }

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
            RecoveryResult recovery = recoverFromWal(disk, wal);
            this.catalog = new CatalogManager(catalogPath);
            for (WalRecord addPage : recovery.tableAddPages()) {
                replayTableAddPage(addPage.pageId(), addPage.payload());
            }
            for (WalRecord autoInc : recovery.autoIncAdvances()) {
                replayAutoIncAdvance(autoInc.payload());
            }
            for (WalRecord seqRec : recovery.sequenceAdvances()) {
                replaySequenceAdvance(seqRec.payload());
            }
            this.diskManager = disk;
            this.walManager = wal;
            this.bufferPool = new BufferPoolManager(diskManager, bufferPoolSize);
            this.bufferPool.setPageWriteListener(new WriterPageListener());
            initTablesAndIndexes();
            this.committedTables = catalog.copyTables();
            // a WAL holding only a torn tail or a bare CHECKPOINT must be emptied before new records follow it
            if (recovery.recovered() || walManager.size() > 0) {
                checkpoint();
            }
        } catch (RuntimeException | Error e) {
            closeQuietly(wal, disk, fileLock, e);
            throw e;
        }
    }

    private record RecoveryResult(
            boolean recovered,
            List<WalRecord> tableAddPages,
            List<WalRecord> autoIncAdvances,
            List<WalRecord> sequenceAdvances
    ) {
    }

    private RecoveryResult recoverFromWal(DiskManager disk, WalManager wal) {
        List<WalRecord> records = wal.readRecordsSinceLastCheckpoint();
        if (records.isEmpty()) {
            return new RecoveryResult(false, List.of(), List.of(), List.of());
        }
        Set<Long> committed = new HashSet<>();
        for (WalRecord r : records) {
            if (r.type() == WalRecordType.COMMIT) {
                committed.add(r.txId());
            }
        }
        // Pass 1: physical UNDO for legacy/DDL PAGE_BEFORE records of uncommitted transactions
        for (int i = records.size() - 1; i >= 0; i--) {
            WalRecord r = records.get(i);
            if (!committed.contains(r.txId()) && r.type() == WalRecordType.PAGE_BEFORE && r.payload().length == DiskManager.PAGE_SIZE) {
                if (r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                    disk.writePage(r.pageId(), r.payload());
                }
            }
        }
        // Pass 2: ensure newly allocated data pages exist and are initialized before logical UNDO/REDO
        for (WalRecord r : records) {
            if (r.type() == WalRecordType.PAGE_INIT && r.pageId() >= 0) {
                ensureDiskDataPage(disk, r.pageId());
            }
        }
        // Pass 3: logical UNDO (backwards) for uncommitted DML row records
        for (int i = records.size() - 1; i >= 0; i--) {
            WalRecord r = records.get(i);
            if (committed.contains(r.txId())) {
                continue;
            }
            if (r.type() == WalRecordType.ROW_INSERT && r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                RowRecordPayload p = decodeSingleRowPayload(r.payload());
                if (p != null) {
                    applyDiskDeleteSlot(disk, r.pageId(), p.slotId());
                }
            } else if (r.type() == WalRecordType.ROW_DELETE && r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                RowRecordPayload p = decodeSingleRowPayload(r.payload());
                if (p != null) {
                    applyDiskPutSlot(disk, r.pageId(), p.slotId(), p.bytes());
                }
            } else if (r.type() == WalRecordType.ROW_UPDATE && r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                UpdateRecordPayload p = decodeUpdatePayload(r.payload());
                if (p != null) {
                    applyDiskPutSlot(disk, r.pageId(), p.slotId(), p.oldBytes());
                }
            }
        }
        // Pass 4: REDO (forwards) for committed physical & logical records
        byte[] latestCatalog = null;
        long latestCatalogLsn = 0L;
        for (WalRecord r : records) {
            if (!committed.contains(r.txId())) {
                continue;
            }
            if (r.type() == WalRecordType.PAGE_AFTER && r.payload().length == DiskManager.PAGE_SIZE) {
                disk.writePage(r.pageId(), r.payload());
            } else if (r.type() == WalRecordType.ROW_INSERT && r.pageId() >= 0) {
                RowRecordPayload p = decodeSingleRowPayload(r.payload());
                if (p != null) {
                    ensureDiskDataPage(disk, r.pageId());
                    applyDiskPutSlot(disk, r.pageId(), p.slotId(), p.bytes());
                }
            } else if (r.type() == WalRecordType.ROW_DELETE && r.pageId() >= 0 && r.pageId() < disk.getTotalPageCount()) {
                RowRecordPayload p = decodeSingleRowPayload(r.payload());
                if (p != null) {
                    applyDiskDeleteSlot(disk, r.pageId(), p.slotId());
                }
            } else if (r.type() == WalRecordType.ROW_UPDATE && r.pageId() >= 0) {
                UpdateRecordPayload p = decodeUpdatePayload(r.payload());
                if (p != null) {
                    ensureDiskDataPage(disk, r.pageId());
                    applyDiskPutSlot(disk, r.pageId(), p.slotId(), p.newBytes());
                }
            } else if (r.type() == WalRecordType.CATALOG_SNAPSHOT && r.payload().length > 0) {
                latestCatalog = r.payload();
                latestCatalogLsn = r.lsn();
            }
        }
        List<WalRecord> tableAddPages = new ArrayList<>();
        List<WalRecord> autoIncAdvances = new ArrayList<>();
        List<WalRecord> seqAdvances = new ArrayList<>();
        for (WalRecord r : records) {
            if (r.lsn() <= latestCatalogLsn) {
                continue;
            }
            if (r.type() == WalRecordType.TABLE_ADD_PAGE) {
                tableAddPages.add(r);
            } else if (r.type() == WalRecordType.AUTO_INC_ADVANCE && committed.contains(r.txId())) {
                autoIncAdvances.add(r);
            } else if (r.type() == WalRecordType.SEQUENCE_ADVANCE) {
                seqAdvances.add(r);
            }
        }
        disk.sync();
        fireCrashHook("recovery.afterPages");
        if (latestCatalog != null) {
            CatalogManager.writeAtomically(catalogPath, latestCatalog);
        }
        return new RecoveryResult(true, tableAddPages, autoIncAdvances, seqAdvances);
    }

    private static void ensureDiskDataPage(DiskManager disk, int pageId) {
        if (pageId < disk.getTotalPageCount()) {
            byte[] existing = disk.readPage(pageId);
            if (existing[0] == SlottedPage.TYPE_DATA) {
                return;
            }
        }
        byte[] fresh = new byte[DiskManager.PAGE_SIZE];
        SlottedPage.init(fresh);
        disk.writePage(pageId, fresh);
    }

    private static void applyDiskDeleteSlot(DiskManager disk, int pageId, int slotId) {
        byte[] data = disk.readPage(pageId);
        if (data[0] != SlottedPage.TYPE_DATA) {
            return;
        }
        SlottedPage page = new SlottedPage(data);
        if (page.deleteSlot(slotId)) {
            disk.writePage(pageId, data);
        }
    }

    private static void applyDiskPutSlot(DiskManager disk, int pageId, int slotId, byte[] rowBytes) {
        byte[] data = disk.readPage(pageId);
        SlottedPage page = data[0] == SlottedPage.TYPE_DATA ? new SlottedPage(data) : SlottedPage.init(data);
        if (rowBytes.length > SlottedPage.MAX_INLINE_SIZE) {
            int firstOverflow = writeDiskOverflowChain(disk, rowBytes);
            page.putOverflowPointerAtSlot(slotId, firstOverflow, rowBytes.length);
        } else {
            page.putInlineAtSlot(slotId, rowBytes);
        }
        disk.writePage(pageId, data);
    }

    private static int writeDiskOverflowChain(DiskManager disk, byte[] recordBytes) {
        int chunkCount = (recordBytes.length + OverflowPage.MAX_CHUNK_SIZE - 1) / OverflowPage.MAX_CHUNK_SIZE;
        int nextPageId = -1;
        for (int c = chunkCount - 1; c >= 0; c--) {
            int offset = c * OverflowPage.MAX_CHUNK_SIZE;
            int len = Math.min(OverflowPage.MAX_CHUNK_SIZE, recordBytes.length - offset);
            int pid = disk.allocatePage();
            byte[] buf = new byte[DiskManager.PAGE_SIZE];
            OverflowPage.init(buf, nextPageId, recordBytes, offset, len);
            disk.writePage(pid, buf);
            nextPageId = pid;
        }
        return nextPageId;
    }

    private record RowRecordPayload(int slotId, byte[] bytes) {
    }

    private record UpdateRecordPayload(int slotId, byte[] oldBytes, byte[] newBytes) {
    }

    private static byte[] encodeSingleRowPayload(int slotId, byte[] bytes) {
        byte[] data = bytes == null ? new byte[0] : bytes;
        return ByteBuffer.allocate(8 + data.length).putInt(slotId).putInt(data.length).put(data).array();
    }

    private static RowRecordPayload decodeSingleRowPayload(byte[] payload) {
        if (payload == null || payload.length < 8) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        int slotId = buf.getInt();
        int len = buf.getInt();
        if (len < 0 || 8 + len > payload.length) {
            return null;
        }
        byte[] bytes = new byte[len];
        buf.get(bytes);
        return new RowRecordPayload(slotId, bytes);
    }

    private static UpdateRecordPayload decodeUpdatePayload(byte[] payload) {
        if (payload == null || payload.length < 12) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        int slotId = buf.getInt();
        int oldLen = buf.getInt();
        if (oldLen < 0 || 12 + oldLen > payload.length) {
            return null;
        }
        byte[] oldBytes = new byte[oldLen];
        buf.get(oldBytes);
        int newLen = buf.getInt();
        if (newLen < 0 || 12 + oldLen + newLen > payload.length) {
            return null;
        }
        byte[] newBytes = new byte[newLen];
        buf.get(newBytes);
        return new UpdateRecordPayload(slotId, oldBytes, newBytes);
    }

    private static byte[] encodeTableAddPage(String tableName) {
        byte[] nameBytes = tableName.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(4 + nameBytes.length).putInt(nameBytes.length).put(nameBytes).array();
    }

    private void replayTableAddPage(int pageId, byte[] payload) {
        if (payload == null || payload.length < 4 || pageId < 0) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        int len = buf.getInt();
        if (len <= 0 || 4 + len > payload.length) {
            return;
        }
        byte[] nameBytes = new byte[len];
        buf.get(nameBytes);
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        if (catalog.hasTable(name)) {
            catalog.getTable(name).addPageId(pageId);
        }
    }

    private static byte[] encodeAutoIncAdvance(String tableName, long counter) {
        byte[] nameBytes = tableName.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(4 + nameBytes.length + 8).putInt(nameBytes.length).put(nameBytes).putLong(counter).array();
    }

    private void replayAutoIncAdvance(byte[] payload) {
        if (payload == null || payload.length < 12) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        int len = buf.getInt();
        if (len <= 0 || 4 + len + 8 > payload.length) {
            return;
        }
        byte[] nameBytes = new byte[len];
        buf.get(nameBytes);
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        long counter = buf.getLong();
        if (catalog.hasTable(name)) {
            catalog.getTable(name).advanceAutoIncrement(counter);
        }
    }

    private static byte[] encodeSequenceAdvance(String sequenceName, long newNextValue, long incrementBy) {
        byte[] nameBytes = sequenceName.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(4 + nameBytes.length + 16)
                .putInt(nameBytes.length)
                .put(nameBytes)
                .putLong(newNextValue)
                .putLong(incrementBy)
                .array();
    }

    private void replaySequenceAdvance(byte[] payload) {
        if (payload == null || payload.length < 20) {
            return;
        }
        ByteBuffer buf = ByteBuffer.wrap(payload);
        int nameLen = buf.getInt();
        if (nameLen <= 0 || 4 + nameLen + 16 > payload.length) {
            return;
        }
        byte[] nameBytes = new byte[nameLen];
        buf.get(nameBytes);
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        long newNextValue = buf.getLong();
        long incrementBy = buf.getLong();
        catalog.replaySequenceAdvance(name, newNextValue, incrementBy);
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

    public TransactionManager getTransactionManager() {
        return txManager;
    }

    public MvccVersionStore getVersionStore() {
        return versionStore;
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
        versionStore.clearTable(tKey);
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
            VersionNode head = versionStore.getHead(meta.getTableName(), hr.rid());
            if (head != null && head.deleted() && (head.txId() == 0L || txManager.isCommitted(head.txId()))) {
                continue;
            }
            byte[] rowBytes = hr.data();
            Value[] values = RowCodec.decode(rowBytes, meta.getColumns());
            for (IndexDefinition def : defs) {
                IndexKey key = extractIndexKey(meta, def, values);
                if (!key.hasNull()) {
                    idxMap.get(def.getName().toLowerCase()).insert(key, hr.rid());
                }
            }
        }
    }

    /**
     * Builds a tree for def from live heap rows without installing it, so a failure leaves the table untouched.
     * @throws SeonSqlException 23505 when a unique index meets a duplicate key
     */
    public BPlusTree buildIndex(TableMetadata meta, IndexDefinition def, Snapshot snap) {
        BPlusTree tree = new BPlusTree(def.isUnique());
        for (TableHeap.HeapRow hr : scanVisible(meta, snap)) {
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

    /**
     * MVCC-aware index insertion: checks unique constraints against live committed rows and waits (via row lock)
     * on uncommitted concurrent inserts/deletes of the same unique key.
     */
    public void insertIntoIndexes(Transaction tx, TableMetadata meta, Value[] values, RecordId rid) {
        Map<String, BPlusTree> idxMap = getIndexesForTable(meta.getTableName());
        List<IndexDefinition> defs = collectEffectiveIndexes(meta);
        List<IndexDefinition> inserted = new ArrayList<>();
        try {
            for (IndexDefinition def : defs) {
                IndexKey key = extractIndexKey(meta, def, values);
                if (key.hasNull()) {
                    continue;
                }
                String idxName = def.getName().toLowerCase();
                BPlusTree tree = idxMap.computeIfAbsent(idxName, k -> new BPlusTree(def.isUnique()));
                if (!def.isUnique()) {
                    tree.insertUnchecked(key, rid);
                } else {
                    insertUniqueWithMvccWait(tx, meta.getTableName(), tree, key, rid);
                }
                if (tx != null) {
                    tx.addIndexUndo(new UndoEntry.IndexInsert(meta.getTableName(), idxName, key, rid));
                }
                inserted.add(def);
            }
        } catch (RuntimeException e) {
            for (IndexDefinition def : inserted) {
                IndexKey key = extractIndexKey(meta, def, values);
                String idxName = def.getName().toLowerCase();
                BPlusTree tree = idxMap.get(idxName);
                if (tree != null && tree.delete(key, rid) && tx != null) {
                    tx.addIndexUndo(new UndoEntry.IndexDelete(meta.getTableName(), idxName, key, rid));
                }
            }
            throw e;
        }
    }

    private void insertUniqueWithMvccWait(Transaction tx, String tableName, BPlusTree tree, IndexKey key, RecordId newRid) {
        long selfTxId = tx.getTxId();
        while (true) {
            RecordId conflict = tree.insertUniqueChecking(key, newRid, existingRid -> isPotentialUniqueConflict(selfTxId, tableName, existingRid));
            if (conflict == null) {
                return;
            }
            VersionNode head = versionStore.getHead(tableName, conflict);
            if (head == null) {
                // Untouched committed live row
                if (getTableHeap(tableName).read(conflict) != null) {
                    throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
                }
                // Stale index entry whose slot is already gone: remove and retry
                tree.delete(key, conflict);
                continue;
            }
            if (head.txId() == selfTxId) {
                if (!head.deleted()) {
                    throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
                }
                // Deleted by our own tx -> not a conflict; retry
                continue;
            }
            if (head.txId() == 0L || txManager.isCommitted(head.txId())) {
                if (!head.deleted()) {
                    throw new SeonSqlException(SqlState.UNIQUE_VIOLATION, "Duplicate key value: " + key);
                }
                // Committed dead version awaiting GC -> not a conflict; retry
                continue;
            }
            if (txManager.isActive(head.txId())) {
                // Another uncommitted transaction inserted or deleted this key: wait on its row lock (deadlock-aware!)
                RowLockKey probeKey = lockManager.acquireRowLock(selfTxId, tableName, conflict, RowLockMode.SHARED);
                // Release immediately unless our tx already held this lock before probing
                if (!tx.hasRowLock(probeKey)) {
                    lockManager.releaseRowLock(selfTxId, probeKey);
                }
                checkNotPoisoned();
                continue;
            }
            // Aborted transaction's version not yet undone: spin briefly/yield and retry
            Thread.yield();
        }
    }

    private boolean isPotentialUniqueConflict(long selfTxId, String tableName, RecordId existingRid) {
        VersionNode head = versionStore.getHead(tableName, existingRid);
        if (head == null) {
            return true;
        }
        if (head.txId() == selfTxId) {
            return !head.deleted();
        }
        if (head.txId() == 0L || txManager.isCommitted(head.txId())) {
            return !head.deleted();
        }
        if (txManager.isActive(head.txId())) {
            // Must wait for the active transaction to commit or roll back
            return true;
        }
        // Aborted transaction: check its underlying committed version
        VersionNode resolved = versionStore.resolveLatestCommittedOrSelf(tableName, existingRid, selfTxId, txManager);
        return resolved != null && !resolved.deleted();
    }

    public void deleteFromIndexesRaw(TableMetadata meta, Value[] values, RecordId rid) {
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

    // ==================== MVCC Row Read & Write Operations ====================

    public byte[] readVisible(TableMetadata meta, RecordId rid, Snapshot snap) {
        return versionStore.resolveVisible(meta.getTableName(), rid, snap, getTableHeap(meta.getTableName()));
    }

    public List<TableHeap.HeapRow> scanVisible(TableMetadata meta, Snapshot snap) {
        TableHeap heap = getTableHeap(meta.getTableName());
        List<TableHeap.HeapRow> raw = heap.scanAll();
        List<TableHeap.HeapRow> visible = new ArrayList<>(raw.size());
        String tableName = meta.getTableName();
        for (TableHeap.HeapRow hr : raw) {
            byte[] resolved = versionStore.resolveVisibleFromScan(tableName, hr.rid(), hr.data(), snap);
            if (resolved != null) {
                visible.add(new TableHeap.HeapRow(hr.rid(), resolved));
            }
        }
        return visible;
    }

    public void acquireRowLock(Transaction tx, String tableName, RecordId rid, RowLockMode mode) {
        checkNotPoisoned();
        RowLockKey lockKey = lockManager.acquireRowLock(tx.getTxId(), tableName, rid, mode);
        tx.registerRowLock(lockKey);
        checkNotPoisoned();
    }

    /**
     * Acquires an EXCLUSIVE row lock on rid, following out-of-place UPDATE chains in READ_COMMITTED
     * or throwing 40001 SERIALIZATION_FAILURE in REPEATABLE_READ when modified by a concurrent commit.
     * @return LockedRow at the live tip, or null when the row was deleted by a committed transaction
     */
    public LockedRow lockAndResolveForWrite(Transaction tx, TableMetadata meta, RecordId initialRid) {
        ensureDmlWriter(tx);
        String tableName = meta.getTableName();
        TableHeap heap = getTableHeap(tableName);
        RecordId currentRid = initialRid;

        while (true) {
            RowLockKey lockKey = RowLockKey.of(tableName, currentRid);
            boolean alreadyHeld = tx.hasRowLock(lockKey);
            acquireRowLock(tx, tableName, currentRid, RowLockMode.EXCLUSIVE);

            VersionNode head = versionStore.getHead(tableName, currentRid);
            if (head == null) {
                byte[] bytes = heap.read(currentRid);
                if (bytes == null) {
                    if (!alreadyHeld) {
                        tx.unregisterRowLock(lockKey);
                        lockManager.releaseRowLock(tx.getTxId(), lockKey);
                    }
                    return null;
                }
                return new LockedRow(currentRid, bytes);
            }

            VersionNode latest = versionStore.resolveLatestCommittedOrSelf(tableName, currentRid, tx.getTxId(), txManager);
            if (tx.isRepeatableRead() && latest != null && latest.txId() != 0L && latest.txId() != tx.getTxId()) {
                Snapshot txSnap = tx.getTxSnapshot();
                if (txSnap != null && !txSnap.isVisible(latest.txId())) {
                    throw new SeonSqlException(SqlState.SERIALIZATION_FAILURE,
                            "Could not serialize access due to concurrent update on " + tableName + " " + currentRid);
                }
            }
            if (latest == null) {
                if (!alreadyHeld) {
                    tx.unregisterRowLock(lockKey);
                    lockManager.releaseRowLock(tx.getTxId(), lockKey);
                }
                return null;
            }
            if (!latest.deleted()) {
                return new LockedRow(currentRid, latest.rowBytes());
            }
            if (latest.supersededBy() != null) {
                RecordId nextRid = latest.supersededBy();
                if (!alreadyHeld && latest.txId() != tx.getTxId()) {
                    tx.unregisterRowLock(lockKey);
                    lockManager.releaseRowLock(tx.getTxId(), lockKey);
                }
                currentRid = nextRid;
                continue;
            }
            // Deleted by a committed transaction (or by our own tx) with no successor
            if (!alreadyHeld && latest.txId() != tx.getTxId()) {
                tx.unregisterRowLock(lockKey);
                lockManager.releaseRowLock(tx.getTxId(), lockKey);
            }
            return null;
        }
    }

    /** Inserts a new MVCC row with logical WAL-before-page-modify and index updates. */
    public RecordId insertRow(Transaction tx, TableMetadata meta, Value[] values) {
        ensureDmlWriter(tx);
        String tableName = meta.getTableName();
        byte[] encoded = RowCodec.encode(values, meta.getColumns());
        TableHeap heap = getTableHeap(tableName);

        RecordId rid = heap.insertLogical(
                encoded,
                newPageId -> onLogicalNewDataPage(tx, tableName, newPageId),
                (pageId, slotId) -> {
                    logRowInsert(tx, pageId, slotId, encoded);
                    // Register uncommitted version BEFORE the slot is written to the SlottedPage so no concurrent
                    // scan can ever observe the physical slot with versionStore head == null (treated as committed).
                    versionStore.recordInsert(tableName, new RecordId(pageId, slotId), tx.getTxId(), encoded);
                }
        );
        acquireRowLock(tx, tableName, rid, RowLockMode.EXCLUSIVE);
        tx.addRowUndo(new RowUndo.Insert(tableName, rid, encoded));
        insertIntoIndexes(tx, meta, values, rid);
        return rid;
    }

    /**
     * Out-of-place MVCC UPDATE: inserts new version at newRid, marks oldRid deleted with supersededBy=newRid.
     * Caller must already hold the EXCLUSIVE row lock on oldRid.
     */
    public RecordId updateRow(Transaction tx, TableMetadata meta, RecordId oldRid, byte[] oldBytes, Value[] newValues) {
        ensureDmlWriter(tx);
        String tableName = meta.getTableName();
        byte[] newBytes = RowCodec.encode(newValues, meta.getColumns());
        TableHeap heap = getTableHeap(tableName);

        RecordId newRid = heap.insertLogical(
                newBytes,
                newPageId -> onLogicalNewDataPage(tx, tableName, newPageId),
                (pageId, slotId) -> {
                    logRowInsert(tx, pageId, slotId, newBytes);
                    // Register uncommitted version BEFORE the slot becomes physically visible in the SlottedPage
                    versionStore.recordInsert(tableName, new RecordId(pageId, slotId), tx.getTxId(), newBytes);
                }
        );
        acquireRowLock(tx, tableName, newRid, RowLockMode.EXCLUSIVE);
        logRowDelete(tx, oldRid.pageId(), oldRid.slotId(), oldBytes);
        versionStore.recordDelete(tableName, oldRid, tx.getTxId(), oldBytes, newRid);
        tx.addRowUndo(new RowUndo.Update(tableName, oldRid, newRid, oldBytes, newBytes));
        insertIntoIndexes(tx, meta, newValues, newRid);
        return newRid;
    }

    /**
     * MVCC DELETE: logs logical ROW_DELETE and marks rid deleted in versionStore without freeing the physical slot
     * until GC sees no active snapshot can read oldBytes. Caller must hold EXCLUSIVE row lock on rid.
     */
    public void deleteRow(Transaction tx, TableMetadata meta, RecordId rid, byte[] oldBytes) {
        ensureDmlWriter(tx);
        String tableName = meta.getTableName();
        logRowDelete(tx, rid.pageId(), rid.slotId(), oldBytes);
        versionStore.recordDelete(tableName, rid, tx.getTxId(), oldBytes, null);
        tx.addRowUndo(new RowUndo.Delete(tableName, rid, oldBytes));
    }

    public void recordAutoIncrementAdvance(Transaction tx, TableMetadata meta, long previous, long newCounter) {
        if (tx == null) {
            return;
        }
        txAutoIncMarks.computeIfAbsent(tx.getTxId(), k -> new ArrayList<>())
                .add(new AutoIncMark(meta.getTableName(), previous, newCounter));
        if (walManager.isEnabled()) {
            walManager.append(tx.getTxId(), WalRecordType.AUTO_INC_ADVANCE, -1,
                    encodeAutoIncAdvance(meta.getTableName(), newCounter), false);
            tx.markLoggedWal();
        }
    }

    private void onLogicalNewDataPage(Transaction tx, String tableName, int pageId) {
        txAllocatedPages.computeIfAbsent(tx.getTxId(), k -> new ArrayList<>())
                .add(new AllocatedTablePage(tableName, pageId));
        if (walManager.isEnabled()) {
            long pos1 = walManager.appendNoSyncAndGetPos(0L, WalRecordType.PAGE_INIT, pageId, null);
            long pos2 = walManager.appendNoSyncAndGetPos(0L, WalRecordType.TABLE_ADD_PAGE, pageId, encodeTableAddPage(tableName));
            recordPageWalPos(pageId, Math.max(pos1, pos2));
        }
    }

    private void logRowInsert(Transaction tx, int pageId, int slotId, byte[] bytes) {
        if (walManager.isEnabled()) {
            long pos = walManager.appendNoSyncAndGetPos(tx.getTxId(), WalRecordType.ROW_INSERT, pageId,
                    encodeSingleRowPayload(slotId, bytes));
            recordPageWalPos(pageId, pos);
            tx.markLoggedWal();
        }
    }

    private void logRowDelete(Transaction tx, int pageId, int slotId, byte[] oldBytes) {
        if (walManager.isEnabled()) {
            long pos = walManager.appendNoSyncAndGetPos(tx.getTxId(), WalRecordType.ROW_DELETE, pageId,
                    encodeSingleRowPayload(slotId, oldBytes));
            recordPageWalPos(pageId, pos);
            tx.markLoggedWal();
        }
    }

    private void recordPageWalPos(int pageId, long walEndPos) {
        if (walEndPos > 0L) {
            unsyncedPageWalPos.merge(pageId, walEndPos, Math::max);
        }
    }

    // ==================== Transaction Lifecycle ====================

    public Transaction beginTransaction() {
        return beginTransaction(Connection.TRANSACTION_READ_COMMITTED);
    }

    public Transaction beginTransaction(int isolationLevel) {
        return new Transaction(txManager.begin(), isolationLevel);
    }

    /**
     * Promotes the transaction to a concurrent DML writer (shared barrier permit).
     * Blocks only while an exclusive DDL or checkpoint holds the database barrier.
     */
    public void ensureDmlWriter(Transaction tx) {
        checkUsable(tx);
        if (tx.isWriter()) {
            return;
        }
        LockHandle permit = lockManager.acquireDmlWriterPermit();
        try {
            checkOpen();
            checkNotPoisoned();
            fireCrashHook("writer.begin");
        } catch (RuntimeException | Error e) {
            permit.release();
            throw e;
        }
        tx.becomeDmlWriter(permit);
    }

    /**
     * Promotes the transaction to the exclusive DDL writer (full database barrier), waiting for active DML writers.
     * @throws SeonSqlException LOCK_TIMEOUT while another transaction holds the barrier past lockTimeoutMs
     */
    public void ensureWriter(Transaction tx) {
        checkUsable(tx);
        if (tx.isExclusiveWriter()) {
            return;
        }
        // If already holding a shared DML permit, release it before acquiring the exclusive barrier
        LockHandle oldDmlPermit = tx.isWriter() ? tx.takeWriterPermit() : null;
        if (oldDmlPermit != null) {
            oldDmlPermit.release();
        }
        LockHandle permit;
        try {
            permit = lockManager.acquireWriterPermit();
        } catch (RuntimeException | Error e) {
            if (oldDmlPermit != null) {
                // Re-acquire shared permit if possible so tx state stays consistent until rollback
                try {
                    tx.becomeDmlWriter(lockManager.acquireDmlWriterPermit());
                } catch (RuntimeException ignored) {
                }
            }
            throw e;
        }
        Savepoint txScope;
        Savepoint statementScope;
        try {
            checkOpen();
            checkNotPoisoned();
            fireCrashHook("writer.begin");
            // Under exclusive barrier, flush any already-committed dead MVCC versions before DDL snapshots the heap
            runMvccGcForCheckpoint(false);
            Map<String, TableMark> marks = tableMarks();
            txScope = new Savepoint(marks, tx.getIndexJournal().size());
            statementScope = tx.isInStatement() ? new Savepoint(marks, tx.getIndexJournal().size()) : null;
            if (walManager.isEnabled()) {
                walManager.append(tx.getTxId(), WalRecordType.BEGIN, -1, null, false);
                tx.markLoggedWal();
            }
        } catch (RuntimeException | Error e) {
            permit.release();
            throw e;
        }
        tx.becomeWriter(permit, txScope);
        if (statementScope != null) {
            tx.setStatementScope(statementScope);
        }
        currentExclusiveWriter = tx;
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
     * NEXT VALUE FOR without taking the writer barrier; the value stays consumed on rollback and survives crashes via WAL.
     */
    public long nextSequenceValue(String sequenceName) {
        checkOpen();
        checkNotPoisoned();
        CatalogManager.SequenceAdvance adv;
        long requiredWalSize = 0L;
        synchronized (sequenceWalLock) {
            adv = catalog.advanceSequence(sequenceName);
            sequenceAdvances.incrementAndGet();
            if (walManager.isEnabled()) {
                byte[] payload = encodeSequenceAdvance(sequenceName, adv.newNextValue(), adv.incrementBy());
                requiredWalSize = walManager.appendNoSyncAndGetPos(0L, WalRecordType.SEQUENCE_ADVANCE, -1, payload);
            }
        }
        if (requiredWalSize > 0L) {
            walManager.syncTo(requiredWalSize);
        }
        return adv.value();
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

    /** Acquires an exclusive table lock (used by DDL operations under the exclusive DDL barrier). */
    public void acquireWriteLock(Transaction tx, String tableName) {
        ensureWriter(tx);
        if (tx.hasWriteLock(tableName)) {
            return;
        }
        LockHandle ownRead = tx.removeStatementReadLock(tableName);
        if (ownRead != null) {
            ownRead.release();
        }
        tx.registerWriteLock(tableName, lockManager.acquireWrite(tableName));
        checkNotPoisoned();
    }

    /** Acquires a shared table lock (keeps DDL out while a statement executes; MVCC readers do not conflict with DML writers). */
    public void acquireStatementReadLock(Transaction tx, String tableName) {
        if (tx.hasWriteLock(tableName) || tx.hasStatementReadLock(tableName)) {
            return;
        }
        tx.registerStatementReadLock(tableName, lockManager.acquireRead(tableName));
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
        boolean outer = !tx.isInStatement();
        if (outer) {
            if (tx.isRepeatableRead()) {
                if (tx.getTxSnapshot() == null) {
                    tx.setTxSnapshot(txManager.takeSnapshot(tx.getTxId()));
                }
            } else {
                tx.setStatementSnapshot(txManager.takeSnapshot(tx.getTxId()));
            }
            tx.markStatementUndo();
            if (tx.isExclusiveWriter()) {
                tx.setStatementScope(new Savepoint(tableMarks(), tx.getIndexJournal().size()));
            }
        }
        tx.enterStatement();
    }

    /** Ends the outermost statement: undoes its effects when it failed, then releases statement locks and RC snapshot. */
    public void endStatement(Transaction tx, boolean success) {
        if (tx.exitStatement() > 0) {
            return;
        }
        Savepoint scope = tx.takeStatementScope();
        boolean interrupted = Thread.interrupted();
        try {
            if (!success && tx.isActive() && !isPoisoned()) {
                boolean hasWork = scope != null || tx.getRowUndoLog().size() > tx.getStatementRowUndoMark();
                if (hasWork) {
                    try {
                        fireCrashHook("restore.begin");
                        if (scope != null) {
                            restorePhysical(tx, scope);
                        }
                        undoRowMutations(tx, tx.getStatementRowUndoMark(), true);
                    } catch (RuntimeException | Error e) {
                        tx.markFailed();
                        poison("statement rollback of transaction " + tx.getTxId() + " failed", e);
                    }
                }
                lockManager.releaseRowLocks(tx.getTxId(), tx.takeStatementAddedRowLocks());
            } else if (success) {
                tx.clearStatementAddedRowLocks();
            }
        } finally {
            try {
                txManager.releaseSnapshot(tx.takeStatementSnapshot());
                discardMissingTables(tx.releaseStatementLocks());
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * Undoes logical DML row mutations back to undoMark.
     * @param logCompensatingWal true on statement rollback (tx may still commit later!), false on full tx rollback
     */
    private void undoRowMutations(Transaction tx, int undoMark, boolean logCompensatingWal) {
        List<RowUndo> log = tx.getRowUndoLog();
        long txId = tx.getTxId();
        for (int i = log.size() - 1; i >= undoMark; i--) {
            RowUndo u = log.get(i);
            String tableName = u.tableName();
            TableMetadata meta = catalog.hasTable(tableName) ? catalog.getTable(tableName) : null;
            TableHeap heap = meta != null ? getTableHeap(tableName) : null;
            if (u instanceof RowUndo.Insert ins) {
                if (meta != null) {
                    deleteFromIndexesRaw(meta, RowCodec.decode(ins.rowBytes(), meta.getColumns()), ins.rid());
                    heap.deletePhysical(ins.rid());
                }
                versionStore.undoLatest(tableName, ins.rid(), txId);
                if (logCompensatingWal && walManager.isEnabled()) {
                    long pos = walManager.appendNoSyncAndGetPos(txId, WalRecordType.ROW_DELETE, ins.rid().pageId(),
                            encodeSingleRowPayload(ins.rid().slotId(), ins.rowBytes()));
                    recordPageWalPos(ins.rid().pageId(), pos);
                }
            } else if (u instanceof RowUndo.Update upd) {
                if (meta != null) {
                    deleteFromIndexesRaw(meta, RowCodec.decode(upd.newBytes(), meta.getColumns()), upd.newRid());
                    heap.deletePhysical(upd.newRid());
                }
                versionStore.undoLatest(tableName, upd.newRid(), txId);
                versionStore.undoLatest(tableName, upd.oldRid(), txId);
                if (logCompensatingWal && walManager.isEnabled()) {
                    long p1 = walManager.appendNoSyncAndGetPos(txId, WalRecordType.ROW_DELETE, upd.newRid().pageId(),
                            encodeSingleRowPayload(upd.newRid().slotId(), upd.newBytes()));
                    recordPageWalPos(upd.newRid().pageId(), p1);
                    long p2 = walManager.appendNoSyncAndGetPos(txId, WalRecordType.ROW_INSERT, upd.oldRid().pageId(),
                            encodeSingleRowPayload(upd.oldRid().slotId(), upd.oldBytes()));
                    recordPageWalPos(upd.oldRid().pageId(), p2);
                }
            } else if (u instanceof RowUndo.Delete del) {
                versionStore.undoLatest(tableName, del.rid(), txId);
                if (logCompensatingWal && walManager.isEnabled()) {
                    long pos = walManager.appendNoSyncAndGetPos(txId, WalRecordType.ROW_INSERT, del.rid().pageId(),
                            encodeSingleRowPayload(del.rid().slotId(), del.oldBytes()));
                    recordPageWalPos(del.rid().pageId(), pos);
                }
            }
        }
        tx.truncateRowUndoLog(undoMark);
    }

    private void restorePhysical(Transaction tx, Savepoint scope) {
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
                tree.insertUnchecked(entry.key(), entry.rid());
            }
        }
        tx.truncateIndexJournal(scope.getIndexJournalMark());
    }

    /**
     * Makes the transaction durable (using WAL Group Commit) and releases its locks.
     * @throws SeonSqlException DATABASE_POISONED when the COMMIT record may or may not be durable (outcome unknown)
     */
    public void commit(Transaction tx) {
        if (tx == null || !tx.isActive()) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        boolean committedDmlOrDdl = false;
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
            boolean isCheckpointDue = false;
            if (tx.isWriter() && walManager.isEnabled()) {
                boolean logged = false;
                long sequenceMark = sequenceAdvances.get();
                try {
                    if (tx.isExclusiveWriter()) {
                        Savepoint txScope = tx.getTxScope();
                        boolean catalogChanged = txScope.getCatalogImage() != null
                                || sequenceMark != persistedSequenceAdvances
                                || !tableMarks().equals(txScope.getTableMarks());
                        logged = catalogChanged || !tx.getDirtyPages().isEmpty() || tx.hasLoggedWal();
                        if (logged) {
                            for (int pageId : tx.getDirtyPages()) {
                                BufferFrame frame = bufferPool.fetchPage(pageId);
                                try {
                                    byte[] pageCopy;
                                    synchronized (frame) {
                                        pageCopy = frame.getData().clone();
                                    }
                                    walManager.append(tx.getTxId(), WalRecordType.PAGE_AFTER, pageId, pageCopy, false);
                                } finally {
                                    bufferPool.unpinPage(pageId, false);
                                }
                            }
                            if (catalogChanged) {
                                synchronized (sequenceWalLock) {
                                    walManager.append(tx.getTxId(), WalRecordType.CATALOG_SNAPSHOT, -1, catalog.serializeToBytes(), false);
                                }
                            }
                            fireCrashHook("commit.beforeCommitRecord");
                        }
                    } else if (tx.hasLoggedWal()) {
                        logged = true;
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
                        finishAfterFailure(tx, false, e);
                        if (e instanceof Error error) {
                            throw error;
                        }
                        throw new SeonSqlException(SqlState.DATABASE_POISONED, "Outcome of the commit of transaction "
                                + tx.getTxId() + " is unknown; reopen the database to recover it", e);
                    }
                    if (tx.isExclusiveWriter()) {
                        persistedSequenceAdvances = sequenceMark;
                    }
                    committedDmlOrDdl = true;
                }
                isCheckpointDue = (logged && commitsSinceCheckpoint.incrementAndGet() >= CHECKPOINT_INTERVAL)
                        || walManager.size() > walCheckpointBytes;
                if (isCheckpointDue && tx.isExclusiveWriter()) {
                    try {
                        checkpointLocked(false);
                        isCheckpointDue = false;
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "Checkpoint after commit failed; WAL is kept for the next checkpoint", e);
                    } catch (Error e) {
                        finishAfterFailure(tx, true, e);
                        throw e;
                    }
                }
            } else if (tx.isWriter()) {
                committedDmlOrDdl = true;
            }
            finishTransaction(tx, true);
            if (committedDmlOrDdl && !isPoisoned()) {
                runMvccGc();
            }
            if (isCheckpointDue && !inMemory && !isPoisoned()) {
                tryAutoCheckpoint();
            }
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
                boolean hasWork = tx.isExclusiveWriter() || !tx.getRowUndoLog().isEmpty();
                if (hasWork) {
                    try {
                        fireCrashHook("restore.begin");
                        if (tx.isExclusiveWriter() && tx.getTxScope() != null) {
                            restorePhysical(tx, tx.getTxScope());
                        }
                        undoRowMutations(tx, 0, false);
                        trimEmptyAllocatedPages(tx);
                        restoreRolledBackAutoIncrement(tx);
                    } catch (RuntimeException | Error e) {
                        poison("rollback of transaction " + tx.getTxId() + " failed", e);
                        throw e;
                    }
                }
                if (walManager.isEnabled() && tx.hasLoggedWal()) {
                    try {
                        walManager.append(tx.getTxId(), WalRecordType.ROLLBACK, -1, null, false);
                    } catch (RuntimeException e) {
                        LOG.log(System.Logger.Level.WARNING, "Could not log ROLLBACK of transaction " + tx.getTxId(), e);
                    }
                }
            }
        } finally {
            try {
                finishTransaction(tx, false);
                if (!inMemory && !isPoisoned() && walManager.size() > walCheckpointBytes) {
                    tryAutoCheckpoint();
                }
            } finally {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void trimEmptyAllocatedPages(Transaction tx) {
        List<AllocatedTablePage> allocated = txAllocatedPages.remove(tx.getTxId());
        if (allocated == null || allocated.isEmpty()) {
            return;
        }
        for (int i = allocated.size() - 1; i >= 0; i--) {
            AllocatedTablePage ap = allocated.get(i);
            if (!catalog.hasTable(ap.tableName())) {
                continue;
            }
            BufferFrame frame = bufferPool.fetchPage(ap.pageId());
            boolean empty;
            try {
                synchronized (frame) {
                    empty = new SlottedPage(frame.getData()).getLiveRowCount() == 0;
                }
            } finally {
                bufferPool.unpinPage(ap.pageId(), false);
            }
            if (empty) {
                catalog.getTable(ap.tableName()).removePageId(ap.pageId());
            }
        }
    }

    private void restoreRolledBackAutoIncrement(Transaction tx) {
        List<AutoIncMark> marks = txAutoIncMarks.remove(tx.getTxId());
        if (marks == null || marks.isEmpty()) {
            return;
        }
        for (int i = marks.size() - 1; i >= 0; i--) {
            AutoIncMark m = marks.get(i);
            if (catalog.hasTable(m.tableName())) {
                catalog.getTable(m.tableName()).rollbackAutoIncrementIfMatches(m.advancedTo(), m.previous());
            }
        }
    }

    private void finishAfterFailure(Transaction tx, boolean committed, Throwable failure) {
        try {
            finishTransaction(tx, committed);
        } catch (RuntimeException finishFailure) {
            failure.addSuppressed(finishFailure);
        }
    }

    private void finishTransaction(Transaction tx, boolean committed) {
        tx.markInactive();
        txAllocatedPages.remove(tx.getTxId());
        txAutoIncMarks.remove(tx.getTxId());
        // Update commit/abort visibility BEFORE releasing row locks so waking waiters immediately see the outcome
        if (committed) {
            txManager.markCommitted(tx.getTxId());
        } else {
            txManager.markAborted(tx.getTxId());
        }
        try {
            if (currentExclusiveWriter == tx && tx.getTxScope() != null && tx.getTxScope().getCatalogImage() != null && !isPoisoned()) {
                committedTables = catalog.copyTables();
            }
        } finally {
            try {
                txManager.releaseSnapshot(tx.takeStatementSnapshot());
                txManager.releaseSnapshot(tx.takeTxSnapshot());
            } finally {
                try {
                    lockManager.releaseRowLocks(tx.getTxId(), tx.takeAllRowLocks());
                    discardMissingTables(tx.releaseAllLocks());
                } finally {
                    if (tx.isWriter()) {
                        if (currentExclusiveWriter == tx) {
                            currentExclusiveWriter = null;
                            if (!isPoisoned()) {
                                unsyncedPageWalPos.clear();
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
    }

    /** Cleans up MVCC versions no longer needed by any active snapshot or transaction (2-phase epoch reclamation). */
    public void runMvccGc() {
        if (isPoisoned() || closed.get() || !gcRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            synchronized (gcLock) {
                runMvccGcInternal(txManager.safeGcHorizon(), false);
            }
        } finally {
            gcRunning.set(false);
        }
    }

    private boolean runMvccGcForCheckpoint(boolean closing) {
        synchronized (gcLock) {
            long horizon = closing ? Long.MAX_VALUE : txManager.safeGcHorizon();
            return runMvccGcInternal(horizon, closing);
        }
    }

    private boolean runMvccGcInternal(long horizon, boolean ignoreClosed) {
        if (isPoisoned() || (!ignoreClosed && closed.get())) {
            return false;
        }
        // Phase 2: drop tombstones whose physical slots were deleted before every currently active tx/snapshot began
        if (!retiredTombstones.isEmpty()) {
            var it = retiredTombstones.iterator();
            while (it.hasNext()) {
                RetiredTombstone rt = it.next();
                if (rt.retiredAtTxId() <= horizon) {
                    versionStore.removeEntryIfSame(rt.tableKey(), rt.rid(), rt.head());
                    retiredHeads.remove(rt.head());
                    it.remove();
                }
            }
        }

        // Phase 1: physically delete newly dead slots and index entries, keeping tombstones until active scans finish
        List<DeadVersion> dead = versionStore.collectGarbage(horizon, txManager, retiredHeads);
        boolean allCleaned = true;
        for (DeadVersion d : dead) {
            RowLockKey lockKey = RowLockKey.of(d.tableKey(), d.rid());
            if (!lockManager.tryAcquireRowLockNow(MvccVersionStore.GC_TX_ID, d.tableKey(), d.rid(), RowLockMode.EXCLUSIVE)) {
                allCleaned = false;
                continue;
            }
            try {
                if (catalog.hasTable(d.tableKey())) {
                    TableMetadata meta = catalog.getTable(d.tableKey());
                    if (d.lastBytes() != null) {
                        deleteFromIndexesRaw(meta, RowCodec.decode(d.lastBytes(), meta.getColumns()), d.rid());
                    }
                    getTableHeap(meta.getTableName()).deletePhysical(d.rid());
                }
                long retiredAt = txManager.currentNextTxId();
                if (ignoreClosed || retiredAt <= txManager.safeGcHorizon()) {
                    // No active tx or snapshot could have scanned this slot; drop tombstone immediately
                    versionStore.removeEntryIfSame(d.tableKey(), d.rid(), d.head());
                } else {
                    retiredHeads.add(d.head());
                    retiredTombstones.add(new RetiredTombstone(d.tableKey(), d.rid(), d.head(), retiredAt));
                }
            } finally {
                lockManager.releaseRowLock(MvccVersionStore.GC_TX_ID, lockKey);
            }
        }
        if (allCleaned && horizon != Long.MAX_VALUE) {
            txManager.pruneCommittedBefore(horizon);
        }
        return allCleaned && !versionStore.hasUnreclaimedDeadVersions(txManager, retiredHeads);
    }

    private void tryAutoCheckpoint() {
        LockHandle permit = lockManager.tryAcquireWriterPermitNow();
        if (permit == null) {
            return;
        }
        boolean interrupted = Thread.interrupted();
        try {
            if (!isPoisoned() && !closed.get()) {
                checkpointLocked(false);
            }
        } catch (RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "Auto-checkpoint failed; WAL is kept for the next checkpoint", e);
        } finally {
            permit.release();
            if (interrupted) {
                Thread.currentThread().interrupt();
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
            checkpointLocked(false);
        } finally {
            permit.release();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void checkpointLocked(boolean closing) {
        if (inMemory) {
            return;
        }
        boolean allDeadCleaned = runMvccGcForCheckpoint(closing);
        long sequenceMark = sequenceAdvances.get();
        try {
            bufferPool.flushAll();
        } catch (RuntimeException | Error e) {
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
        if (allDeadCleaned) {
            walManager.append(0L, WalRecordType.CHECKPOINT, -1, null, true);
            walManager.truncate();
            unsyncedPageWalPos.clear();
            commitsSinceCheckpoint.set(0);
            persistedSequenceAdvances = sequenceMark;
        }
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
                checkpointLocked(true);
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
            Transaction writer = currentExclusiveWriter;
            return writer != null && writer.needsBeforeImage(pageId);
        }

        @Override
        public void beforePageModify(int pageId, byte[] beforeImage) {
            Transaction writer = currentExclusiveWriter;
            if (writer == null || !writer.captureBeforeImage(pageId, beforeImage) || !walManager.isEnabled()) {
                return;
            }
            long pos;
            try {
                pos = walManager.appendNoSyncAndGetPos(writer.getTxId(), WalRecordType.PAGE_BEFORE, pageId, beforeImage);
            } catch (RuntimeException e) {
                writer.forgetTxImage(pageId);
                throw e;
            }
            recordPageWalPos(pageId, pos);
        }

        @Override
        public void onPageAllocated(int pageId) {
            Transaction writer = currentExclusiveWriter;
            if (writer != null) {
                writer.recordNewPage(pageId);
            }
        }

        @Override
        public void beforePageFlush(int pageId) {
            checkNotPoisoned();
            Long requiredWalSize = unsyncedPageWalPos.get(pageId);
            if (requiredWalSize != null) {
                walManager.syncTo(requiredWalSize);
                unsyncedPageWalPos.remove(pageId, requiredWalSize);
            }
        }

        @Override
        public void beforeFlushAll() {
            checkNotPoisoned();
            walManager.sync();
        }
    }
}
