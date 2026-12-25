package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.CatalogManager;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.wal.WalManager;
import com.seon.seonsql.wal.WalRecordType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OldFormatTest {
    @TempDir
    private Path dir;

    private static byte[] ofVersion(byte[] catalog, int version) {
        return ByteBuffer.wrap(catalog.clone()).putInt(4, version).array();
    }

    @ParameterizedTest
    @CsvSource({
            "true, false, false", "true, true, true", "true, true, false", "false, true, true", "false, true, false"
    })
    @DisplayName("a database of an older format is rejected before recovery or a checkpoint writes to its files")
    void filesStayAsTheyAre(boolean isFileOld, boolean isLogged, boolean isCommitted) throws IOException {
        // given
        SeonDatabase db = new SeonDatabase("old", dir.resolve("db"), 64);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY, at TIMESTAMP)");
        autocommit(db, "INSERT INTO t VALUES (1, '2026-02-01 09:30:00')");
        db.close();
        Path catalogFile = dir.resolve("db.cat");
        byte[] current = Files.readAllBytes(catalogFile);
        byte[] pageInUse = Files.readAllBytes(dir.resolve("db.db"));
        try (WalManager wal = new WalManager(dir.resolve("db.wal"))) {
            if (isLogged) {
                wal.append(1L, WalRecordType.PAGE_AFTER, 0, new byte[pageInUse.length], false);
                wal.append(1L, WalRecordType.CATALOG_SNAPSHOT, -1, ofVersion(current, 2), true);
            }
            if (isCommitted) {
                wal.append(1L, WalRecordType.COMMIT, -1, null, true);
            }
        }

        for (int version : isFileOld ? new int[]{1, 2, 3} : new int[]{CatalogManager.VERSION}) {
            Files.write(catalogFile, ofVersion(current, version));
            List<byte[]> before = contents();

            // when
            SeonSqlException e = assertThrows(SeonSqlException.class, () -> new SeonDatabase("old", dir.resolve("db"), 64));

            // then
            assertEquals(SqlState.UNSUPPORTED_FEATURE, e.getSqlState());
            assertTrue(e.getMessage().contains("file format " + (isFileOld ? version : 2)), e.getMessage());
            List<byte[]> after = contents();
            for (int i = 0; i < before.size(); i++) {
                assertArrayEquals(before.get(i), after.get(i), "file " + i);
            }
        }

        // the lock is free again and the data is intact
        Files.write(catalogFile, current);
        Files.write(dir.resolve("db.wal"), new byte[0]);
        try (SeonDatabase reopened = new SeonDatabase("old", dir.resolve("db"), 64)) {
            assertEquals(List.of("1:2026-02-01 09:30:00.0"), rows(reopened, "SELECT id, at FROM t"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("a WAL of the format before keeps the database from opening, and no file is changed")
    void oldWalIsRejected(boolean hasHeader) throws IOException {
        // given
        SeonDatabase db = new SeonDatabase("old", dir.resolve("db"), 64);
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO t VALUES (1)");
        db.close();
        // format 3 had both: the released logs begin with a record, later ones with a header
        byte[] record = ByteBuffer.allocate(21).putLong(1).putLong(1).put(WalRecordType.COMMIT.getCode()).putInt(-1).array();
        CRC32 crc = new CRC32();
        crc.update(record);
        byte[] withoutHeader = ByteBuffer.allocate(4 + 21 + 8).putInt(21).put(record).putLong(crc.getValue()).array();
        if (hasHeader) {
            try (WalManager wal = new WalManager(dir.resolve("db.wal"))) {
                wal.append(1L, WalRecordType.COMMIT, -1, null, true);
            }
        }
        byte[] withHeader = Files.readAllBytes(dir.resolve("db.wal"));
        Files.write(dir.resolve("db.wal"), hasHeader ? ofVersion(withHeader, 3) : withoutHeader);
        List<byte[]> before = contents();

        // when
        SeonSqlException e = assertThrows(SeonSqlException.class, () -> new SeonDatabase("old", dir.resolve("db"), 64));

        // then
        assertEquals(SqlState.UNSUPPORTED_FEATURE, e.getSqlState());
        assertTrue(e.getMessage().contains("db.wal") && e.getMessage().contains("format 4"), e.getMessage());
        List<byte[]> after = contents();
        for (int i = 0; i < before.size(); i++) {
            assertArrayEquals(before.get(i), after.get(i), "file " + i);
        }
        Files.write(dir.resolve("db.wal"), new byte[0]);
        try (SeonDatabase reopened = new SeonDatabase("old", dir.resolve("db"), 64)) {
            assertEquals(List.of("1"), rows(reopened, "SELECT id FROM t"));
        }
    }

    private List<byte[]> contents() throws IOException {
        List<byte[]> contents = new ArrayList<>();
        for (String file : List.of("db.db", "db.wal", "db.cat")) {
            contents.add(Files.readAllBytes(dir.resolve(file)));
        }
        return contents;
    }
}
