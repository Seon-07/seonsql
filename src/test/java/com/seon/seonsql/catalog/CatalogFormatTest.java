package com.seon.seonsql.catalog;

import com.seon.seonsql.catalog.ForeignKeyDefinition.Action;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Varint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogFormatTest {
    private static final int COLUMNS = 300;

    @Test
    @DisplayName("every combination of column attributes, keys over 127 columns away, long texts and Korean names survive")
    void roundTrip() {
        // given
        CatalogManager catalog = sampleCatalog();

        // when
        byte[] image = catalog.serializeToBytes();
        CatalogManager copy = new CatalogManager(null, image);

        // then
        assertEquals(5, ByteBuffer.wrap(image).getInt(4));
        assertEquals(describe(catalog), describe(copy));
        assertArrayEquals(image, copy.serializeToBytes());
    }

    @Test
    @DisplayName("the schema of 100 entities with 10 columns, a foreign key and a sequence each stays below 22,000 bytes")
    void size() {
        CatalogManager catalog = new CatalogManager(null);
        for (int t = 0; t < 100; t++) {
            List<ColumnDefinition> columns = new ArrayList<>();
            columns.add(new ColumnDefinition("id", DataType.BIGINT, false, true, false, true, null, 0, 0, 0));
            for (int c = 0; c < 9; c++) {
                columns.add(c % 3 == 0
                        ? new ColumnDefinition("column_name_" + c, DataType.VARCHAR, true, false, false, false, null, 255, 0, 0)
                        : new ColumnDefinition("column_name_" + c, c % 3 == 1 ? DataType.BIGINT : DataType.TIMESTAMP, true, false,
                                false, false, null, 0, 0, 0));
            }
            List<ForeignKeyDefinition> keys = t == 0 ? List.of() : List.of(new ForeignKeyDefinition("fk_" + t,
                    List.of("column_name_1"), "entity_" + (t - 1), List.of("id"), Action.NO_ACTION, Action.NO_ACTION));
            catalog.registerTable(new TableMetadata("entity_" + t, columns, List.of("id"), keys, List.of(), List.of(), 0L));
            catalog.createSequence("entity_" + t + "_seq", 1, 50, false);
        }

        int size = catalog.serializeToBytes().length;

        assertTrue(size < 22_000, size + " bytes");
    }

    @Test
    @DisplayName("a catalog that is cut off or has a byte too many is corrupt")
    void wrongLength() {
        byte[] image = smallCatalog().serializeToBytes();
        for (int length = 0; length < image.length; length++) {
            assertCorrupt(Arrays.copyOf(image, length));
        }
        assertCorrupt(Arrays.copyOf(image, image.length + 1));
    }

    @ParameterizedTest
    @ValueSource(longs = {128, 100_000, Integer.MAX_VALUE, 1L << 31, 1L << 40, Long.MAX_VALUE, -1})
    @DisplayName("a huge number in place of any byte neither runs out of memory nor fails with another exception")
    void hugeNumbers(long number) {
        byte[] image = smallCatalog().serializeToBytes();
        for (int at = 8; at < image.length; at++) {
            ByteBuffer damaged = ByteBuffer.allocate(image.length + 10).put(image, 0, at);
            Varint.write(damaged, number);
            damaged.put(image, at + 1, image.length - at - 1);
            byte[] bytes = Arrays.copyOf(damaged.array(), damaged.position());
            try {
                new CatalogManager(null, bytes);
            } catch (SeonSqlException expected) {
                assertTrue(expected.getMessage().length() > 0);
            }
        }
        assertCorrupt(ByteBuffer.allocate(18).put(image, 0, 8).put(varint(number)).array());
    }

    @Test
    @DisplayName("a count that is not in its shortest form is corrupt")
    void longFormOfCount() {
        assertCorrupt(ByteBuffer.allocate(11).put(new CatalogManager(null).serializeToBytes(), 0, 8)
                .put(new byte[] {(byte) 0x80, 0, 0}).array());
    }

    private static byte[] varint(long number) {
        ByteBuffer out = ByteBuffer.allocate(Varint.size(number));
        Varint.write(out, number);
        return out.array();
    }

    private static void assertCorrupt(byte[] image) {
        SeonSqlException e = assertThrows(SeonSqlException.class, () -> new CatalogManager(null, image));
        assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
    }

    private static CatalogManager smallCatalog() {
        CatalogManager catalog = new CatalogManager(null);
        List<ColumnDefinition> columns = List.of(
                new ColumnDefinition("a", DataType.INT, false, true, true, true, null, 0, 0, 0),
                new ColumnDefinition("b", DataType.VARCHAR, true, false, false, true, "x", 9, 0, 0));
        catalog.registerTable(new TableMetadata("t", columns, List.of("a"),
                List.of(new ForeignKeyDefinition("fk", List.of("b", "a"), "p", List.of("c", "d"), Action.CASCADE, Action.SET_NULL)),
                List.of(new IndexDefinition("ix", "t", List.of("b", "a"), true)), List.of(new CheckConstraint("ck", "a > 0")),
                List.of(3, 4, 9), 7L));
        catalog.createSequence("s", 100, -5, false);
        return catalog;
    }

    private static CatalogManager sampleCatalog() {
        CatalogManager catalog = smallCatalog();
        DataType[] types = DataType.values();
        List<ColumnDefinition> columns = new ArrayList<>();
        for (int i = 0; i < COLUMNS; i++) {
            String defaultLiteral = (i & 16) == 0 ? null : i == 16 ? "\uAC00".repeat(70_000) : i == 48 ? "" : "'d" + i + "'";
            columns.add(new ColumnDefinition("\uCEEC\uB7FC_" + i, types[i % types.length], (i & 1) != 0, (i & 2) != 0, (i & 4) != 0,
                    (i & 8) != 0, defaultLiteral, (i & 32) == 0 ? 0 : i == 32 ? Integer.MAX_VALUE : i, (i & 64) == 0 ? 0 : i,
                    (i & 128) == 0 ? 0 : i == 128 ? Integer.MIN_VALUE : i - 200));
        }
        List<String> names = columns.stream().map(ColumnDefinition::getName).toList();
        List<ForeignKeyDefinition> keys = new ArrayList<>();
        for (Action onDelete : Action.values()) {
            for (Action onUpdate : Action.values()) {
                List<String> own = names.subList(keys.size(), 299 - keys.size());
                keys.add(new ForeignKeyDefinition(keys.size() % 2 == 0 ? null : "\uC678\uB798\uD0A4_" + keys.size(), own, "\uBD80\uBAA8",
                        keys.size() % 3 == 0 ? List.of() : own.stream().map(name -> name + "\uB098").toList(),
                        onDelete, onUpdate));
            }
        }
        String longCheck = "a in (" + "'\uD55C', ".repeat(30_000) + "'z')";
        catalog.registerTable(new TableMetadata("\uD14C\uC774\uBE14", columns, List.of(names.get(299), names.get(0), names.get(128)), keys,
                List.of(new IndexDefinition("ix_\uD55C", "\uD14C\uC774\uBE14", names, false),
                        new IndexDefinition("ux", "\uD14C\uC774\uBE14", List.of(names.get(200)), true)),
                List.of(new CheckConstraint("ck", longCheck), new CheckConstraint("ck2", "")),
                IntStream.range(100, 5_000).boxed().toList(), Long.MAX_VALUE));
        catalog.registerTable(new TableMetadata("no_pages", List.of(columns.get(5)), List.of(), List.of(), List.of(), List.of(), 0L));
        catalog.createSequence("\uC2DC\uD000\uC2A4", Long.MIN_VALUE, Long.MAX_VALUE, false);
        return catalog;
    }

    private static String describe(CatalogManager catalog) {
        StringBuilder out = new StringBuilder();
        for (TableMetadata t : catalog.getAllTables()) {
            out.append(t.getTableName()).append(t.getAutoIncrementCounter()).append(t.getPrimaryKeyColumns()).append(t.getPageIds())
                    .append(t.getChecks()).append('\n');
            for (ColumnDefinition c : t.getColumns()) {
                out.append(List.of(c.getName(), c.getType(), c.isNullable(), c.isPrimaryKey(), c.isAutoIncrement(), c.isUnique(),
                        String.valueOf(c.getDefaultLiteral()), c.getLength(), c.getPrecision(), c.getScale())).append('\n');
            }
            for (ForeignKeyDefinition fk : t.getForeignKeys()) {
                out.append(List.of(String.valueOf(fk.getConstraintName()), fk.getColumnNames(), fk.getReferencedTable(),
                        fk.getReferencedColumns(), fk.getOnDelete(), fk.getOnUpdate())).append('\n');
            }
            for (IndexDefinition i : t.getIndexes()) {
                out.append(List.of(i.getName(), i.getTableName(), i.getColumns(), i.isUnique())).append('\n');
            }
        }
        for (SequenceMetadata s : catalog.getAllSequences()) {
            out.append(List.of(s.getName(), s.currentNextValue(), s.getIncrementBy())).append('\n');
        }
        return out.toString();
    }
}
