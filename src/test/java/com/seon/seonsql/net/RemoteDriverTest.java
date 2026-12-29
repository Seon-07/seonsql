package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.jdbc.SeonDataSource;
import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Date;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLInvalidAuthorizationSpecException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class RemoteDriverTest {
    private interface MetadataCall {
        ResultSet read(DatabaseMetaData md) throws SQLException;
    }

    private String url;
    private String remoteUrl;
    private Connection embedded;
    private Connection remote;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        embedded = TestDb.connect(url + ";server=true;serverPort=0;serverPassword=secret-for-tests");
        remoteUrl = "jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + url.substring(url.lastIndexOf(':') + 1);
        remote = DriverManager.getConnection(remoteUrl, "anyone", "secret-for-tests");
    }

    @AfterEach
    void tearDown() throws SQLException {
        remote.close();
        embedded.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("a remote session has its own rows in a global temporary table, which commit and close end")
    void globalTemporaryTable() throws SQLException {
        embedded.setAutoCommit(false);
        try (Statement here = embedded.createStatement(); Statement there = remote.createStatement()) {
            there.execute("create global temporary table HT_A(id bigint not null, primary key (id)) transactional");
            remote.setAutoCommit(false);
            here.executeUpdate("insert into HT_A(id) values (1)");
            assertEquals(2, there.executeUpdate("insert into HT_A(id) values (1), (2)"));
            assertEquals(1, there.executeUpdate("update HT_A set id = 3 where id in (select a.id from HT_A a where a.id = 2)"));
            try (ResultSet rs = there.executeQuery("select max(id), count(*) from HT_A")) {
                rs.next();
                assertEquals(3, rs.getInt(1));
                assertEquals(2, rs.getInt(2));
            }
            remote.commit();
            assertEquals(1, there.executeUpdate("insert into HT_A(id) values (1)"));
            remote.close();
            assertEquals(1, here.executeUpdate("delete from HT_A"));
        }
    }

    private static void run(Connection conn, String... statements) throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String sql : statements) {
                st.execute(sql);
            }
        }
    }

    /** Column headers with their types, then every row. */
    private static List<List<Object>> dump(ResultSet rs) throws SQLException {
        try (rs) {
            ResultSetMetaData md = rs.getMetaData();
            List<List<Object>> result = new ArrayList<>();
            List<Object> header = new ArrayList<>();
            for (int c = 1; c <= md.getColumnCount(); c++) {
                header.add(md.getTableName(c) + "." + md.getColumnName(c) + " " + md.getColumnLabel(c) + " "
                        + md.getColumnTypeName(c) + " " + md.isNullable(c));
            }
            result.add(header);
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int c = 1; c <= md.getColumnCount(); c++) {
                    row.add(rs.getObject(c));
                }
                result.add(row);
            }
            return result;
        }
    }

    private static List<List<Object>> query(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            return dump(st.executeQuery(sql));
        }
    }

    private static long millisUntilRefused(SeonDataSource ds) {
        long start = System.nanoTime();
        assertEquals("08001", assertThrows(SQLException.class, ds::getConnection).getSQLState());
        return (System.nanoTime() - start) / 1_000_000;
    }

    @Test
    @DisplayName("The login timeout of a data source limits its remote logins; 0 leaves the one of DriverManager")
    void dataSourceLoginTimeout() throws Exception {
        // given
        int previous = DriverManager.getLoginTimeout();
        try (ServerSocket silent = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            SeonDataSource ds = new SeonDataSource("jdbc:seonsql:tcp://127.0.0.1:" + silent.getLocalPort() + "/any");
            ds.setPassword("secret-for-tests");

            // when
            ds.setLoginTimeout(1);
            long own = millisUntilRefused(ds);
            ds.setLoginTimeout(0);
            DriverManager.setLoginTimeout(3);
            long shared = millisUntilRefused(ds);

            // then
            assertTrue(own < 2_500, "gave up after " + own + " ms");
            assertTrue(shared > 2_500 && shared < 8_000, "gave up after " + shared + " ms");
        } finally {
            DriverManager.setLoginTimeout(previous);
        }
    }

    @Test
    @DisplayName("Every type written over the network reads back like on the embedded connection")
    void crudWithAllTypes() throws SQLException {
        // given
        run(remote, "CREATE TABLE t (i INT PRIMARY KEY, l BIGINT, d DOUBLE, n DECIMAL(20,4), b BOOLEAN, "
                + "s VARCHAR(50), ts TIMESTAMP, dt DATE)");
        Object[] values = {1, Long.MIN_VALUE, 0.1, new BigDecimal("1234567890.1234"), true, "\uD55C\uAE00 \uD83D\uDE00 'q'",
                Timestamp.valueOf("2026-07-01 12:34:56.123456789"), Date.valueOf("1969-12-31")};

        // when
        try (PreparedStatement insert = remote.prepareStatement("INSERT INTO t VALUES (?,?,?,?,?,?,?,?)")) {
            for (int i = 0; i < values.length; i++) {
                insert.setObject(i + 1, values[i]);
            }
            assertEquals(1, insert.executeUpdate());
            insert.setInt(1, 2);
            for (int i = 2; i <= values.length; i++) {
                insert.setNull(i, Types.NULL);
            }
            assertEquals(1, insert.executeUpdate());
        }
        List<List<Object>> overNetwork = query(remote, "SELECT * FROM t ORDER BY i");
        int updated;
        try (PreparedStatement update = remote.prepareStatement("UPDATE t SET s = ? WHERE s IS NULL")) {
            update.setString(1, "now set");
            updated = update.executeUpdate();
        }

        // then
        values[6] = Timestamp.valueOf("2026-07-01 12:34:56.123457");
        assertEquals(List.of(values), overNetwork.get(1));
        assertNull(overNetwork.get(2).get(4));
        assertEquals(1, updated);
        assertEquals(query(embedded, "SELECT * FROM t ORDER BY i"), query(remote, "SELECT * FROM t ORDER BY i"));
        assertEquals(query(embedded, "SELECT s, COUNT(*) AS c FROM t GROUP BY s ORDER BY c, s LIMIT 5"),
                query(remote, "SELECT s, COUNT(*) AS c FROM t GROUP BY s ORDER BY c, s LIMIT 5"));
    }

    @Test
    @DisplayName("Generated keys arrive for single inserts and for batches")
    void generatedKeys() throws SQLException {
        // given
        run(remote, "CREATE TABLE t (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, s VARCHAR(10))");
        List<Long> keys = new ArrayList<>();

        // when
        try (PreparedStatement insert = remote.prepareStatement("INSERT INTO t (s) VALUES (?)", Statement.RETURN_GENERATED_KEYS)) {
            insert.setString(1, "a");
            insert.executeUpdate();
            try (ResultSet rs = insert.getGeneratedKeys()) {
                rs.next();
                keys.add(rs.getLong(1));
            }
            for (String s : List.of("b", "c")) {
                insert.setString(1, s);
                insert.addBatch();
            }
            assertArrayEquals(new int[] {1, 1}, insert.executeBatch());
            try (ResultSet rs = insert.getGeneratedKeys()) {
                while (rs.next()) {
                    keys.add(rs.getLong(1));
                }
            }
        }

        // then
        assertEquals(List.of(1L, 2L, 3L), keys);
    }

    @Test
    @DisplayName("A failing batch reports the entries before it, like on the embedded connection")
    void batchFailure() throws SQLException {
        // given
        run(remote, "CREATE TABLE t (id INT PRIMARY KEY)");
        try (Statement st = remote.createStatement()) {
            for (int id : new int[] {1, 2, 1, 3}) {
                st.addBatch("INSERT INTO t VALUES (" + id + ")");
            }

            // when
            BatchUpdateException failure = assertThrows(BatchUpdateException.class, st::executeBatch);

            // then
            assertArrayEquals(new int[] {1, 1}, failure.getUpdateCounts());
            assertEquals("23505", failure.getSQLState());
            assertEquals(3, query(embedded, "SELECT id FROM t").size());
        }
    }

    @Test
    @DisplayName("Commit, rollback, BEGIN and the autocommit switch act on the server transaction")
    void transactions() throws SQLException {
        // given
        run(remote, "CREATE TABLE t (id INT)");

        // when
        remote.setAutoCommit(false);
        run(remote, "INSERT INTO t VALUES (1)");
        remote.rollback();
        run(remote, "INSERT INTO t VALUES (2)");
        remote.commit();
        run(remote, "INSERT INTO t VALUES (3)");
        remote.setAutoCommit(true);
        run(remote, "BEGIN", "INSERT INTO t VALUES (4)", "ROLLBACK", "INSERT INTO t VALUES (5)");

        // then
        assertTrue(remote.getAutoCommit());
        assertEquals(List.of(List.of(2), List.of(3), List.of(5)),
                query(embedded, "SELECT id FROM t ORDER BY id").subList(1, 4));
    }

    @Test
    @DisplayName("A failed statement has the same class, SQLState and message as on the embedded connection")
    void sameExceptionsAsEmbedded() throws SQLException {
        // given
        run(embedded, "CREATE TABLE p (id INT PRIMARY KEY, s VARCHAR(3) NOT NULL, CHECK (id < 100))",
                "CREATE TABLE c (pid INT REFERENCES p(id))", "INSERT INTO p VALUES (1, 'a')");
        List<String> failing = List.of("SELEC 1", "SELECT * FROM missing", "SELECT nope FROM p",
                "INSERT INTO p VALUES (1, 'b')", "INSERT INTO p VALUES (2, NULL)", "INSERT INTO p VALUES (100, 'b')",
                "INSERT INTO p VALUES (2, 'long')", "INSERT INTO c VALUES (9)", "SELECT 1 / 0",
                "SELECT CAST('x' AS INT)", "ALTER TABLE p RENAME TO q", "DROP TABLE p",
                "INSERT INTO p VALUES (99999999999, 'b')");

        for (String sql : failing) {
            // when
            SQLException here = assertThrows(SQLException.class, () -> run(embedded, sql), sql);
            SQLException there = assertThrows(SQLException.class, () -> run(remote, sql), sql);

            // then
            assertEquals(here.getClass(), there.getClass(), sql);
            assertEquals(here.getSQLState(), there.getSQLState(), sql);
            assertEquals(here.getMessage(), there.getMessage(), sql);
        }
        try (Statement st = remote.createStatement()) {
            assertEquals("07000", assertThrows(SQLException.class, () -> st.executeQuery("DELETE FROM c")).getSQLState());
            assertEquals("07000", assertThrows(SQLException.class, () -> st.executeUpdate("SELECT 1")).getSQLState());
        }
        assertTrue(remote.isValid(5));
    }

    @Test
    @DisplayName("Every catalog read gives the same columns and rows as on the embedded connection")
    void metadataEqualsEmbedded() throws SQLException {
        // given
        run(embedded, "CREATE TABLE user_role (id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY, "
                        + "code VARCHAR(20) UNIQUE, amount DECIMAL(10,2) DEFAULT 1.5)",
                "CREATE TABLE member (id INT PRIMARY KEY, role_id BIGINT, ref UUID, memo CLOB, "
                        + "grade CHAR(1), kind ENUM('A','B'), "
                        + "CONSTRAINT fk_role FOREIGN KEY (role_id) REFERENCES user_role (id) ON DELETE CASCADE)",
                "CREATE INDEX ix_member_role ON member (role_id, id)");
        List<MetadataCall> calls = List.of(md -> md.getTables(null, null, null, null),
                md -> md.getTables(null, null, "user\\_%", new String[] {"TABLE"}),
                md -> md.getColumns(null, null, "%", "%"), md -> md.getPrimaryKeys(null, null, "member"),
                md -> md.getIndexInfo(null, null, "member", false, true),
                md -> md.getIndexInfo(null, null, "user_role", true, true),
                md -> md.getImportedKeys(null, null, "member"), md -> md.getExportedKeys(null, null, "user_role"),
                md -> md.getCrossReference(null, null, "user_role", null, null, "member"),
                md -> md.getBestRowIdentifier(null, null, "member", DatabaseMetaData.bestRowSession, true),
                DatabaseMetaData::getTypeInfo, DatabaseMetaData::getSchemas, DatabaseMetaData::getCatalogs,
                DatabaseMetaData::getTableTypes, md -> md.getProcedures(null, null, "%"));

        for (int i = 0; i < calls.size(); i++) {
            // when
            List<List<Object>> here = dump(calls.get(i).read(embedded.getMetaData()));
            List<List<Object>> there = dump(calls.get(i).read(remote.getMetaData()));

            // then
            assertEquals(here, there, "call " + i);
            assertFalse(there.get(0).isEmpty(), "call " + i);
        }
        assertEquals(embedded.getMetaData().getDatabaseProductName(), remote.getMetaData().getDatabaseProductName());
        assertEquals(embedded.getMetaData().usesLocalFiles(), remote.getMetaData().usesLocalFiles());
    }

    @Test
    @DisplayName("100,000 rows arrive complete and in order")
    void largeResult() throws SQLException {
        // given
        run(embedded, "CREATE TABLE t (id INT, s VARCHAR(40))");
        embedded.setAutoCommit(false);
        for (int block = 0; block < 100; block++) {
            StringBuilder sql = new StringBuilder("INSERT INTO t VALUES ");
            for (int i = block * 1_000; i < (block + 1) * 1_000; i++) {
                sql.append(i % 1_000 == 0 ? "" : ",").append("(").append(i).append(",'row-").append(i).append("')");
            }
            run(embedded, sql.toString());
        }
        embedded.commit();

        // when
        int expected = 0;
        try (Statement st = remote.createStatement(); ResultSet rs = st.executeQuery("SELECT id, s FROM t")) {
            while (rs.next()) {
                assertEquals(expected, rs.getInt(1));
                assertEquals("row-" + expected, rs.getString(2));
                expected++;
            }
        }

        // then
        assertEquals(100_000, expected);
    }

    @Test
    @DisplayName("maxRows limits the result and 0 lifts the limit again")
    void maxRows() throws SQLException {
        // given
        run(remote, "CREATE TABLE t (id INT)", "INSERT INTO t VALUES (1), (2), (3)");

        try (Statement st = remote.createStatement()) {
            // when
            st.setMaxRows(2);
            List<List<Object>> limited = dump(st.executeQuery("SELECT id FROM t ORDER BY id"));
            st.setMaxRows(0);
            List<List<Object>> all = dump(st.executeQuery("SELECT id FROM t ORDER BY id"));

            // then
            assertEquals(List.of(List.of(1), List.of(2)), limited.subList(1, limited.size()));
            assertEquals(4, all.size());
        }
    }

    @Test
    @DisplayName("A remote connection needs no license key and shows its URL without the password")
    void urlWithoutSecrets() throws SQLException {
        // when
        String shown;
        try (Connection conn = DriverManager.getConnection(remoteUrl + ";password=secret-for-tests;mode=h2")) {
            shown = conn.getMetaData().getURL();

            // then
            assertEquals("H2", conn.getMetaData().getDatabaseProductName());
            assertEquals(remoteUrl + ";mode=h2", shown);
            assertEquals(SqlState.UNSUPPORTED_FEATURE, assertThrows(SeonSqlException.class,
                    () -> conn.unwrap(SeonConnection.class).getDatabase()).getSqlState());
        }
        SeonDataSource dataSource = new SeonDataSource(remoteUrl);
        dataSource.setPassword("secret-for-tests");
        try (Connection conn = dataSource.getConnection()) {
            assertTrue(conn.isValid(5));
        }
    }

    @Test
    @DisplayName("A wrong or missing password is 28P01")
    void badPassword() {
        // when
        SQLException wrong = assertThrows(SQLInvalidAuthorizationSpecException.class,
                () -> DriverManager.getConnection(remoteUrl, "anyone", "guess"));
        SQLException missing = assertThrows(SQLInvalidAuthorizationSpecException.class,
                () -> DriverManager.getConnection(remoteUrl));

        // then
        assertEquals("28P01", wrong.getSQLState());
        assertEquals("28P01", missing.getSQLState());
        assertFalse(wrong.getMessage().contains("guess"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost:17432", "localhost:17432/", ":17432/db", "localhost:x/db", "localhost:0/db",
            "localhost:70000/db", "", "no-such-host.invalid/db"})
    @DisplayName("A malformed or unknown target is 08001")
    void badTarget(String target) {
        // when
        SQLException refused = assertThrows(SQLNonTransientConnectionException.class,
                () -> DriverManager.getConnection("jdbc:seonsql:tcp://" + target, "anyone", "secret-for-tests"));

        // then
        assertEquals("08001", refused.getSQLState());
    }

    @Test
    @DisplayName("parseUrl refuses a tcp:// URL instead of taking it for a file path")
    void parseUrlRefusesRemote() {
        // when
        SQLException refused = assertThrows(SQLNonTransientConnectionException.class,
                () -> SeonDriver.parseUrl(remoteUrl + ";password=secret-for-tests"));

        // then
        assertEquals("08001", refused.getSQLState());
        assertFalse(refused.getMessage().contains("secret"));
    }

    @Test
    @DisplayName("A request over the frame limit is 54000 and the connection goes on")
    void oversizedRequest() throws SQLException {
        // given
        String sql = "SELECT '" + "x".repeat(WireProtocol.MAX_FRAME) + "'";

        // when
        SQLException refused = assertThrows(SQLException.class, () -> run(remote, sql));

        // then
        assertEquals("54000", refused.getSQLState());
        assertEquals("HY000", assertThrows(SQLException.class, () -> run(remote, (String) null)).getSQLState());
        assertTrue(remote.isValid(5));
    }

    @Test
    @DisplayName("After the server stops, calls fail with 08006 and isValid turns false")
    void lostServer() throws SQLException {
        // given
        TestDb.closeDatabase(url);

        // when
        SQLException first = assertThrows(SQLNonTransientConnectionException.class, () -> run(remote, "SELECT 1"));
        SQLException second = assertThrows(SQLNonTransientConnectionException.class, remote::commit);

        // then
        assertEquals("08006", first.getSQLState());
        assertTrue(first.getMessage().contains("unknown"));
        assertEquals("08006", second.getSQLState());
        assertFalse(remote.isValid(1));
    }

    @Test
    @DisplayName("The network timeout ends a call that gets no answer and the connection with it")
    void networkTimeout() throws SQLException {
        // given
        run(embedded, "CREATE TABLE t (id INT)");
        embedded.setAutoCommit(false);
        run(embedded, "INSERT INTO t VALUES (1)");
        remote.setNetworkTimeout(Runnable::run, 300);

        // when
        long start = System.nanoTime();
        SQLException lost = assertThrows(SQLNonTransientConnectionException.class,
                () -> run(remote, "CREATE TABLE other (id INT)"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        // the late answer of the INSERT must not be taken for the answer of a later call
        embedded.rollback();
        SQLException later = assertThrows(SQLNonTransientConnectionException.class, () -> run(remote, "SELECT 1"));

        // then
        assertEquals("08006", lost.getSQLState());
        assertEquals("08006", later.getSQLState());
        assertTrue(elapsedMs >= 300 && elapsedMs < 5_000, "failed after " + elapsedMs + " ms");
        assertEquals(300, remote.getNetworkTimeout());
        assertFalse(remote.isValid(1));
    }

    @Test
    @DisplayName("abort ends a blocked call at once, while isValid does not wait for it")
    void abortDuringStatement() throws Exception {
        // given
        run(embedded, "CREATE TABLE t (id INT)");
        embedded.setAutoCommit(false);
        run(embedded, "INSERT INTO t VALUES (1)");
        CompletableFuture<SQLException> blocked = CompletableFuture.supplyAsync(() ->
                assertThrows(SQLException.class, () -> run(remote, "CREATE TABLE other (id INT)")));
        Thread.sleep(300);

        // when
        long start = System.nanoTime();
        boolean isValidWhileBusy = remote.isValid(0);
        remote.abort(Runnable::run);
        SQLException failure = blocked.get(5, TimeUnit.SECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then
        assertTrue(isValidWhileBusy);
        assertEquals("08006", failure.getSQLState());
        assertTrue(elapsedMs < 5_000, "ended after " + elapsedMs + " ms");
        assertTrue(remote.isClosed());
        assertEquals("08003", assertThrows(SQLException.class, remote::createStatement).getSQLState());
        embedded.rollback();
    }

    @Test
    @DisplayName("close does not wait for an answer that another thread is waiting for")
    void closeDuringStatement() throws Exception {
        // given
        run(embedded, "CREATE TABLE t (id INT)");
        embedded.setAutoCommit(false);
        run(embedded, "INSERT INTO t VALUES (1)");
        CompletableFuture<SQLException> blocked = CompletableFuture.supplyAsync(() ->
                assertThrows(SQLException.class, () -> run(remote, "CREATE TABLE other (id INT)")));
        while (Thread.getAllStackTraces().values().stream().flatMap(Arrays::stream)
                .noneMatch(frame -> "acquireWriterPermit".equals(frame.getMethodName()))) {
            Thread.sleep(10);
        }

        // when
        long start = System.nanoTime();
        remote.close();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // then
        assertTrue(elapsedMs < 3_000, "closed after " + elapsedMs + " ms");
        assertTrue(remote.isClosed());
        assertEquals("08006", blocked.get(5, TimeUnit.SECONDS).getSQLState());
        embedded.rollback();
    }

    @Test
    @DisplayName("The server stops a statement at its time limit and keeps the transaction; cancel() is not supported")
    void statementTimeout() throws SQLException {
        // given
        run(embedded, "CREATE TABLE big (v INT)", "CREATE TABLE t (id BIGINT PRIMARY KEY)");
        for (int from = 0; from < 10_000; from += 1_000) {
            run(embedded, "INSERT INTO big VALUES " + IntStream.range(from, from + 1_000)
                    .mapToObj(v -> "(" + v + ")").collect(Collectors.joining(", ")));
        }
        remote.setAutoCommit(false);
        try (Statement st = remote.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1)");
            st.setQueryTimeout(1);

            // when
            SQLException stopped = assertThrows(SQLException.class, () -> st.executeUpdate(
                    "INSERT INTO t VALUES (2), ((SELECT COUNT(*) FROM big a JOIN big b ON a.v + b.v < 0))"));
            SQLException cancel = assertThrows(SQLException.class, st::cancel);

            // then
            assertEquals("57014", stopped.getSQLState());
            assertEquals(SQLTimeoutException.class, stopped.getClass());
            assertEquals(SQLFeatureNotSupportedException.class, cancel.getClass());
            remote.commit();
            assertEquals(List.of(1L), query(embedded, "SELECT id FROM t").get(1));
            assertEquals(2, query(embedded, "SELECT id FROM t").size());
        }
    }

    @Test
    @DisplayName("A server that cannot prove the password is refused, and a weak challenge gets no proof")
    void impostorServer() throws Exception {
        for (int iterations : new int[] {ScramSha256.MIN_ITERATIONS, 1}) {
            try (ServerSocket impostor = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                // given
                CompletableFuture<Boolean> gotProof = CompletableFuture.supplyAsync(() -> {
                    try (Socket socket = impostor.accept()) {
                        WireChannel channel = new WireChannel(socket.getInputStream(), socket.getOutputStream());
                        channel.read();
                        channel.write(WireProtocol.CHALLENGE, WireProtocol.encode(out -> {
                            out.writeShort(WireProtocol.VERSION);
                            out.write(new byte[ScramSha256.SALT_BYTES]);
                            out.writeInt(iterations);
                            out.write(new byte[ScramSha256.NONCE_BYTES]);
                        }));
                        channel.flush();
                        channel.read();
                        channel.write(WireProtocol.AUTH_OK, new byte[ScramSha256.KEY_BYTES + 1]);
                        channel.flush();
                        return true;
                    } catch (IOException e) {
                        return false;
                    }
                });

                // when
                SQLException refused = assertThrows(SQLException.class, () -> DriverManager.getConnection(
                        "jdbc:seonsql:tcp://localhost:" + impostor.getLocalPort() + "/db", "anyone", "secret-for-tests"));

                // then
                assertEquals(iterations == 1 ? "08P01" : "28000", refused.getSQLState());
                assertEquals(iterations != 1, gotProof.get(5, TimeUnit.SECONDS));
            }
        }
    }
}
