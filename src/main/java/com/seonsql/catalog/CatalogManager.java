package com.seonsql.catalog;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.type.DataType;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class CatalogManager {
    private static final int MAGIC = 0x53454F4E;
    private static final int VERSION = 1;

    private final Path catalogPath;
    private final Map<String, TableMetadata> tables;
    private final Map<String, SequenceMetadata> sequences;

    public CatalogManager(Path catalogPath) {
        this.catalogPath = catalogPath;
        this.tables = new LinkedHashMap<>();
        this.sequences = new LinkedHashMap<>();
        if (catalogPath != null) {
            load();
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

    public synchronized long nextSequenceValue(String name) {
        SequenceMetadata seq = sequences.get(name.toLowerCase());
        if (seq == null) {
            throw new SeonSqlException(SqlState.TABLE_NOT_FOUND, "Sequence not found: " + name);
        }
        return seq.nextVal();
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
        try {
            Path parent = catalogPath.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = catalogPath.resolveSibling(catalogPath.getFileName() + ".tmp");
            try (DataOutputStream dos = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
                writeCatalog(dos);
                dos.flush();
            }
            Files.move(tmp, catalogPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to save catalog", e);
        }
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
            List<Integer> pages = table.getPageIds();
            dos.writeInt(pages.size());
            for (int pid : pages) {
                dos.writeInt(pid);
            }
            List<ForeignKeyDefinition> fks = table.getForeignKeys();
            dos.writeInt(fks.size());
            for (ForeignKeyDefinition fk : fks) {
                dos.writeUTF(fk.getConstraintName() == null ? "" : fk.getConstraintName());
                dos.writeUTF(fk.getColumnName());
                dos.writeUTF(fk.getReferencedTable());
                dos.writeUTF(fk.getReferencedColumn());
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
        }
        dos.writeInt(sequences.size());
        for (SequenceMetadata seq : sequences.values()) {
            dos.writeUTF(seq.getName());
            dos.writeLong(seq.currentNextValue());
            dos.writeLong(seq.getIncrementBy());
        }
    }

    private void load() {
        if (!Files.exists(catalogPath)) {
            return;
        }
        try (DataInputStream dis = new DataInputStream(new BufferedInputStream(Files.newInputStream(catalogPath)))) {
            int magic = dis.readInt();
            int version = dis.readInt();
            if (magic != MAGIC || version != VERSION) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt catalog file");
            }
            int tableCount = dis.readInt();
            for (int t = 0; t < tableCount; t++) {
                String tableName = dis.readUTF();
                long autoInc = dis.readLong();
                int colCount = dis.readInt();
                List<ColumnDefinition> cols = new ArrayList<>(colCount);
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
                int pkCount = dis.readInt();
                List<String> pkCols = new ArrayList<>(pkCount);
                for (int p = 0; p < pkCount; p++) {
                    pkCols.add(dis.readUTF());
                }
                int pageCount = dis.readInt();
                List<Integer> pages = new ArrayList<>(pageCount);
                for (int p = 0; p < pageCount; p++) {
                    pages.add(dis.readInt());
                }
                int fkCount = dis.readInt();
                List<ForeignKeyDefinition> fks = new ArrayList<>(fkCount);
                for (int f = 0; f < fkCount; f++) {
                    String cName = dis.readUTF();
                    String colName = dis.readUTF();
                    String refTable = dis.readUTF();
                    String refCol = dis.readUTF();
                    fks.add(new ForeignKeyDefinition(cName, colName, refTable, refCol));
                }
                int idxCount = dis.readInt();
                List<IndexDefinition> idxs = new ArrayList<>(idxCount);
                for (int i = 0; i < idxCount; i++) {
                    String idxName = dis.readUTF();
                    boolean unique = dis.readBoolean();
                    int idxColCount = dis.readInt();
                    List<String> idxCols = new ArrayList<>(idxColCount);
                    for (int j = 0; j < idxColCount; j++) {
                        idxCols.add(dis.readUTF());
                    }
                    idxs.add(new IndexDefinition(idxName, tableName, idxCols, unique));
                }
                TableMetadata meta = new TableMetadata(tableName, cols, pkCols, fks, idxs, pages, autoInc);
                tables.put(tableName.toLowerCase(), meta);
            }
            int seqCount = dis.readInt();
            for (int s = 0; s < seqCount; s++) {
                String name = dis.readUTF();
                long nextVal = dis.readLong();
                long inc = dis.readLong();
                sequences.put(name.toLowerCase(), new SequenceMetadata(name, nextVal, inc));
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to load catalog", e);
        }
    }

    public synchronized Collection<SequenceMetadata> getAllSequences() {
        return Collections.unmodifiableCollection(new ArrayList<>(sequences.values()));
    }
}
