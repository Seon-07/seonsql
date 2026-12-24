package com.seon.seonsql.net;

import com.seon.seonsql.support.ChildServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class RemoteProcessTest {
    @TempDir
    private Path dir;

    private static Connection connect(ChildServer server) throws SQLException {
        return DriverManager.getConnection("jdbc:seonsql:tcp://localhost:" + server.port() + "/shared", "anyone", "secret-for-tests");
    }

    @Test
    @DisplayName("Dates and times keep their wall clock between JVMs in different time zones")
    void differentTimeZones() throws Exception {
        // given
        TimeZone here = TimeZone.getDefault();
        String zone = here.getRawOffset() == TimeZone.getTimeZone("Asia/Seoul").getRawOffset() ? "America/New_York" : "Asia/Seoul";
        Timestamp timestamp = Timestamp.valueOf("2026-07-01 23:34:56.789");
        Date date = Date.valueOf("2026-07-01");

        try (ChildServer server = ChildServer.start("jdbc:seonsql:mem:shared", zone, Map.of("SEONSQL_SERVER_PASSWORD", "secret-for-tests"),
                "CREATE TABLE t (id INT, ts TIMESTAMP, dt DATE)",
                "INSERT INTO t VALUES (1, '2026-07-01 23:34:56.789', '2026-07-01')");
             Connection conn = connect(server)) {
            // when
            try (PreparedStatement insert = conn.prepareStatement("INSERT INTO t VALUES (2, ?, ?)")) {
                insert.setTimestamp(1, timestamp);
                insert.setDate(2, date);
                insert.executeUpdate();
            }

            // then
            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT ts, dt FROM t ORDER BY id")) {
                    for (int i = 0; i < 2; i++) {
                        assertTrue(rs.next());
                        assertEquals(timestamp, rs.getTimestamp(1));
                        assertEquals(date, rs.getDate(2));
                    }
                }
                // the literal is read in the zone of the server
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t "
                        + "WHERE ts = '2026-07-01 23:34:56.789' AND dt = '2026-07-01'")) {
                    rs.next();
                    assertEquals(2, rs.getInt(1));
                }
            }
        }
    }

    @Test
    @DisplayName("A server JVM that exits closes its remote sessions before the database, and no data is lost")
    void serverJvmExit() throws Exception {
        // given
        Path password = Files.writeString(dir.resolve("password"), "secret-for-tests\n");
        String url = TestDb.fileUrl(dir, "shared");
        String printed;
        ChildServer server = ChildServer.start(url, "UTC", Map.of("SEONSQL_SERVER_PASSWORD_FILE", password.toString()),
                "CREATE TABLE t (id INT)");
        try (Connection committed = connect(server); Connection open = connect(server)) {
            committed.createStatement().execute("INSERT INTO t VALUES (1)");
            open.setAutoCommit(false);
            open.createStatement().execute("INSERT INTO t VALUES (2)");

            // when
            printed = server.exit();

            // then
            assertEquals("08006", assertThrows(SQLException.class, open::commit).getSQLState());
        } finally {
            server.close();
        }
        assertFalse(printed.contains("checkpoint skipped"), printed);
        assertEquals(0, Files.size(dir.resolve("shared.wal")));
        try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT id FROM t")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1));
            assertFalse(rs.next());
        } finally {
            TestDb.closeDatabase(url);
        }
    }
}
