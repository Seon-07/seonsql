package com.seonsql.catalog;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.type.DataType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogCompatibilityTest {

    @Test
    @DisplayName("a hand-written v1 catalog loads with no checks and VARCHAR 255 as unbounded")
    void loadsVersion1(@TempDir Path dir) throws IOException {
        byte[] v1 = catalogBytes(1);
        CatalogManager fromSnapshot = new CatalogManager(null);
        fromSnapshot.restore(new CatalogManager.Snapshot(v1, Map.of()));
        assertVersion1Table(fromSnapshot.getTable("t"));

        Path file = dir.resolve("catalog.bin");
        Files.write(file, v1);
        assertVersion1Table(new CatalogManager(file).getTable("t"));
    }

    @Test
    @DisplayName("v2 serialization round-trips CHECK constraints")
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
    @DisplayName("v2 serialization round-trips foreign key ON DELETE / ON UPDATE actions")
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

    @Test
    @DisplayName("an unknown catalog version is rejected as corrupt")
    void rejectsUnknownVersion() throws IOException {
        byte[] v3 = catalogBytes(3);
        CatalogManager catalog = new CatalogManager(null);
        SeonSqlException e = assertThrows(SeonSqlException.class, () -> catalog.restore(new CatalogManager.Snapshot(v3, Map.of())));
        assertTrue(e.getMessage().contains("Corrupt catalog file"), e.getMessage());
    }

    private static void assertVersion1Table(TableMetadata t) {
        assertTrue(t.getChecks().isEmpty());
        assertEquals(0, t.getColumn("s").getLength());
        assertEquals(10, t.getColumn("c").getLength());
        assertEquals(List.of("id"), t.getPrimaryKeyColumns());
        ForeignKeyDefinition fk = t.getForeignKeys().get(0);
        assertEquals("fk_c", fk.getConstraintName());
        assertEquals(ForeignKeyDefinition.Action.RESTRICT, fk.getOnDelete());
        assertEquals(ForeignKeyDefinition.Action.RESTRICT, fk.getOnUpdate());
    }

    /** Version-1 layout: no check section after the indexes. */
    private static byte[] catalogBytes(int version) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.writeInt(0x53454F4E);
            dos.writeInt(version);
            dos.writeInt(1);
            dos.writeUTF("t");
            dos.writeLong(0L);
            dos.writeInt(3);
            writeColumn(dos, "id", DataType.INT, false, true, 255);
            writeColumn(dos, "s", DataType.VARCHAR, true, false, 255);
            writeColumn(dos, "c", DataType.VARCHAR, true, false, 10);
            dos.writeInt(1);
            dos.writeUTF("id");
            dos.writeInt(0);
            dos.writeInt(1);
            dos.writeUTF("fk_c");
            dos.writeUTF("c");
            dos.writeUTF("t");
            dos.writeUTF("s");
            dos.writeInt(0);
            dos.writeInt(0);
        }
        return baos.toByteArray();
    }

    private static void writeColumn(DataOutputStream dos, String name, DataType type, boolean nullable, boolean pk, int length)
            throws IOException {
        dos.writeUTF(name);
        dos.writeByte(type.getCode());
        dos.writeBoolean(nullable);
        dos.writeBoolean(pk);
        dos.writeBoolean(false);
        dos.writeBoolean(pk);
        dos.writeBoolean(false);
        dos.writeInt(length);
        dos.writeInt(0);
        dos.writeInt(0);
    }
}
