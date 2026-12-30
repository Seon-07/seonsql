package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.nio.BufferUnderflowException;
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
    static final int MAGIC = 0x53454F4E;
    /** Format of all files of a database; those of format 4 are read too, and those of any other are rejected. */
    public static final int VERSION = 5;

    private final Path catalogPath;
    /** Never changed once it is here: every change puts another map in its place, so lookups need no lock. */
    private volatile Map<String, TableMetadata> tables;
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
        putTableForce(meta);
    }

    public synchronized void putTableForce(TableMetadata meta) {
        Map<String, TableMetadata> changed = new LinkedHashMap<>(tables);
        changed.put(meta.getTableName().toLowerCase(), meta);
        tables = changed;
    }

    public synchronized TableMetadata dropTable(String tableName) {
        Map<String, TableMetadata> changed = new LinkedHashMap<>(tables);
        TableMetadata dropped = changed.remove(tableName.toLowerCase());
        tables = changed;
        return dropped;
    }

    public boolean hasTable(String tableName) {
        return tables.containsKey(tableName.toLowerCase());
    }

    /** @return null when there is no such table */
    public TableMetadata findTable(String tableName) {
        return tables.get(tableName.toLowerCase());
    }

    public TableMetadata getTable(String tableName) {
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
        return CatalogFormat.write(tables.values(), sequences.values());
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
            forceDirectory(parent);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to write file atomically: " + target, e);
        }
    }

    /** Deletes the file if it exists, so that it does not come back after a power loss. */
    public static void deleteDurably(Path target) {
        try {
            Files.deleteIfExists(target);
            forceDirectory(target.toAbsolutePath().getParent());
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to delete file: " + target, e);
        }
    }

    /** Makes the creations, renames and deletions in the directory durable. */
    public static void forceDirectory(Path directory) throws IOException {
        if (directory == null) {
            return;
        }
        FileChannel dir;
        try {
            dir = FileChannel.open(directory, StandardOpenOption.READ);
        } catch (IOException e) {
            // Windows cannot open a directory as a channel; elsewhere the rename may not be durable
            boolean isWindows = System.getProperty("os.name", "").regionMatches(true, 0, "Windows", 0, 7);
            if (!isWindows && !(e instanceof AccessDeniedException)) {
                throw e;
            }
            return;
        }
        try (FileChannel openDir = dir) {
            openDir.force(true);
        }
    }

    public synchronized Snapshot snapshot() {
        return new Snapshot(serializeToBytes(), Collections.unmodifiableMap(new LinkedHashMap<>(sequences)));
    }

    /** Puts back the tables and the set of sequences of the snapshot; sequence values are kept, not rolled back. */
    public synchronized void restore(Snapshot snapshot) {
        Map<String, TableMetadata> restoredTables = new LinkedHashMap<>();
        read(snapshot.image(), restoredTables, new LinkedHashMap<>());
        tables = restoredTables;
        sequences.clear();
        sequences.putAll(snapshot.sequences());
    }

    /** Restores both tables and sequences from a serialized catalog image (used by snapshot restore). */
    public synchronized void restoreAll(byte[] image) {
        Map<String, TableMetadata> restoredTables = new LinkedHashMap<>();
        Map<String, SequenceMetadata> restoredSeqs = new LinkedHashMap<>();
        read(image, restoredTables, restoredSeqs);
        tables = restoredTables;
        sequences.clear();
        sequences.putAll(restoredSeqs);
    }

    /**
     * Catalog state for an in-memory rollback.
     * @implNote sequences are the live objects, not copies: values handed out after the snapshot stay consumed
     */
    public record Snapshot(byte[] image, Map<String, SequenceMetadata> sequences) {
    }

    static SeonSqlException corrupt() {
        return new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt catalog file");
    }

    /** @return true for a format whose files this version opens */
    public static boolean isKnownVersion(int version) {
        return version == VERSION || version == CatalogFormat4.VERSION;
    }

    /**
     * Rejects a catalog of an unknown format, before anything touches the files next to it.
     * @param head the first bytes of the catalog; a damaged one passes and fails when it is read
     * @throws SeonSqlException 0A000 the format is neither the current one nor 4
     */
    public static void requireKnownFormat(byte[] head) {
        ByteBuffer in = ByteBuffer.wrap(head);
        if (head.length >= 8 && in.getInt() == MAGIC) {
            requireKnownVersion(in.getInt());
        }
    }

    private static void requireKnownVersion(int version) {
        if (!isKnownVersion(version)) {
            throw new SeonSqlException(SqlState.UNSUPPORTED_FEATURE, "The database has file format " + version + ", but this version of"
                    + " SeonSQL only opens format " + CatalogFormat4.VERSION + " or " + VERSION + "; its files were not changed");
        }
    }

    private void load(byte[] image) {
        byte[] content = image;
        if (content == null) {
            try {
                content = Files.readAllBytes(catalogPath);
            } catch (IOException e) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to load catalog", e);
            }
        }
        Map<String, TableMetadata> loaded = new LinkedHashMap<>();
        read(content, loaded, sequences);
        tables = loaded;
    }

    private static void read(byte[] image, Map<String, TableMetadata> tables, Map<String, SequenceMetadata> sequences) {
        ByteBuffer in = ByteBuffer.wrap(image);
        try {
            if (in.getInt() != MAGIC) {
                throw corrupt();
            }
            int version = in.getInt();
            requireKnownVersion(version);
            if (version == CatalogFormat4.VERSION) {
                CatalogFormat4.read(in, tables, sequences);
            } else {
                CatalogFormat.read(in, tables, sequences);
            }
        } catch (IOException | IllegalArgumentException | BufferUnderflowException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt catalog file", e);
        }
    }

    public synchronized Collection<SequenceMetadata> getAllSequences() {
        return Collections.unmodifiableCollection(new ArrayList<>(sequences.values()));
    }
}
