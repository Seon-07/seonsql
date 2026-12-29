package com.seon.seonsql.catalog;

import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Varint;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** Catalog format 5: varint counts and lengths, UTF-8 names, and key columns as positions in the table. */
final class CatalogFormat {
    private static final int NULLABLE = 1;
    private static final int PRIMARY_KEY = 1 << 1;
    private static final int AUTO_INCREMENT = 1 << 2;
    private static final int UNIQUE = 1 << 3;
    private static final int HAS_DEFAULT = 1 << 4;
    private static final int HAS_LENGTH = 1 << 5;
    private static final int HAS_PRECISION = 1 << 6;
    private static final int HAS_SCALE = 1 << 7;

    private ByteBuffer out = ByteBuffer.allocate(512);

    private CatalogFormat() {
    }

    static byte[] write(Collection<TableMetadata> tables, Collection<SequenceMetadata> sequences) {
        CatalogFormat catalog = new CatalogFormat();
        catalog.out.putInt(CatalogManager.MAGIC).putInt(CatalogManager.VERSION);
        catalog.writeNumber(tables.size());
        tables.forEach(catalog::writeTable);
        catalog.writeNumber(sequences.size());
        for (SequenceMetadata sequence : sequences) {
            catalog.writeText(sequence.getName());
            catalog.writeNumber(Varint.zigzag(sequence.currentNextValue()));
            catalog.writeNumber(Varint.zigzag(sequence.getIncrementBy()));
        }
        return Arrays.copyOf(catalog.out.array(), catalog.out.position());
    }

    private void writeTable(TableMetadata table) {
        writeText(table.getTableName());
        writeNumber(table.getAutoIncrementCounter());
        List<ColumnDefinition> columns = table.getColumns();
        writeNumber(columns.size());
        for (ColumnDefinition column : columns) {
            String defaultLiteral = column.getDefaultLiteral();
            writeText(column.getName());
            writeByte(column.getType().getCode());
            writeByte((column.isNullable() ? NULLABLE : 0) | (column.isPrimaryKey() ? PRIMARY_KEY : 0)
                    | (column.isAutoIncrement() ? AUTO_INCREMENT : 0) | (column.isUnique() ? UNIQUE : 0)
                    | (defaultLiteral != null ? HAS_DEFAULT : 0) | (column.getLength() != 0 ? HAS_LENGTH : 0)
                    | (column.getPrecision() != 0 ? HAS_PRECISION : 0) | (column.getScale() != 0 ? HAS_SCALE : 0));
            if (defaultLiteral != null) {
                writeText(defaultLiteral);
            }
            for (int size : new int[] {column.getLength(), column.getPrecision(), column.getScale()}) {
                if (size != 0) {
                    writeNumber(size);
                }
            }
        }
        writeNumber(table.getPrimaryKeyColumns().size());
        writePositions(table, table.getPrimaryKeyColumns());
        writePageIds(table.getPageIds());
        writeNumber(table.getForeignKeys().size());
        for (ForeignKeyDefinition fk : table.getForeignKeys()) {
            writeText(fk.getConstraintName() == null ? "" : fk.getConstraintName());
            writeNumber(fk.getColumnNames().size());
            writePositions(table, fk.getColumnNames());
            writeText(fk.getReferencedTable());
            // names, since the parent may come later in the file or may not exist yet
            writeNumber(fk.getReferencedColumns().size());
            fk.getReferencedColumns().forEach(this::writeText);
            writeByte(fk.getOnDelete().getCode() | fk.getOnUpdate().getCode() << 4);
        }
        writeNumber(table.getIndexes().size());
        for (IndexDefinition index : table.getIndexes()) {
            writeText(index.getName());
            writeNumber((long) index.getColumns().size() << 1 | (index.isUnique() ? 1 : 0));
            writePositions(table, index.getColumns());
        }
        writeNumber(table.getChecks().size());
        for (CheckConstraint check : table.getChecks()) {
            writeText(check.name());
            writeText(check.sqlText());
        }
    }

    private void writePositions(TableMetadata table, List<String> columnNames) {
        for (String name : columnNames) {
            writeNumber(table.getColumnIndex(name));
        }
    }

    /** Number of pages, then per run of consecutive ids its distance from the end of the run before and its length. */
    private void writePageIds(List<Integer> pageIds) {
        writeNumber(pageIds.size());
        long next = 0;
        int written = 0;
        while (written < pageIds.size()) {
            long first = pageIds.get(written);
            int length = 1;
            while (written + length < pageIds.size() && pageIds.get(written + length) == first + length) {
                length++;
            }
            writeNumber(Varint.zigzag(first - next));
            writeNumber(length);
            next = first + length;
            written += length;
        }
    }

    private void writeText(String text) {
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        writeNumber(utf8.length);
        reserve(utf8.length);
        out.put(utf8);
    }

    private void writeNumber(long n) {
        reserve(Varint.MAX_SIZE);
        Varint.write(out, n);
    }

    private void writeByte(int b) {
        reserve(1);
        out.put((byte) b);
    }

