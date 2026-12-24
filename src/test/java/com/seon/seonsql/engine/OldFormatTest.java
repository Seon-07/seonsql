package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.wal.WalManager;
import com.seon.seonsql.wal.WalRecordType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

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

        for (int version : isFileOld ? new int[]{1, 2} : new int[]{3}) {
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

    private List<byte[]> contents() throws IOException {
        List<byte[]> contents = new ArrayList<>();
        for (String file : List.of("db.db", "db.wal", "db.cat")) {
            contents.add(Files.readAllBytes(dir.resolve(file)));
        }
        return contents;
    }
}
