package com.seon.seonsql.console;

import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class SeonConsoleTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    @DisplayName("Console starts on console=true, serves HTML and REST APIs, and stops when the DB closes")
    void lifecycleAndApi(@TempDir Path dir) throws Exception {
        String baseUrl = TestDb.fileUrl(dir, "app");
        String connectUrl = baseUrl + ";console=true;consolePort=0";

        try (Connection conn = TestDb.connect(connectUrl); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE users (id BIGINT PRIMARY KEY, name VARCHAR(50) NOT NULL)");
            st.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, amount INT NOT NULL, "
                    + "FOREIGN KEY (user_id) REFERENCES users (id))");
            st.execute("CREATE INDEX idx_orders_user ON orders (user_id)");
            st.execute("INSERT INTO users VALUES (1, 'Alice'), (2, 'Bob')");
            st.execute("INSERT INTO orders VALUES (10, 1, 5000), (11, 1, 8000), (12, 2, 3000)");

            int port = SeonConsole.port();
            assertTrue(port > 0);
            String origin = SeonConsole.url();

            // 1. HTML root
            HttpResponse<String> html = HTTP.send(HttpRequest.newBuilder(URI.create(origin + "/")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, html.statusCode());
            assertTrue(html.body().contains("SeonSQL Console"));

            // 2. /api/info
            HttpResponse<String> infoRes = HTTP.send(HttpRequest.newBuilder(URI.create(origin + "/api/info")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, infoRes.statusCode());
            Map<String, Object> info = ConsoleJson.parseObject(infoRes.body());
            assertEquals(Boolean.FALSE, info.get("authRequired"));
            assertEquals(Boolean.TRUE, info.get("authenticated"));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> dbs = (List<Map<String, Object>>) info.get("databases");
            assertEquals(1, dbs.size());
            assertEquals("app", dbs.get(0).get("name"));

            // 3. /api/db/app/schema
            HttpResponse<String> schemaRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/schema")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, schemaRes.statusCode());
            Map<String, Object> schema = ConsoleJson.parseObject(schemaRes.body());
            assertEquals(5L, schema.get("totalRows"));

            // 4. POST without CSRF header rejected with 403
            HttpResponse<String> noCsrf = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/query"))
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"sql\":\"SELECT 1\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, noCsrf.statusCode());

            // 5. Multi-statement SQL execution with semicolon inside string literal & comments
            String multiSql = "-- comment; ignored\nSELECT id, name FROM users WHERE id = 1; "
                    + "INSERT INTO users VALUES (3, 'Semi;Colon'); "
                    + "SELECT COUNT(*) AS cnt FROM users";
            HttpResponse<String> queryRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/query"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString(ConsoleJson.stringify(Map.of("sql", multiSql))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, queryRes.statusCode());
            Map<String, Object> qJson = ConsoleJson.parseObject(queryRes.body());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> results = (List<Map<String, Object>>) qJson.get("results");
            assertEquals(3, results.size());
            assertEquals(Boolean.TRUE, results.get(0).get("ok"));
            assertTrue(((Number) results.get(0).get("indexHitsDelta")).longValue() >= 1);
            assertEquals(1L, results.get(1).get("affectedRows"));
            assertEquals(Boolean.TRUE, results.get(2).get("ok"));

            // 6. Table browse (filter + sort) & DDL
            HttpResponse<String> rowsRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/table/orders/rows?limit=2&offset=0&orderBy=amount&dir=DESC"))
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, rowsRes.statusCode());
            Map<String, Object> rowsJson = ConsoleJson.parseObject(rowsRes.body());
            assertEquals(3L, rowsJson.get("totalCount"));
            @SuppressWarnings("unchecked")
            List<List<Object>> rows = (List<List<Object>>) rowsJson.get("rows");
            assertEquals(2, rows.size());
            assertEquals(8000L, rows.get(0).get(2));

            HttpResponse<String> ddlRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/table/orders/ddl")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ddlRes.statusCode());
            String ddl = (String) ConsoleJson.parseObject(ddlRes.body()).get("ddl");
            assertTrue(ddl.contains("CREATE TABLE orders"));
            assertTrue(ddl.contains("FOREIGN KEY (user_id) REFERENCES users (id)"));
            assertTrue(ddl.contains("CREATE INDEX idx_orders_user ON orders (user_id)"));

            // 7. Checkpoint
            HttpResponse<String> ckptRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/app/checkpoint"))
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ckptRes.statusCode());
            assertEquals(Boolean.TRUE, ConsoleJson.parseObject(ckptRes.body()).get("ok"));
        } finally {
            TestDb.closeDatabase(baseUrl);
        }

        assertEquals(-1, SeonConsole.port());
    }

    @Test
    @DisplayName("Optional consolePassword enforces cookie login and SeonDriver.redactUrl hides it")
    void passwordAuthenticationAndRedaction() throws Exception {
        String baseUrl = TestDb.uniqueMemUrl();
        String connectUrl = baseUrl + ";console=true;consolePort=0;consolePassword=my-console-pass";
        assertFalse(SeonDriver.redactUrl(connectUrl).contains("my-console-pass"));

        try (Connection ignored = TestDb.connect(connectUrl)) {
            String origin = SeonConsole.url();
            // Protected endpoint returns 401 before login
            HttpResponse<String> unauth = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/test/schema")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            // Wrong password returns 401
            HttpResponse<String> badLogin = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/login"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"wrong\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(401, badLogin.statusCode());

            // Correct password returns session cookie
            HttpResponse<String> okLogin = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/login"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"password\":\"my-console-pass\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okLogin.statusCode());
            String cookie = okLogin.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];

            // Authenticated /api/info returns databases
            HttpResponse<String> infoRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/info"))
                            .header("Cookie", cookie)
                            .GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, infoRes.statusCode());
            assertEquals(Boolean.TRUE, ConsoleJson.parseObject(infoRes.body()).get("authenticated"));
        } finally {
            TestDb.closeDatabase(baseUrl);
        }
        assertEquals(-1, SeonConsole.port());
    }

    @Test
    @DisplayName("EXPLAIN visualizes index scan, ordered limit, full scan with index hint, and safe ANALYZE")
    void explainPlanAndAnalyze(@TempDir Path dir) throws Exception {
        String baseUrl = TestDb.fileUrl(dir, "exp");
        String connectUrl = baseUrl + ";console=true;consolePort=0";

        try (Connection conn = TestDb.connect(connectUrl); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY, user_id BIGINT NOT NULL, amount INT NOT NULL, note VARCHAR(100))");
            st.execute("CREATE INDEX idx_orders_user ON orders (user_id)");
            st.execute("INSERT INTO orders VALUES (1, 10, 5000, 'a'), (2, 10, 8000, 'b'), (3, 20, 3000, 'c')");
            String origin = SeonConsole.url();

            // 1. Indexed lookup + partial decode + analyze
            HttpResponse<String> idxRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/exp/explain"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString(ConsoleJson.stringify(Map.of(
                                    "sql", "SELECT id, amount FROM orders WHERE user_id = 10",
                                    "analyze", true))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, idxRes.statusCode());
            Map<String, Object> idxPlan = ConsoleJson.parseObject(idxRes.body());
            assertEquals("INDEX_SCAN", idxPlan.get("accessType"));
            assertEquals("idx_orders_user", idxPlan.get("indexName"));
            assertEquals(Boolean.TRUE, idxPlan.get("partialColumnDecode"));
            @SuppressWarnings("unchecked")
            Map<String, Object> analyze = (Map<String, Object>) idxPlan.get("analyze");
            assertEquals(Boolean.FALSE, analyze.get("skipped"));
            assertEquals(2L, analyze.get("actualRows"));
            assertTrue(((Number) analyze.get("indexHitsDelta")).longValue() >= 1);

            // 2. ORDER BY + LIMIT early stop
            HttpResponse<String> ordRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/exp/explain"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString(ConsoleJson.stringify(Map.of(
                                    "sql", "SELECT * FROM orders ORDER BY id DESC LIMIT 2",
                                    "analyze", false))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, ordRes.statusCode());
            assertEquals("INDEX_ORDERED_LIMIT", ConsoleJson.parseObject(ordRes.body()).get("accessType"));

            // 3. Full scan + PageBounds + index recommendation hint
            HttpResponse<String> fullRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/exp/explain"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString(ConsoleJson.stringify(Map.of(
                                    "sql", "SELECT * FROM orders WHERE amount >= 5000",
                                    "analyze", false))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, fullRes.statusCode());
            Map<String, Object> fullPlan = ConsoleJson.parseObject(fullRes.body());
            assertEquals("FULL_TABLE_SCAN", fullPlan.get("accessType"));
            assertEquals(Boolean.TRUE, fullPlan.get("pageBoundsEligible"));
            @SuppressWarnings("unchecked")
            List<String> hints = (List<String>) fullPlan.get("hints");
            assertFalse(hints.isEmpty());
            assertTrue(hints.get(0).contains("CREATE INDEX"));

            // 4. DML analyze is safely skipped without mutating data
            HttpResponse<String> dmlRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/exp/explain"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString(ConsoleJson.stringify(Map.of(
                                    "sql", "UPDATE orders SET amount = 99999 WHERE id = 1",
                                    "analyze", true))))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, dmlRes.statusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> dmlAnalyze = (Map<String, Object>) ConsoleJson.parseObject(dmlRes.body()).get("analyze");
            assertEquals(Boolean.TRUE, dmlAnalyze.get("skipped"));
            try (var rs = st.executeQuery("SELECT amount FROM orders WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(5000, rs.getInt(1));
            }
        } finally {
            TestDb.closeDatabase(baseUrl);
        }
    }

    @Test
    @DisplayName("Live monitor reports active transactions, held row locks, and MVCC versioned pages")
    void liveMonitorTracksActiveTransactionsAndRowLocks(@TempDir Path dir) throws Exception {
        String baseUrl = TestDb.fileUrl(dir, "mon");
        String connectUrl = baseUrl + ";console=true;consolePort=0";

        try (Connection setup = TestDb.connect(connectUrl); Statement st = setup.createStatement()) {
            st.execute("CREATE TABLE accounts (id BIGINT PRIMARY KEY, balance INT NOT NULL)");
            st.execute("INSERT INTO accounts VALUES (1, 1000), (2, 2000)");
            String origin = SeonConsole.url();

            try (Connection txConn = TestDb.connect(baseUrl)) {
                txConn.setAutoCommit(false);
                try (Statement txSt = txConn.createStatement()) {
                    txSt.executeUpdate("UPDATE accounts SET balance = 1500 WHERE id = 1");
                }

                HttpResponse<String> activeRes = HTTP.send(
                        HttpRequest.newBuilder(URI.create(origin + "/api/db/mon/monitor")).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, activeRes.statusCode());
                Map<String, Object> active = ConsoleJson.parseObject(activeRes.body());
                @SuppressWarnings("unchecked")
                Map<String, Object> tx = (Map<String, Object>) active.get("transactions");
                @SuppressWarnings("unchecked")
                Map<String, Object> locks = (Map<String, Object>) active.get("locks");
                @SuppressWarnings("unchecked")
                Map<String, Object> mvcc = (Map<String, Object>) active.get("mvcc");
                assertTrue(((Number) tx.get("activeCount")).intValue() >= 1);
                assertTrue(((Number) locks.get("trackedRowLockCount")).intValue() >= 1);
                assertTrue(((Number) mvcc.get("versionedPageCount")).intValue() >= 1);

                txConn.commit();
            }

            HttpResponse<String> idleRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(origin + "/api/db/mon/monitor")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, idleRes.statusCode());
            Map<String, Object> idle = ConsoleJson.parseObject(idleRes.body());
            @SuppressWarnings("unchecked")
            Map<String, Object> txIdle = (Map<String, Object>) idle.get("transactions");
            @SuppressWarnings("unchecked")
            Map<String, Object> locksIdle = (Map<String, Object>) idle.get("locks");
            assertEquals(0L, txIdle.get("activeCount"));
            assertEquals(0L, locksIdle.get("trackedRowLockCount"));
        } finally {
            TestDb.closeDatabase(baseUrl);
        }
    }

    @Test
    @DisplayName("Snapshots create, list, restore, and delete cleanly on both file and in-memory DBs")
    void snapshotCreateRestoreAndDeleteFileAndMemory(@TempDir Path dir) throws Exception {
        verifySnapshotLifecycle(TestDb.fileUrl(dir, "snapdb"), "snapdb", "file");
        String memUrl = TestDb.uniqueMemUrl();
        verifySnapshotLifecycle(memUrl, "memsnap", "memory");
    }

    private void verifySnapshotLifecycle(String baseUrl, String consoleName, String expectedMode) throws Exception {
        String connectUrl = baseUrl + ";console=true;consolePort=0;consoleName=" + consoleName;
        try (Connection conn = TestDb.connect(connectUrl); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE items (id BIGINT PRIMARY KEY, title VARCHAR(50))");
            st.execute("INSERT INTO items VALUES (1, 'Alpha'), (2, 'Beta')");
            String origin = SeonConsole.url();
            String prefix = origin + "/api/db/" + consoleName;

            // Create snapshot
            HttpResponse<String> createRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots"))
                            .header("Content-Type", "application/json")
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"before-test\"}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, createRes.statusCode());
            @SuppressWarnings("unchecked")
            Map<String, Object> created = (Map<String, Object>) ConsoleJson.parseObject(createRes.body()).get("snapshot");
            assertEquals("before-test", created.get("name"));
            assertEquals(expectedMode, created.get("mode"));

            // List snapshots
            HttpResponse<String> listRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, listRes.statusCode());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> snaps = (List<Map<String, Object>>) ConsoleJson.parseObject(listRes.body()).get("snapshots");
            assertEquals(1, snaps.size());

            // Mutate database heavily (delete + insert + extra table)
            st.execute("DELETE FROM items WHERE id = 1");
            st.execute("INSERT INTO items VALUES (3, 'Gamma')");
            st.execute("CREATE TABLE extra_temp (id INT PRIMARY KEY)");
            try (var rs = st.executeQuery("SELECT COUNT(*) FROM items")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1));
            }

            // Restore snapshot
            HttpResponse<String> restoreRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots/before-test/restore"))
                            .header("X-SeonSQL-Console", "1")
                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, restoreRes.statusCode());
            assertEquals(Boolean.TRUE, ConsoleJson.parseObject(restoreRes.body()).get("ok"));

            // Verify original data restored and extra table gone
            try (var rs = st.executeQuery("SELECT id, title FROM items ORDER BY id")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
                assertEquals("Alpha", rs.getString(2));
                assertTrue(rs.next());
                assertEquals(2L, rs.getLong(1));
                assertEquals("Beta", rs.getString(2));
                assertFalse(rs.next());
            }
            HttpResponse<String> schemaAfter = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/schema")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertFalse(schemaAfter.body().contains("extra_temp"));

            // DELETE without CSRF rejected with 403
            HttpResponse<String> noCsrfDel = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots/before-test")).DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(403, noCsrfDel.statusCode());

            // Delete snapshot
            HttpResponse<String> delRes = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots/before-test"))
                            .header("X-SeonSQL-Console", "1")
                            .DELETE().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, delRes.statusCode());

            HttpResponse<String> listEmpty = HTTP.send(
                    HttpRequest.newBuilder(URI.create(prefix + "/snapshots")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> afterDel = (List<Map<String, Object>>) ConsoleJson.parseObject(listEmpty.body()).get("snapshots");
            assertTrue(afterDel.isEmpty());
        } finally {
            TestDb.closeDatabase(baseUrl);
        }
    }
}
