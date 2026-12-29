package com.seon.seonsql.catalog;

import com.seon.seonsql.type.DataType;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Reads the catalog format of SeonSQL 3.1.0; the next save writes the current one. */
final class CatalogFormat4 {
    static final int VERSION = 4;

    private CatalogFormat4() {
    }

    /** @param in the catalog after its magic number and version */
    static void read(ByteBuffer in, Map<String, TableMetadata> tables, Map<String, SequenceMetadata> sequences) throws IOException {
        for (int left = readCount(in); left > 0; left--) {
            TableMetadata table = readTable(in);
            tables.put(table.getTableName().toLowerCase(), table);
        }
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            sequences.put(name.toLowerCase(), new SequenceMetadata(name, in.getLong(), in.getLong()));
        }
    }

    private static TableMetadata readTable(ByteBuffer in) throws IOException {
        String tableName = readText(in);
        long autoIncrementCounter = in.getLong();
        List<ColumnDefinition> columns = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            columns.add(new ColumnDefinition(readText(in), DataType.fromCode(in.get()), in.get() != 0, in.get() != 0, in.get() != 0,
                    in.get() != 0, in.get() != 0 ? readText(in) : null, in.getInt(), in.getInt(), in.getInt()));
        }
        List<String> primaryKey = readTexts(in);
        List<Integer> pageIds = CatalogFormat.readPageIds(in);
        List<ForeignKeyDefinition> foreignKeys = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            String column = readText(in);
            String referencedTable = readText(in);
            String referencedColumn = readText(in);
            foreignKeys.add(new ForeignKeyDefinition(name.isEmpty() ? null : name, List.of(column), referencedTable,
                    referencedColumn.isEmpty() ? List.of() : List.of(referencedColumn),
                    ForeignKeyDefinition.Action.fromCode(in.get()), ForeignKeyDefinition.Action.fromCode(in.get())));
        }
        List<IndexDefinition> indexes = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            String name = readText(in);
            boolean isUnique = in.get() != 0;
            indexes.add(new IndexDefinition(name, tableName, readTexts(in), isUnique));
        }
        List<CheckConstraint> checks = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            checks.add(new CheckConstraint(readText(in), readText(in)));
        }
        return new TableMetadata(tableName, columns, primaryKey, foreignKeys, indexes, checks, pageIds, autoIncrementCounter);
    }

    private static List<String> readTexts(ByteBuffer in) throws IOException {
        List<String> texts = new ArrayList<>();
        for (int left = readCount(in); left > 0; left--) {
            texts.add(readText(in));
        }
        return texts;
    }

    private static int readCount(ByteBuffer in) {
        int count = in.getInt();
        if (count < 0 || count > in.remaining()) {
            throw CatalogManager.corrupt();
        }
        return count;
    }

    /** Text as DataOutput.writeUTF stores it. */
    private static String readText(ByteBuffer in) throws IOException {
        byte[] utf = new byte[2 + (in.getShort() & 0xFFFF)];
        in.position(in.position() - 2).get(utf);
        return new DataInputStream(new ByteArrayInputStream(utf)).readUTF();
    }
}
