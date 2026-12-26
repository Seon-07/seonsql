package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Varint;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CatalogManager {
    private static final int MAGIC = 0x53454F4E;
    /** Format of all files of a database. v4 packs rows by page and has a WAL header; files of other formats are rejected. */
    public static final int VERSION = 4;

    private final Path catalogPath;
    private final Map<String, TableMetadata> tables;
    private final Map<String, SequenceMetadata> sequences;

    public CatalogManager(Path catalogPath) {
        this(catalogPath, null);
    }

    /** @param image serialized catalog to use instead of the content of the file, or null */
    public CatalogManager(Path catalogPath, byte[] image) {
        this.catalogPath = catalogPath;
        this.tables = new LinkedHashMap<>();
        this.sequences = new LinkedHashMap<>();
        if (image != null || (catalogPath != null && Files.exists(catalogPath))) {
            load(image);
        }
    }

    public synchronized void registerTable(TableMetadata meta) {
        String key = meta.getTableName().toLowerCase();
        if (tables.containsKey(key)) {
            throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Table already exists: " + meta.getTableName());
        }
        tables.put(key, meta);
    }

    public synchronized void putTableForce(TableMetadata meta) {
        tables.put(meta.getTableName().toLowerCase(), meta);
    }

    public synchronized TableMetadata dropTable(String tableName) {
        return tables.remove(tableName.toLowerCase());
    }

    public synchronized boolean hasTable(String tableName) {
        return tables.containsKey(tableName.toLowerCase());
    }

    public synchronized TableMetadata getTable(String tableName) {
        TableMetadata meta = tables.get(tableName.toLowerCase());
        if (meta == null) {
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Table not found: " + tableName);
        }
        return meta;
    }

    public synchronized Collection<TableMetadata> getAllTables() {
        return new ArrayList<>(tables.values());
    }

    /**
     * Detached copies of all table definitions by lower-case name, without their page ids.
     * @implNote safe only while no other thread can change the schema: at open or under the writer permit
     */
    public synchronized Map<String, TableMetadata> copyTables() {
        Map<String, TableMetadata> copies = new LinkedHashMap<>();
        tables.forEach((key, table) -> copies.put(key, new TableMetadata(table.getTableName(), table.getColumns(),
                table.getPrimaryKeyColumns(), table.getForeignKeys(), table.getIndexes(), table.getChecks(), List.of(),
                table.getAutoIncrementCounter())));
        return Collections.unmodifiableMap(copies);
    }

    public synchronized void createSequence(String name, long startWith, long incrementBy, boolean ifNotExists) {
        String key = name.toLowerCase();
        if (sequences.containsKey(key)) {
            if (ifNotExists) {
                return;
            }
            throw new SeonSqlException(SqlState.DUPLICATE_TABLE, "Sequence already exists: " + name);
        }
        sequences.put(key, new SequenceMetadata(name, startWith, incrementBy));
    }

    public synchronized void dropSequence(String name, boolean ifExists) {
        String key = name.toLowerCase();
        if (sequences.remove(key) == null && !ifExists) {
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Sequence not found: " + name);
        }
    }

    public record SequenceAdvance(long value, long newNextValue, long incrementBy) {
    }

    public synchronized long nextSequenceValue(String name) {
        return advanceSequence(name).value();
    }

    public synchronized SequenceAdvance advanceSequence(String name) {
        SequenceMetadata seq = sequences.get(name.toLowerCase());
        if (seq == null) {
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Sequence not found: " + name);
        }
        long val = seq.nextVal();
        return new SequenceAdvance(val, seq.currentNextValue(), seq.getIncrementBy());
    }

    /** Replays a WAL SEQUENCE_ADVANCE record if the sequence still exists with the same increment direction. */
    public synchronized void replaySequenceAdvance(String name, long newNextValue, long incrementBy) {
        SequenceMetadata seq = sequences.get(name.toLowerCase());
        if (seq != null && seq.getIncrementBy() == incrementBy) {
            seq.advanceTo(newNextValue);
        }
    }

    public synchronized boolean hasSequence(String name) {
        return sequences.containsKey(name.toLowerCase());
    }

    public synchronized byte[] serializeToBytes() {
        try {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream(256);
            try (DataOutputStream dos = new DataOutputStream(baos)) {
                writeCatalog(dos);
                dos.flush();
            }
            return baos.toByteArray();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to serialize catalog", e);
        }
    }

    public synchronized void save() {
        if (catalogPath == null) {
            return;
        }
        writeAtomically(catalogPath, serializeToBytes());
    }

    /** Durably replaces the target file: fsynced temp file, atomic rename, then directory fsync. */
    public static void writeAtomically(Path target, byte[] bytes) {
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buf = ByteBuffer.wrap(bytes);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            if (parent != null) {
                FileChannel dir;
                try {
                    dir = FileChannel.open(parent, StandardOpenOption.READ);
                } catch (IOException e) {
                    // Windows cannot open a directory as a channel; elsewhere the rename may not be durable
                    boolean isWindows = System.getProperty("os.name", "").regionMatches(true, 0, "Windows", 0, 7);
                    if (!isWindows && !(e instanceof AccessDeniedException)) {
                        throw e;
                    }
                    dir = null;
                }
                if (dir != null) {
                    try (FileChannel openDir = dir) {
                        openDir.force(true);
                    }
                }
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to write file atomically: " + target, e);
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(serializeToBytes(), Collections.unmodifiableMap(new LinkedHashMap<>(sequences)));
    }

    /** Puts back the tables and the set of sequences of the snapshot; sequence values are kept, not rolled back. */
    public synchronized void restore(Snapshot snapshot) {
        Map<String, TableMetadata> restoredTables = new LinkedHashMap<>();
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(snapshot.image()))) {
            readCatalog(dis, restoredTables, new LinkedHashMap<>());
        } catch (IOException | IllegalArgumentException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to restore catalog", e);
        }
        tables.clear();
        tables.putAll(restoredTables);
        sequences.clear();
        sequences.putAll(snapshot.sequences());
    }

    /** Restores both tables and sequences from a serialized catalog image (used by snapshot restore). */
    public synchronized void restoreAll(byte[] image) {
        Map<String, TableMetadata> restoredTables = new LinkedHashMap<>();
        Map<String, SequenceMetadata> restoredSeqs = new LinkedHashMap<>();
        try (DataInputStream dis = new DataInputStream(new ByteArrayInputStream(image))) {
            readCatalog(dis, restoredTables, restoredSeqs);
        } catch (IOException | IllegalArgumentException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to restore catalog", e);
        }
        tables.clear();
        tables.putAll(restoredTables);
        sequences.clear();
        sequences.putAll(restoredSeqs);
    }

    /**
     * Catalog state for an in-memory rollback.
     * @implNote sequences are the live objects, not copies: values handed out after the snapshot stay consumed
     */
    public record Snapshot(byte[] image, Map<String, SequenceMetadata> sequences) {
    }

    private void writeCatalog(DataOutputStream dos) throws IOException {
        dos.writeInt(MAGIC);
        dos.writeInt(VERSION);
        dos.writeInt(tables.size());
        for (TableMetadata table : tables.values()) {
            dos.writeUTF(table.getTableName());
            dos.writeLong(table.getAutoIncrementCounter());
            List<ColumnDefinition> cols = table.getColumns();
            dos.writeInt(cols.size());
            for (ColumnDefinition col : cols) {
                dos.writeUTF(col.getName());
                dos.writeByte(col.getType().getCode());
                dos.writeBoolean(col.isNullable());
                dos.writeBoolean(col.isPrimaryKey());
                dos.writeBoolean(col.isAutoIncrement());
                dos.writeBoolean(col.isUnique());
                dos.writeBoolean(col.getDefaultLiteral() != null);
                if (col.getDefaultLiteral() != null) {
                    dos.writeUTF(col.getDefaultLiteral());
                }
                dos.writeInt(col.getLength());
                dos.writeInt(col.getPrecision());
                dos.writeInt(col.getScale());
            }
            List<String> pkCols = table.getPrimaryKeyColumns();
            dos.writeInt(pkCols.size());
            for (String pk : pkCols) {
                dos.writeUTF(pk);
            }
            writePageIds(dos, table.getPageIds());
            List<ForeignKeyDefinition> fks = table.getForeignKeys();
            dos.writeInt(fks.size());
            for (ForeignKeyDefinition fk : fks) {
                dos.writeUTF(fk.getConstraintName() == null ? "" : fk.getConstraintName());
                dos.writeUTF(fk.getColumnName());
                dos.writeUTF(fk.getReferencedTable());
                dos.writeUTF(fk.getReferencedColumn());
                dos.writeByte(fk.getOnDelete().getCode());
                dos.writeByte(fk.getOnUpdate().getCode());
            }
            List<IndexDefinition> idxs = table.getIndexes();
            dos.writeInt(idxs.size());
            for (IndexDefinition idx : idxs) {
                dos.writeUTF(idx.getName());
                dos.writeBoolean(idx.isUnique());
                dos.writeInt(idx.getColumns().size());
                for (String col : idx.getColumns()) {
                    dos.writeUTF(col);
                }
            }
            List<CheckConstraint> checks = table.getChecks();
            dos.writeInt(checks.size());
            for (CheckConstraint check : checks) {
                dos.writeUTF(check.name());
                dos.writeUTF(check.sqlText());
            }
        }
        dos.writeInt(sequences.size());
        for (SequenceMetadata seq : sequences.values()) {
            dos.writeUTF(seq.getName());
            dos.writeLong(seq.currentNextValue());
            dos.writeLong(seq.getIncrementBy());
        }
    }

    /** Number of pages, then per run of consecutive ids its distance from the end of the run before and its length. */
    private static void writePageIds(DataOutputStream dos, List<Integer> pageIds) throws IOException {
        Varint.write(dos, pageIds.size());
        long next = 0;
        int written = 0;
        while (written < pageIds.size()) {
            long first = pageIds.get(written);
            int length = 1;
            while (written + length < pageIds.size() && pageIds.get(written + length) == first + length) {
                length++;
            }
            Varint.write(dos, Varint.zigzag(first - next));
            Varint.write(dos, length);
            next = first + length;
            written += length;
        }
    }

    private static List<Integer> readPageIds(DataInputStream dis) throws IOException {
        long pageCount = Varint.read(dis);
        if (pageCount < 0) {
            throw corrupt();
        }
        List<Long> runs = new ArrayList<>();
        long next = 0;
        long left = pageCount;
        while (left > 0) {
            long first = next + Varint.unzigzag(Varint.read(dis));
            long length = Varint.read(dis);
            if (length < 1 || length > left || first < 0 || first > Integer.MAX_VALUE - (length - 1)) {
                throw corrupt();
            }
            next = first + length;
            left -= length;
            runs.add(first << 32 | next - 1);
        }
        long last = -1;
        for (long run : runs.stream().sorted().toList()) {
            if (run >>> 32 <= last) {
                throw corrupt();
            }
            last = (int) run;
        }
        // only now: a damaged length no longer matches the page count, so it cannot ask for much memory
        List<Integer> pageIds = new ArrayList<>((int) pageCount);
        for (long run : runs) {
            for (long pageId = run >>> 32; pageId <= (int) run; pageId++) {
                pageIds.add((int) pageId);
            }
        }
        return pageIds;
    }

    private static int readCount(DataInputStream dis) throws IOException {
        int count = dis.readInt();
        if (count < 0) {
            throw corrupt();
        }
        return count;
    }

    private static SeonSqlException corrupt() {
        return new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt catalog file");
    }

    /**
     * Rejects a catalog another version wrote, before anything touches the files next to it.
     * @param head the first bytes of the catalog; a damaged one passes and fails when it is read
     * @throws SeonSqlException 0A000 the format is not the current one
     */
    public static void requireCurrentFormat(byte[] head) {
        ByteBuffer in = ByteBuffer.wrap(head);
        if (head.length >= 8 && in.getInt() == MAGIC) {
            requireCurrentVersion(in.getInt());
        }
    }

    private static void requireCurrentVersion(int version) {
        if (version != VERSION) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "The database has file format " + version
                    + ", but this version of SeonSQL only opens format " + VERSION + "; its files were not changed");
        }
    }

    private void load(byte[] image) {
        try (DataInputStream dis = new DataInputStream(image != null
                ? new ByteArrayInputStream(image)
                : new BufferedInputStream(Files.newInputStream(catalogPath)))) {
            readCatalog(dis, tables, sequences);
        } catch (IOException | IllegalArgumentException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to load catalog", e);
        }
    }

    private static void readCatalog(
            DataInputStream dis,
            Map<String, TableMetadata> tables,
            Map<String, SequenceMetadata> sequences
    ) throws IOException {
        if (dis.readInt() != MAGIC) {
            throw corrupt();
        }
        requireCurrentVersion(dis.readInt());
        int tableCount = readCount(dis);
        for (int t = 0; t < tableCount; t++) {
            String tableName = dis.readUTF();
            long autoInc = dis.readLong();
            int colCount = readCount(dis);
            List<ColumnDefinition> cols = new ArrayList<>();
            for (int c = 0; c < colCount; c++) {
                String name = dis.readUTF();
                DataType type = DataType.fromCode(dis.readByte());
                boolean nullable = dis.readBoolean();
                boolean pk = dis.readBoolean();
                boolean isAutoInc = dis.readBoolean();
                boolean unique = dis.readBoolean();
                String defLit = dis.readBoolean() ? dis.readUTF() : null;
                int len = dis.readInt();
                int prec = dis.readInt();
                int scale = dis.readInt();
                cols.add(new ColumnDefinition(name, type, nullable, pk, isAutoInc, unique, defLit, len, prec, scale));
            }
            int pkCount = readCount(dis);
            List<String> pkCols = new ArrayList<>();
            for (int p = 0; p < pkCount; p++) {
                pkCols.add(dis.readUTF());
            }
            List<Integer> pages = readPageIds(dis);
            int fkCount = readCount(dis);
            List<ForeignKeyDefinition> fks = new ArrayList<>();
            for (int f = 0; f < fkCount; f++) {
                String cName = dis.readUTF();
                String colName = dis.readUTF();
                String refTable = dis.readUTF();
                String refCol = dis.readUTF();
                ForeignKeyDefinition.Action onDelete = ForeignKeyDefinition.Action.fromCode(dis.readByte());
                ForeignKeyDefinition.Action onUpdate = ForeignKeyDefinition.Action.fromCode(dis.readByte());
                fks.add(new ForeignKeyDefinition(cName, colName, refTable, refCol, onDelete, onUpdate));
            }
            int idxCount = readCount(dis);
            List<IndexDefinition> idxs = new ArrayList<>();
            for (int i = 0; i < idxCount; i++) {
                String idxName = dis.readUTF();
                boolean unique = dis.readBoolean();
                int idxColCount = readCount(dis);
                List<String> idxCols = new ArrayList<>();
                for (int j = 0; j < idxColCount; j++) {
                    idxCols.add(dis.readUTF());
                }
                idxs.add(new IndexDefinition(idxName, tableName, idxCols, unique));
            }
            int checkCount = readCount(dis);
            List<CheckConstraint> checks = new ArrayList<>();
            for (int c = 0; c < checkCount; c++) {
                checks.add(new CheckConstraint(dis.readUTF(), dis.readUTF()));
            }
            TableMetadata meta = new TableMetadata(tableName, cols, pkCols, fks, idxs, checks, pages, autoInc);
            tables.put(tableName.toLowerCase(), meta);
        }
        int seqCount = readCount(dis);
        for (int s = 0; s < seqCount; s++) {
            String name = dis.readUTF();
            long nextVal = dis.readLong();
            long inc = dis.readLong();
            sequences.put(name.toLowerCase(), new SequenceMetadata(name, nextVal, inc));
        }
    }

    public synchronized Collection<SequenceMetadata> getAllSequences() {
        return Collections.unmodifiableCollection(new ArrayList<>(sequences.values()));
    }
}
