package com.seon.seonsql.catalog;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.DataType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogCompatibilityTest {

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    @DisplayName("a catalog of another format is rejected with both format numbers, and its file is not changed")
    void rejectsOtherFormats(int version, @TempDir Path dir) throws IOException {
        // given
        byte[] catalog = catalogHead(0x53454F4E, version);
        Path file = dir.resolve("catalog.bin");
        Files.write(file, catalog);

        for (Executable read : List.<Executable>of(() -> new CatalogManager(file), () -> CatalogManager.requireCurrentFormat(catalog),
                () -> new CatalogManager(null).restore(new CatalogManager.Snapshot(catalog, Map.of())))) {
            // when
            SeonSqlException e = assertThrows(SeonSqlException.class, read);

            // then
            assertEquals(SqlState.UNSUPPORTED_FEATURE, e.getSqlState());
            assertTrue(e.getMessage().contains("file format " + version) && e.getMessage().contains("format 3"), e.getMessage());
        }
        assertArrayEquals(catalog, Files.readAllBytes(file));
    }

    @Test
    @DisplayName("a file that is no catalog is corrupt")
    void rejectsOtherFiles() throws IOException {
        byte[] other = catalogHead(0x12345678, 3);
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
            fks.add(new ForeignKeyDefinition("fk_" + i, "a", "p", "id", actions[i], actions[actions.length - 1 - i]));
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

    private static byte[] catalogHead(int magic, int version) {
        return ByteBuffer.allocate(20).putInt(magic).putInt(version).array();
    }
}
