package com.seon.seonsql.jdbc;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.BatchUpdateException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLDataException;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLNonTransientException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Calendar;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JdbcComplianceTest {
    private String url;
    private Connection conn;

    @BeforeEach
    void setUp() throws SQLException {
        url = TestDb.uniqueMemUrl();
        conn = TestDb.connect(url);
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(100))");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        conn.close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("J-1 DataSource 의 URL 이 없거나 다른 드라이버 URL 이면 null 대신 08001")
    void dataSourceRejectsBadUrl() {
        for (String bad : new String[]{null, "jdbc:h2:mem:x"}) {
            SQLException ex = assertThrows(SQLException.class, () -> new SeonDataSource(bad).getConnection());
            assertEquals("08001", ex.getSQLState());
            assertInstanceOf(SQLNonTransientConnectionException.class, ex);
        }
    }

    @Test
    @DisplayName("L-2 URL 의 ;key= 는 저장 URL, getURL, 예외 메시지에 남지 않는다")
    void keyOptionIsRedacted() throws SQLException {
        String secretUrl = url + ";KEY=" + TestDb.license() + ";mode=h2";
        try (Connection keyed = java.sql.DriverManager.getConnection(secretUrl, "sa", "sa")) {
            assertEquals(url + ";mode=h2", keyed.getMetaData().getURL());
            assertEquals(url + ";mode=h2", ((SeonConnection) keyed).getUrl());
        }
        SQLException bad = assertThrows(SQLException.class,
                () -> java.sql.DriverManager.getConnection("jdbc:seonsql:file:;key=SEON1.secret.value", "sa", "sa"));
        assertFalse(bad.getMessage().contains("SEON1.secret"), bad.getMessage());
        SQLException ds = assertThrows(SQLException.class,
                () -> new SeonDataSource("jdbc:h2:mem:x;key=SEON1.secret.value").getConnection());
        assertFalse(ds.getMessage().contains("SEON1.secret"), ds.getMessage());
    }

    @Test
    @DisplayName("J-2 엔진 예외는 SQLSTATE 를 유지하고 클래스별 SQLException 하위 타입이 된다")
    void exceptionSubclasses() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'a')");
            SQLException dup = assertThrows(SQLException.class, () -> st.executeUpdate("INSERT INTO t VALUES (1, 'b')"));
            assertInstanceOf(SQLIntegrityConstraintViolationException.class, dup);
            assertEquals("23505", dup.getSQLState());
            assertInstanceOf(SQLSyntaxErrorException.class, assertThrows(SQLException.class, () -> st.execute("SELEC 1")));
            assertInstanceOf(SQLDataException.class, assertThrows(SQLException.class, () -> st.executeQuery("SELECT 1 / 0 FROM t")));
            try (ResultSet rs = st.executeQuery("SELECT v FROM t")) {
                rs.next();
                SQLException notUuid = assertThrows(SQLException.class, () -> rs.getObject(1, UUID.class));
                assertEquals("HY000", notUuid.getSQLState());
            }
        }
        SQLException lockTimeout = new SeonSqlException(SqlState.LOCK_TIMEOUT).toSQLException();
        assertInstanceOf(SQLTransientException.class, lockTimeout);
        assertFalse(lockTimeout instanceof SQLTransactionRollbackException);
        assertInstanceOf(SQLTransactionRollbackException.class, SeonSqlException.toSQLException("x", "40001", null));
        assertInstanceOf(SQLTransactionRollbackException.class, SeonSqlException.toSQLException("x", "40P01", null));
        assertInstanceOf(SQLNonTransientException.class, new SeonSqlException(SqlState.DATABASE_POISONED).toSQLException());
        assertInstanceOf(SQLFeatureNotSupportedException.class, new SeonSqlException(SqlState.UNSUPPORTED_FEATURE).toSQLException());
        SQLException plain = SeonSqlException.toSQLException(new IllegalStateException("boom"));
        assertEquals(SQLException.class, plain.getClass());
        assertEquals("HY000", plain.getSQLState());
    }

    @Test
    @DisplayName("J-3 executeQuery 에 DML, executeUpdate 에 SELECT 는 실행 전에 거부한다")
    void executeMethodMustMatchStatementType() throws SQLException {
        try (Statement st = conn.createStatement()) {
            SQLException q = assertThrows(SQLException.class, () -> st.executeQuery("INSERT INTO t VALUES (1, 'a')"));
            assertEquals("07000", q.getSQLState());
            SQLException u = assertThrows(SQLException.class, () -> st.executeUpdate("SELECT id FROM t"));
            assertEquals("07000", u.getSQLState());
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                rs.next();
                assertEquals(0, rs.getInt(1));
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("DELETE FROM t WHERE id = ?")) {
            ps.setInt(1, 1);
            assertThrows(SQLException.class, ps::executeQuery);
        }
    }

    @Test
    @DisplayName("J-4 addBatch() 와 addBatch(String) 혼용은 추가 순서대로 실행된다")
    void mixedBatchRunsInOrder() throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
            ps.setInt(1, 1);
            ps.setString(2, "a");
            ps.addBatch();
            ps.addBatch("DELETE FROM t WHERE id = 1");
            ps.setString(2, "c");
            ps.addBatch();

            assertArrayEquals(new int[]{1, 1, 1}, ps.executeBatch());
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT v FROM t WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals("c", rs.getString(1));
        }
    }

    @Test
    @DisplayName("J-4 배치 실패는 성공 카운트를 담은 BatchUpdateException 이고 배치는 비워진다")
    void failedBatch() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.addBatch("INSERT INTO t VALUES (1, 'a')");
            st.addBatch("INSERT INTO t VALUES (1, 'dup')");
            st.addBatch("INSERT INTO t VALUES (2, 'b')");

            BatchUpdateException ex = assertThrows(BatchUpdateException.class, st::executeBatch);

            assertArrayEquals(new int[]{1}, ex.getUpdateCounts());
            assertEquals("23505", ex.getSQLState());
            assertEquals(0, st.executeBatch().length);
            st.addBatch("SELECT id FROM t");
            assertThrows(BatchUpdateException.class, st::executeBatch);
        }
    }

    @Test
    @DisplayName("CR5-5 isolation supports READ_COMMITTED and REPEATABLE_READ; RU is raised to RC, SERIALIZABLE and NONE are 0A000; metadata agrees")
    void isolationLevels() throws SQLException {
        DatabaseMetaData md = conn.getMetaData();
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, md.getDefaultTransactionIsolation());
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_UNCOMMITTED);
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        conn.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        assertEquals(Connection.TRANSACTION_REPEATABLE_READ, conn.getTransactionIsolation());
        conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        for (int level : new int[]{Connection.TRANSACTION_SERIALIZABLE, Connection.TRANSACTION_NONE}) {
            SQLException ex = assertThrows(SQLException.class, () -> conn.setTransactionIsolation(level));
            assertInstanceOf(SQLFeatureNotSupportedException.class, ex);
            assertEquals("0A000", ex.getSQLState());
            assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());
        }
        assertEquals("HY024", assertThrows(SQLException.class, () -> conn.setTransactionIsolation(3)).getSQLState());
        assertEquals(Connection.TRANSACTION_READ_COMMITTED, conn.getTransactionIsolation());

        for (int level : new int[]{Connection.TRANSACTION_NONE, Connection.TRANSACTION_READ_UNCOMMITTED,
                Connection.TRANSACTION_READ_COMMITTED, Connection.TRANSACTION_REPEATABLE_READ, Connection.TRANSACTION_SERIALIZABLE}) {
            boolean accepted = level == Connection.TRANSACTION_READ_UNCOMMITTED
                    || level == Connection.TRANSACTION_READ_COMMITTED
                    || level == Connection.TRANSACTION_REPEATABLE_READ;
            assertEquals(accepted, md.supportsTransactionIsolationLevel(level), "level " + level);
        }
    }

    @Test
    @DisplayName("CR5-6 a lock timeout (55P03) is a SQLTransientException and the transaction stays usable")
    void lockTimeoutKeepsTransaction() throws SQLException {
        String lockUrl = TestDb.uniqueMemUrl();
        System.setProperty("seonsql.lockTimeoutMs", "200");
        try (Connection writer = TestDb.connect(lockUrl); Connection reader = TestDb.connect(lockUrl)) {
            try (Statement st = writer.createStatement()) {
                st.execute("CREATE TABLE lk (id INT PRIMARY KEY, v VARCHAR(10))");
                st.executeUpdate("INSERT INTO lk VALUES (1, 'old')");
            }
            writer.setAutoCommit(false);
            reader.setAutoCommit(false);
            try (Statement w = writer.createStatement(); Statement r = reader.createStatement()) {
                w.executeUpdate("UPDATE lk SET v = 'new' WHERE id = 1");

                SQLException timeout = assertThrows(SQLException.class, () -> r.executeQuery("SELECT v FROM lk FOR UPDATE"));

                assertEquals("55P03", timeout.getSQLState());
                assertInstanceOf(SQLTransientException.class, timeout);
                assertFalse(timeout instanceof SQLTransactionRollbackException);
                writer.commit();
                try (ResultSet rs = r.executeQuery("SELECT v FROM lk")) {
                    assertTrue(rs.next());
                    assertEquals("new", rs.getString(1));
                }
                assertDoesNotThrow(reader::commit);
            }
        } finally {
            System.clearProperty("seonsql.lockTimeoutMs");
            TestDb.closeDatabase(lockUrl);
        }
    }

    @Test
    @DisplayName("M-7 SET, SHOW 를 executeQuery 로 보내면 빈 ResultSet 이고 DML 은 계속 07000")
    void noOpThroughExecuteQuery() throws SQLException {
        try (Statement st = conn.createStatement()) {
            for (String sql : new String[]{"SET MODE MySQL", "SHOW TABLES"}) {
                try (ResultSet rs = st.executeQuery(sql)) {
                    assertFalse(rs.next(), sql);
                }
            }
            assertEquals("07000", assertThrows(SQLException.class,
                    () -> st.executeQuery("UPDATE t SET v = 'x'")).getSQLState());
        }
    }

    @Test
    @DisplayName("M-4 abort 는 다른 스레드가 연결 락을 쥐고 있어도 즉시 반환하고 정리는 executor 에서 한다")
    void abortDoesNotBlock() throws Exception {
        Connection other = TestDb.connect(url);
        Statement st = other.createStatement();
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (other) {
                held.countDown();
                try {
                    finish.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            holder.start();
            assertTrue(held.await(5, TimeUnit.SECONDS));

            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> other.abort(executor));
            assertTrue(other.isClosed());
            assertFalse(st.isClosed());

            finish.countDown();
            holder.join(5000);
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            assertTrue(st.isClosed());
            assertEquals("08003", assertThrows(SQLException.class, other::createStatement).getSQLState());
            assertDoesNotThrow(() -> other.abort(executor));
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    @DisplayName("R-W3 isValid 음수 timeout, abort(null) 은 SQLException")
    void invalidArguments() throws SQLException {
        assertTrue(conn.isValid(0));
        assertThrows(SQLException.class, () -> conn.isValid(-1));
        assertThrows(SQLException.class, () -> conn.abort(null));
        assertFalse(conn.isClosed());
    }

    @Test
    @DisplayName("R-W1 닫힌 연결의 DatabaseMetaData 카탈로그 조회는 08003")
    void metadataOnClosedConnection() throws SQLException {
        Connection other = TestDb.connect(url);
        DatabaseMetaData md = other.getMetaData();
        try (ResultSet rs = md.getTables(null, null, "T", null)) {
            assertTrue(rs.next());
        }
        other.close();

        assertEquals("08003", assertThrows(SQLException.class, () -> md.getTables(null, null, "%", null)).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, () -> md.getColumns(null, null, "T", "%")).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, () -> md.getPrimaryKeys(null, null, "T")).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class,
                () -> md.getIndexInfo(null, null, "T", false, false)).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, () -> md.getImportedKeys(null, null, "T")).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, () -> md.getExportedKeys(null, null, "T")).getSQLState());
    }

    @Test
    @DisplayName("H-2 setObject 는 byte[], 시간, 큰 정수를 setter 와 같은 형태로 저장하고 배열(byte[] 제외)은 22018")
    void setObjectTypes() throws SQLException {
        byte[] bytes = {0, 1, 2, (byte) 0xff};
        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        Object[] values = {bytes, uuid, LocalDate.of(2026, 3, 1), LocalDateTime.of(2026, 3, 1, 12, 30, 15),
                LocalTime.of(12, 30), Time.valueOf("08:15:00"), new BigInteger("123456789012345678901234567890"),
                'x', new AtomicLong(42), new StringBuilder("sb")};
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
            for (int i = 0; i < values.length; i++) {
                ps.setInt(1, i);
                ps.setObject(2, values[i]);
                ps.executeUpdate();
            }
            ps.setInt(1, 99);
            SQLException unsupported = assertThrows(SQLException.class, () -> ps.setObject(2, new int[]{1, 2}));
            assertEquals("22018", unsupported.getSQLState());
            assertInstanceOf(SQLDataException.class, unsupported);
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
            String[] expected = {Base64.getEncoder().encodeToString(bytes), uuid.toString(), "2026-03-01",
                    "2026-03-01 12:30:15.0", "12:30:00", "08:15:00", "123456789012345678901234567890",
                    "x", "42", "sb"};
            for (String want : expected) {
                assertTrue(rs.next());
                assertEquals(want, rs.getString(1));
            }
            assertFalse(rs.next());
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT v FROM t WHERE id = 0")) {
            rs.next();
            assertArrayEquals(bytes, rs.getBytes("v"));
        }
    }

    @Test
    @DisplayName("H-1 열 이름 Calendar 오버로드도 그 시간대를 반영한다")
    void calendarOverloadsByLabel() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ts (id INT PRIMARY KEY, at TIMESTAMP, d DATE, tm VARCHAR(20))");
            st.executeUpdate("INSERT INTO ts VALUES (1, '2026-01-01 00:00:00.123', '2026-03-01', '12:30:00')");
        }
        ZoneId chatham = ZoneId.of("Pacific/Chatham");
        Calendar cal = Calendar.getInstance(TimeZone.getTimeZone(chatham));
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT at, d, tm FROM ts")) {
            rs.next();
            assertEquals(LocalDateTime.parse("2026-01-01T00:00:00.123").atZone(chatham).toInstant(),
                    rs.getTimestamp("at", cal).toInstant());
            assertEquals(rs.getTimestamp(1, cal), rs.getTimestamp("at", cal));
            assertEquals(LocalDate.of(2026, 3, 1).atStartOfDay(chatham).toInstant().toEpochMilli(),
                    rs.getDate("d", cal).getTime());
            assertEquals(LocalDate.of(1970, 1, 1).atTime(12, 30).atZone(chatham).toInstant().toEpochMilli(),
                    rs.getTime("tm", cal).getTime());
        }
    }

    @Test
    @DisplayName("J-6 autocommit 중 commit, rollback 은 예외 없이 아무것도 하지 않는다")
    void commitInAutoCommitIsNoOp() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, 'a')");
        }
        assertDoesNotThrow(() -> conn.commit());
        assertDoesNotThrow(() -> conn.rollback());
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
            rs.next();
            assertEquals(1, rs.getInt(1));
        }
    }

    @Test
    @DisplayName("J-7 Connection.close 는 Statement 와 ResultSet 을 닫고, 닫힌 객체 사용은 SQLException")
    void closeCascades() throws SQLException {
        Connection other = TestDb.connect(url);
        Statement st = other.createStatement();
        ResultSet rs = st.executeQuery("SELECT id FROM t");
        PreparedStatement ps = other.prepareStatement("SELECT id FROM t");

        other.close();

        assertTrue(st.isClosed());
        assertTrue(ps.isClosed());
        assertTrue(rs.isClosed());
        assertEquals("HY010", assertThrows(SQLException.class, rs::next).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, () -> st.executeQuery("SELECT id FROM t")).getSQLState());
        assertEquals("08003", assertThrows(SQLException.class, other::createStatement).getSQLState());
    }

    @Test
    @DisplayName("J-7 Statement.close 와 재실행은 이전 ResultSet 을 닫는다")
    void statementClosesResultSets() throws SQLException {
        Statement st = conn.createStatement();
        ResultSet first = st.executeQuery("SELECT id FROM t");
        ResultSet second = st.executeQuery("SELECT id FROM t");
        assertTrue(first.isClosed());

        st.close();

        assertTrue(second.isClosed());
        assertEquals("HY010", assertThrows(SQLException.class, () -> st.executeQuery("SELECT id FROM t")).getSQLState());
    }

    @Test
    @DisplayName("CR6-4 file DB stays open after the last connection closes (JVM lifetime), registry close checkpoints it; mem DB stays")
    void lastConnectionKeepsFileDatabaseOpen(@TempDir Path dir) throws SQLException {
        String fileUrl = TestDb.fileUrl(dir, "refcount");
        Connection a = TestDb.connect(fileUrl);
        Connection b = TestDb.connect(fileUrl);
        try (Statement st = a.createStatement()) {
            st.execute("CREATE TABLE p (id INT PRIMARY KEY)");
            st.executeUpdate("INSERT INTO p VALUES (7)");
        }
        var db = ((SeonConnection) a).getDatabase();

        a.close();
        assertFalse(db.isClosed());
        b.close();
        assertFalse(db.isClosed());
        try (Connection again = TestDb.connect(fileUrl)) {
            assertTrue(((SeonConnection) again).getDatabase() == db);
        } finally {
            TestDb.closeDatabase(fileUrl);
        }
        assertTrue(db.isClosed());

        try (Connection reopened = TestDb.connect(fileUrl);
             Statement st = reopened.createStatement();
             ResultSet rs = st.executeQuery("SELECT id FROM p")) {
            assertTrue(rs.next());
            assertEquals(7, rs.getInt(1));
        } finally {
            TestDb.closeDatabase(fileUrl);
        }

        Connection memOnly = TestDb.connect(url);
        memOnly.close();
        assertFalse(((SeonConnection) conn).getDatabase().isClosed());
    }

    @Test
    @DisplayName("J-8 / CR5-3 setBytes stores 16 bytes as UUID text like earlier versions, other lengths as Base64; getBytes reverses")
    void bytesRoundTrip() throws SQLException {
        byte[] sixteen = new byte[16];
        for (int i = 0; i < sixteen.length; i++) {
            sixteen[i] = (byte) (i * 17);
        }
        byte[] seventeen = java.util.Arrays.copyOf(sixteen, 17);
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
            ps.setInt(1, 1);
            ps.setBytes(2, sixteen);
            ps.executeUpdate();
            ps.setInt(1, 2);
            ps.setBytes(2, seventeen);
            ps.executeUpdate();
        }
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (3, 'abc')");
            try (ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
                rs.next();
                assertArrayEquals(sixteen, rs.getBytes(1));
                assertEquals("00112233-4455-6677-8899-aabbccddeeff", rs.getString(1));
                rs.next();
                assertArrayEquals(seventeen, rs.getBytes(1));
                assertEquals(Base64.getEncoder().encodeToString(seventeen), rs.getString(1));
                rs.next();
                assertArrayEquals("abc".getBytes(StandardCharsets.UTF_8), rs.getBytes(1));
            }
        }
    }

    @Test
    @DisplayName("CR5-3 stored UUID text reads back as 16 bytes and matches setBytes / setObject(byte[16]) in WHERE")
    void bytesCompatibleWithStoredUuidText() throws SQLException {
        UUID uuid = UUID.fromString("123e4567-e89b-12d3-a456-426614174000");
        byte[] raw = java.nio.ByteBuffer.allocate(16)
                .putLong(uuid.getMostSignificantBits()).putLong(uuid.getLeastSignificantBits()).array();
        try (Statement st = conn.createStatement()) {
            st.executeUpdate("INSERT INTO t VALUES (1, '123e4567-e89b-12d3-a456-426614174000')");
            st.executeUpdate("INSERT INTO t VALUES (2, '123e4567-e89b-12d3-a456-42661417400z')");
            try (ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
                rs.next();
                assertArrayEquals(raw, rs.getBytes(1));
                rs.next();
                assertArrayEquals("123e4567-e89b-12d3-a456-42661417400z".getBytes(StandardCharsets.UTF_8), rs.getBytes(1));
            }
        }
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM t WHERE v = ?")) {
            ps.setBytes(1, raw);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
                assertFalse(rs.next());
            }
            ps.setObject(1, raw);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1));
            }
        }
    }

    @Test
    @DisplayName("CR5-4 setObject stores other types by toString; only types without a text form are 22018")
    void setObjectFallsBackToText() throws Exception {
        Object custom = new Object() {
            @Override
            public String toString() {
                return "custom";
            }
        };
        Object[] values = {java.time.Year.of(2026), java.time.YearMonth.of(2026, 3),
                java.time.OffsetTime.of(12, 30, 0, 0, java.time.ZoneOffset.ofHours(9)), Duration.ofMinutes(90),
                java.net.URI.create("http://example.com/a"), custom};
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO t VALUES (?, ?)")) {
            for (int i = 0; i < values.length; i++) {
                ps.setInt(1, i);
                ps.setObject(2, values[i]);
                ps.executeUpdate();
            }
            Object[] rejected = {new int[]{1}, new String[]{"a"}, java.util.List.of(1), java.util.Map.of("k", 1),
                    new java.io.ByteArrayInputStream(new byte[1]), new java.io.StringReader("r"),
                    new javax.sql.rowset.serial.SerialBlob(new byte[1]), new javax.sql.rowset.serial.SerialClob(new char[1])};
            for (Object bad : rejected) {
                SQLException ex = assertThrows(SQLException.class, () -> ps.setObject(2, bad), bad.getClass().getName());
                assertEquals("22018", ex.getSQLState());
            }
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
            for (String want : new String[]{"2026", "2026-03", "12:30+09:00", "PT1H30M", "http://example.com/a", "custom"}) {
                assertTrue(rs.next());
                assertEquals(want, rs.getString(1));
            }
            assertFalse(rs.next());
        }
    }

    @Test
    @DisplayName("J-9 Calendar 오버로드는 그 시간대의 벽시계 값으로 저장하고 읽는다")
    void calendarOverloads() throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ts (id INT PRIMARY KEY, at TIMESTAMP, d DATE, tm VARCHAR(20))");
            st.executeUpdate("INSERT INTO ts VALUES (2, NULL, '2026-03-01','12:30:00')");
        }
        Calendar utc = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        Calendar tokyo = Calendar.getInstance(TimeZone.getTimeZone("Asia/Tokyo"));
        Instant instant = Instant.parse("2026-01-01T00:00:00.123Z");
        try (PreparedStatement ps = conn.prepareStatement("INSERT INTO ts (id, at) VALUES (1, ?)")) {
            ps.setTimestamp(1, Timestamp.from(instant), utc);
            ps.executeUpdate();
        }
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT at, d, tm FROM ts ORDER BY id")) {
            rs.next();
            assertEquals(LocalDateTime.parse("2026-01-01T00:00:00.123"), rs.getTimestamp(1).toLocalDateTime());
            assertEquals(instant, rs.getTimestamp(1, utc).toInstant());
            assertEquals(instant.minusSeconds(9 * 3600), rs.getTimestamp(1, tokyo).toInstant());
            rs.next();
            assertEquals(Instant.parse("2026-03-01T00:00:00Z").toEpochMilli(), rs.getDate(2, utc).getTime());
            Time time = rs.getTime(3, utc);
            assertEquals(Instant.parse("1970-01-01T12:30:00Z").toEpochMilli(), time.getTime());
        }
    }
}