    private void reserve(int size) {
        if (out.remaining() < size) {
            out = ByteBuffer.allocate(Math.max(2 * out.capacity(), out.position() + size)).put(out.flip());
        }
    }

    /** @param in the catalog after its magic number and version */
    static void read(ByteBuffer in, Map<String, TableMetadata> tables, Map<String, SequenceMetadata> sequences) {
        for (int left = readCount(in); left > 0; left--) {
            TableMetadata table = readTable(in);
            tables.put(table.getTableName().toLowerCase(), table);
        }
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            long nextValue = Varint.unzigzag(Varint.read(in));
            sequences.put(name.toLowerCase(), new SequenceMetadata(name, nextValue, Varint.unzigzag(Varint.read(in))));
        }
        if (in.hasRemaining()) {
            throw CatalogManager.corrupt();
        }
    }

    private static TableMetadata readTable(ByteBuffer in) {
        String tableName = readText(in);
        long autoIncrementCounter = Varint.read(in);
        List<ColumnDefinition> columns = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            DataType type = DataType.fromCode(in.get());
            int flags = in.get();
            columns.add(new ColumnDefinition(name, type, (flags & NULLABLE) != 0, (flags & PRIMARY_KEY) != 0,
                    (flags & AUTO_INCREMENT) != 0, (flags & UNIQUE) != 0, (flags & HAS_DEFAULT) != 0 ? readText(in) : null,
                    (flags & HAS_LENGTH) != 0 ? readInt(in) : 0, (flags & HAS_PRECISION) != 0 ? readInt(in) : 0,
                    (flags & HAS_SCALE) != 0 ? readInt(in) : 0));
        }
        List<String> primaryKey = readPositions(in, readCount(in), columns);
        List<Integer> pageIds = readPageIds(in);
        List<ForeignKeyDefinition> foreignKeys = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            List<String> columnNames = readPositions(in, readCount(in), columns);
            String referencedTable = readText(in);
            List<String> referencedColumns = new ArrayList<>();
            for (int names = readCount(in); names > 0; names--) {
                referencedColumns.add(readText(in));
            }
            if (columnNames.isEmpty() || (!referencedColumns.isEmpty() && referencedColumns.size() != columnNames.size())) {
                throw CatalogManager.corrupt();
            }
            int actions = in.get();
            foreignKeys.add(new ForeignKeyDefinition(name.isEmpty() ? null : name, columnNames, referencedTable, referencedColumns,
                    ForeignKeyDefinition.Action.fromCode(actions & 0xF), ForeignKeyDefinition.Action.fromCode(actions >> 4 & 0xF)));
        }
        List<IndexDefinition> indexes = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            long sizeAndUnique = Varint.read(in);
            indexes.add(new IndexDefinition(name, tableName, readPositions(in, sizeAndUnique >>> 1, columns), (sizeAndUnique & 1) != 0));
        }
        List<CheckConstraint> checks = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            checks.add(new CheckConstraint(readText(in), readText(in)));
        }
        return new TableMetadata(tableName, columns, primaryKey, foreignKeys, indexes, checks, pageIds, autoIncrementCounter);
    }

    private static List<String> readPositions(ByteBuffer in, long count, List<ColumnDefinition> columns) {
        List<String> names = new ArrayList<>();
        for (long left = count; left > 0; left--) {
            long position = Varint.read(in);
            if (position < 0 || position >= columns.size()) {
                throw CatalogManager.corrupt();
            }
            names.add(columns.get((int) position).getName());
        }
        return names;
    }

    static List<Integer> readPageIds(ByteBuffer in) {
        long pageCount = Varint.read(in);
        if (pageCount < 0) {
            throw CatalogManager.corrupt();
        }
        List<Long> runs = new ArrayList<>();
        long next = 0;
        long left = pageCount;
        while (left > 0) {
            long first = next + Varint.unzigzag(Varint.read(in));
            long length = Varint.read(in);
            if (length < 1 || length > left || first < 0 || first > Integer.MAX_VALUE - (length - 1)) {
                throw CatalogManager.corrupt();
            }
            next = first + length;
            left -= length;
            runs.add(first << 32 | next - 1);
        }
        long last = -1;
        for (long run : runs.stream().sorted().toList()) {
            if (run >>> 32 <= last) {
                throw CatalogManager.corrupt();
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

    private static String readText(ByteBuffer in) {
        int length = readCount(in);
        String text = new String(in.array(), in.arrayOffset() + in.position(), length, StandardCharsets.UTF_8);
        in.position(in.position() + length);
        return text;
    }

    /** @return a number of things of at least a byte each, so a damaged one is refused before it takes memory */
    private static int readCount(ByteBuffer in) {
        long count = Varint.read(in);
        if (count < 0 || count > in.remaining()) {
            throw CatalogManager.corrupt();
        }
        return (int) count;
    }

    private static int readInt(ByteBuffer in) {
        long n = Varint.read(in);
        if (n != (int) n) {
            throw CatalogManager.corrupt();
        }
        return (int) n;
    }
}
