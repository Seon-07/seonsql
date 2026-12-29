package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import com.seon.seonsql.type.Varint;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogCompatibilityTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 6})
    @DisplayName("a catalog of another format is rejected with the format numbers, and its file is not changed")
    void rejectsOtherFormats(int version, @TempDir Path dir) throws IOException {
        // given
        byte[] catalog = catalogHead(0x53454F4E, version);
        Path file = dir.resolve("catalog.bin");
        Files.write(file, catalog);

        for (Executable read : List.<Executable>of(() -> new CatalogManager(file), () -> CatalogManager.requireKnownFormat(catalog),
                () -> new CatalogManager(null).restore(new CatalogManager.Snapshot(catalog, Map.of())))) {
            // when
            SeonSqlException e = assertThrows(SeonSqlException.class, read);

            // then
            assertEquals(SqlState.UNSUPPORTED_FEATURE, e.getSqlState());
            assertTrue(e.getMessage().contains("file format " + version) && e.getMessage().contains("format 4 or 5"), e.getMessage());
        }
        assertArrayEquals(catalog, Files.readAllBytes(file));
    }

    @Test
    @DisplayName("a file that is no catalog is corrupt")
    void rejectsOtherFiles() throws IOException {
        byte[] other = catalogHead(0x12345678, 5);
        SeonSqlException e = assertThrows(SeonSqlException.class,
                () -> new CatalogManager(null).restore(new CatalogManager.Snapshot(other, Map.of())));
        assertTrue(e.getMessage().contains("Corrupt catalog file"), e.getMessage());
    }

    @Test
    @DisplayName("serialization round-trips CHECK constraints")
    void roundTripsChecks() {
        CatalogManager catalog = new CatalogManager(null);
        TableMetadata meta = new TableMetadata("c", List.of(
                new ColumnDefinition("s", DataType.VARCHAR, true, false, false, false, null, 1, 0, 0)),
                List.of(), List.of(), List.of(), List.of(new CheckConstraint("ck_s", "s in ('A', 'B')")), List.of(), 0L);
        meta.addCheck(new CheckConstraint("__ck_1", "s <> 'C'"));
        catalog.registerTable(meta);

        CatalogManager copy = new CatalogManager(null);
        copy.restore(new CatalogManager.Snapshot(catalog.serializeToBytes(), Map.of()));
        assertEquals(List.of(new CheckConstraint("ck_s", "s in ('A', 'B')"), new CheckConstraint("__ck_1", "s <> 'C'")),
                copy.getTable("c").getChecks());
        assertEquals(1, copy.getTable("c").getColumn("s").getLength());
    }

    @Test
    @DisplayName("serialization round-trips foreign key ON DELETE / ON UPDATE actions")
    void roundTripsReferentialActions() {
        CatalogManager catalog = new CatalogManager(null);
        List<ForeignKeyDefinition> fks = new java.util.ArrayList<>();
        ForeignKeyDefinition.Action[] actions = ForeignKeyDefinition.Action.values();
        for (int i = 0; i < actions.length; i++) {
            fks.add(new ForeignKeyDefinition("fk_" + i, List.of("a"), "p", List.of("id"), actions[i], actions[actions.length - 1 - i]));
        }
        catalog.registerTable(new TableMetadata("f", List.of(
                new ColumnDefinition("a", DataType.INT, true, false, false, false, null, 0, 0, 0)),
                List.of(), fks, List.of(), List.of(), List.of(), 0L));

        CatalogManager copy = new CatalogManager(null);
        copy.restore(new CatalogManager.Snapshot(catalog.serializeToBytes(), Map.of()));
        List<ForeignKeyDefinition> read = copy.getTable("f").getForeignKeys();
        assertEquals(actions.length, read.size());
        for (int i = 0; i < actions.length; i++) {
            assertEquals("fk_" + i, read.get(i).getConstraintName());
            assertEquals(actions[i], read.get(i).getOnDelete());
            assertEquals(actions[actions.length - 1 - i], read.get(i).getOnUpdate());
        }
    }

    static List<List<Integer>> pageLists() {
        List<Integer> shuffled = new ArrayList<>(IntStream.range(0, 3000).boxed().toList());
        Collections.shuffle(shuffled, new Random(7));
        return List.of(List.of(), List.of(0), List.of(5), List.of(Integer.MAX_VALUE), IntStream.range(17, 10_017).boxed().toList(),
                IntStream.range(0, 5000).map(i -> i * 3 + i % 2).boxed().toList(), shuffled,
                List.of(7, 8, 9, 3, 4, 0, 100, 101, 6), List.of(Integer.MAX_VALUE, 0, Integer.MAX_VALUE - 1));
    }

    @ParameterizedTest
    @MethodSource("pageLists")
    @DisplayName("serialization keeps the page ids and their order")
    void roundTripsPageIds(List<Integer> pageIds) {
        CatalogManager copy = new CatalogManager(null);
        copy.restore(new CatalogManager.Snapshot(withPages(pageIds), Map.of()));
        assertEquals(pageIds, copy.getTable("p").getPageIds());
        assertEquals(9, copy.getTable("p").getAutoIncrementCounter());
    }

    @Test
    @DisplayName("10,000 consecutive pages take a few bytes")
    void consecutivePagesAreSmall() {
        int empty = withPages(List.of()).length;
        assertEquals(empty - 1 + 5, withPages(IntStream.range(17, 10_017).boxed().toList()).length);
    }

    @ParameterizedTest
    @CsvSource({
            "'-1'", "'1'", "'1, 0'", "'1, 0, 0'", "'1, 0, 2'", "'2, 0, 1'", "'1, -1, 1'", "'3, 4, 2, -2, 1'", "'3, 4, 2, -1, 1'",
            "'4, 1, 1, 1, 1, -3, 2'", "'2, 2147483647, 2'", "'1, 2147483648, 1'", "'1, 0, -1'", "'2147483647, 0, 1'",
            "'2147483649, 0, 2147483649'", "'9223372036854775807, 0, 9223372036854775807'", "'2, 9223372036854775807, 1, 1, 1'"
    })
    @DisplayName("page lists with a wrong count, a page out of range or a page twice are corrupt")
    void rejectsDamagedPageLists(String numbers) throws IOException {
        // given: the page list of a table without pages is one byte, followed by four empty lists
        byte[] empty = withPages(List.of());
        ByteArrayOutputStream damaged = new ByteArrayOutputStream();
        damaged.write(empty, 0, empty.length - 5);
        DataOutputStream out = new DataOutputStream(damaged);
        String[] parts = numbers.split(", ");
        for (int i = 0; i < parts.length; i++) {
            long number = Long.parseLong(parts[i]);
            // count, then pairs of a signed distance and a length
            Varint.write(out, i % 2 == 1 ? Varint.zigzag(number) : number);
        }
        out.write(empty, empty.length - 4, 4);

        // when
        SeonSqlException e = assertThrows(SeonSqlException.class,
                () -> new CatalogManager(null).restore(new CatalogManager.Snapshot(damaged.toByteArray(), Map.of())));

        // then
        assertEquals(SqlState.INTERNAL_ERROR, e.getSqlState());
    }

    @Test
    @DisplayName("a catalog cut off at any byte is an error, and one with a flipped bit is an error or readable")
    void damagedCatalogs() {
        byte[] catalog = withPages(List.of(7, 8, 9, 3, 4, 200, 201));
        for (int length = 0; length < catalog.length; length++) {
            byte[] cut = Arrays.copyOf(catalog, length);
            assertThrows(SeonSqlException.class,
                    () -> new CatalogManager(null).restore(new CatalogManager.Snapshot(cut, Map.of())), "cut at " + length);
        }
        for (int bit = 0; bit < catalog.length * 8; bit++) {
            byte[] flipped = catalog.clone();
            flipped[bit / 8] ^= (byte) (1 << (bit % 8));
            try {
                new CatalogManager(null).restore(new CatalogManager.Snapshot(flipped, Map.of()));
            } catch (SeonSqlException expected) {
                assertTrue(expected.getMessage().length() > 0);
            }
        }
    }

    private static byte[] withPages(List<Integer> pageIds) {
        CatalogManager catalog = new CatalogManager(null);
        catalog.registerTable(new TableMetadata("p", List.of(
                new ColumnDefinition("a", DataType.INT, true, false, false, false, null, 0, 0, 0)),
                List.of(), List.of(), List.of(), List.of(), pageIds, 9L));
        return catalog.serializeToBytes();
    }

    private static byte[] catalogHead(int magic, int version) {
        return ByteBuffer.allocate(20).putInt(magic).putInt(version).array();
    }
}
