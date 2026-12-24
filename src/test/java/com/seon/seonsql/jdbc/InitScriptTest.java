package com.seon.seonsql.jdbc;

import com.seon.seonsql.engine.DatabaseRegistry;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.LockManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InitScriptTest {
    private static final String HISTORY = "SEONSQL_INIT_HISTORY";
    private static final String V1 = """
            CREATE TABLE member (id BIGINT PRIMARY KEY, name VARCHAR(50) NOT NULL);
            INSERT INTO member (id, name) VALUES (1, 'seon');
            """;

    @TempDir
    Path dir;

    private final List<String> openedUrls = new ArrayList<>();

    @AfterEach
    void tearDown() throws SQLException {
        for (String url : openedUrls) {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("첫 연결에서 classpath 스크립트를 실행하고 기록 테이블에 checksum 1행을 남긴다")
    void installsOnFirstConnection() throws SQLException {
        try (Connection conn = connect(TestDb.uniqueMemUrl() + ";init=classpath:init/v1.sql");
             Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertEquals(0, count(st, "SELECT COUNT(*) FROM note"));
            assertSqlState("42P07", () -> st.execute("CREATE INDEX idx_note_member ON note (member_id)"));
            try (ResultSet rs = st.executeQuery("SELECT checksum, script, installed_at FROM " + HISTORY)) {
                assertTrue(rs.next());
                assertTrue(rs.getString(1).matches("[0-9a-f]{64}"));
                assertEquals("classpath:init/v1.sql", rs.getString(2));
                assertNotNull(rs.getTimestamp(3));
                assertFalse(rs.next());
            }
        }
    }

    @Test
    @DisplayName("같은 DB 에 다시 연결하면 스크립트를 다시 실행하지 않는다")
    void reconnectDoesNotRerun() throws SQLException {
        String url = TestDb.uniqueMemUrl() + ";init=classpath:init/v1.sql";
        connect(url).close();

        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertEquals(1, count(st, "SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("동시에 들어온 첫 연결들도 스크립트를 한 번만 실행한다")
    void concurrentFirstConnectionsRunOnce() throws Exception {
        String url = TestDb.uniqueMemUrl() + ";init=classpath:init/v1.sql";
        openedUrls.add(url);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    TestDb.connect(url).close();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertEquals(1, count(st, "SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("스크립트가 바뀌면 다시 열 때 55000 으로 연결을 거부하고, 원래 스크립트로 되돌리면 열린다")
    void changedScriptIsRejected() throws Exception {
        Path script = write("V1_init.sql", V1);
        String url = TestDb.fileUrl(dir, "app") + ";init=file:" + script;
        connect(url).close();
        TestDb.closeDatabase(url);
        String changed = V1 + "CREATE TABLE extra (id INT);\n";
        Files.writeString(script, changed);

        SQLException e = assertSqlState("55000", () -> connect(url));

        assertTrue(e.getMessage().contains(sha256(V1).substring(0, 12)), e.getMessage());
        assertTrue(e.getMessage().contains(sha256(changed).substring(0, 12)), e.getMessage());
        Files.writeString(script, V1);
        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM extra"));
        }
    }

    @Test
    @DisplayName("중간 문장이 실패하면 전부 롤백되고, 고친 스크립트로 다음 연결에서 다시 설치된다")
    void failedStatementRollsBackEverything() throws Exception {
        Path script = write("V1_init.sql", """
                CREATE TABLE member (id BIGINT PRIMARY KEY, name VARCHAR(50) NOT NULL);
                INSERT INTO member (id, name) VALUES (1, 'seon');
                INSERT INTO missing_table (id) VALUES (1);
                """);
        String plainUrl = TestDb.fileUrl(dir, "app");
        String url = plainUrl + ";init=file:" + script;

        SQLException e = assertSqlState("42P01", () -> connect(url));

        assertTrue(e.getMessage().contains("statement 3"), e.getMessage());
        TestDb.closeDatabase(plainUrl);
        try (Connection conn = connect(plainUrl); Statement st = conn.createStatement()) {
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM member"));
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM " + HISTORY));
        }
        Files.writeString(script, V1);
        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertEquals(1, count(st, "SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("init 없이 만든 테이블이 있으면 55000 으로 거부하고 기존 스키마는 건드리지 않는다")
    void existingSchemaWithoutHistoryIsRejected() throws SQLException {
        String plainUrl = TestDb.uniqueMemUrl();
        try (Connection conn = connect(plainUrl); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE legacy (id INT PRIMARY KEY)");
        }

        SQLException e = assertSqlState("55000", () -> connect(plainUrl + ";init=classpath:init/v1.sql"));

        assertTrue(e.getMessage().contains("created without init"), e.getMessage());
        try (Connection conn = connect(plainUrl); Statement st = conn.createStatement()) {
            assertEquals(0, count(st, "SELECT COUNT(*) FROM legacy"));
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM member"));
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("문자열과 -- 주석 안의 세미콜론은 문장을 나누지 않고, 빈 조각은 건너뛴다")
    void semicolonsInsideStringsAndComments() throws Exception {
        Path script = write("split.sql", """
                -- leading comment; with a semicolon
                CREATE TABLE t (id INT PRIMARY KEY, v VARCHAR(50));;
                INSERT INTO t (id, v) VALUES (1, 'a;b'); -- tail; comment
                INSERT INTO t (id, v) VALUES (2, 'it''s; -- fine')
                ;
                INSERT INTO t (id, v) VALUES (3, '/* not a comment */'); -- nor this /*
                -- only a comment;
                """);

        try (Connection conn = connect(TestDb.uniqueMemUrl() + ";init=file:" + script);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT v FROM t ORDER BY id")) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(1));
            }
            assertEquals(List.of("a;b", "it's; -- fine", "/* not a comment */"), values);
        }
    }

    @Test
    @DisplayName("문자열과 -- 주석 밖의 /* 는 줄 번호와 함께 42000 으로 거부하고 아무것도 실행하지 않는다")
    void blockCommentIsRejected() throws Exception {
        Path script = write("block.sql", """
                CREATE TABLE a (id INT);
                INSERT INTO a (id) VALUES (1);
                INSERT INTO a (id) VALUES (2); /* TODO;
                CREATE TABLE b (id INT);
                """);
        String plainUrl = TestDb.fileUrl(dir, "app");

        SQLException e = assertSqlState("42000", () -> connect(plainUrl + ";init=file:" + script));

        assertTrue(e.getMessage().contains("line 3"), e.getMessage());
        try (Connection conn = connect(plainUrl); Statement st = conn.createStatement()) {
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM a"));
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("같은 위치로 검사를 마친 DB 는 다시 연결할 때 스크립트 파일을 다시 읽지 않는다")
    void sameLocationIsNotReread() throws Exception {
        Path script = write("V1_init.sql", V1);
        String url = TestDb.uniqueMemUrl() + ";init=file:" + script;
        connect(url).close();
        Files.delete(script);

        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
        }
    }

    @Test
    @DisplayName("검사를 마친 DB 라도 다른 위치의 init 으로 연결하면 다시 검사해 내용이 다르면 55000 이다")
    void differentLocationIsCheckedAgain() throws Exception {
        String memUrl = TestDb.uniqueMemUrl();
        connect(memUrl + ";init=classpath:init/v1.sql").close();
        Path other = write("other.sql", V1);
        Path copy = write("copy.sql", classpathV1());

        assertSqlState("55000", () -> connect(memUrl + ";init=file:" + other));

        connect(memUrl + ";init=file:" + copy).close();
        try (Connection conn = connect(memUrl); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("init 이 쓰기 락을 기다리는 동안에도 같은 DB 에 대한 init 없는 연결은 막히지 않는다")
    void initWaitingForWriterDoesNotBlockOtherConnections() throws Exception {
        String plainUrl = TestDb.uniqueMemUrl();
        try (Connection writer = connect(plainUrl); Statement st = writer.createStatement()) {
            st.execute("CREATE TABLE tmp (id INT)");
            writer.setAutoCommit(false);
            st.execute("DROP TABLE tmp");
            FutureTask<Void> init = startBlocked(() -> connectAndClose(plainUrl + ";init=classpath:init/v1.sql"),
                    LockManager.class, "acquire");

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> TestDb.connect(plainUrl).close());

            writer.rollback();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> init.get(30, TimeUnit.SECONDS));
            SQLException cause = assertInstanceOf(SQLException.class, failure.getCause());
            assertTrue(Set.of("55000", "55P03").contains(cause.getSQLState()), cause.getMessage());
        }
    }

    @Test
    @DisplayName("쓰기 트랜잭션을 연 쪽이 init 연결을 또 열어도 멈추지 않고 lock timeout 안에 양쪽 모두 55P03 으로 풀린다")
    void initConnectionsBlockedByOpenWriterTimeOut() throws Exception {
        String plainUrl = TestDb.uniqueMemUrl();
        String initUrl = plainUrl + ";init=classpath:init/v1.sql";
        System.setProperty("seonsql.lockTimeoutMs", "1500");
        try (Connection writer = connect(plainUrl); Statement st = writer.createStatement()) {
            st.execute("CREATE TABLE tmp (id INT)");
            writer.setAutoCommit(false);
            st.execute("DROP TABLE tmp");
            FutureTask<Void> first = startBlocked(() -> connectAndClose(initUrl), LockManager.class, "acquire");

            SQLException second = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(SQLException.class, () -> TestDb.connect(initUrl)));

            assertEquals("55P03", second.getSQLState(), second.getMessage());
            ExecutionException failure = assertThrows(ExecutionException.class, () -> first.get(10, TimeUnit.SECONDS));
            assertEquals("55P03", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
        } finally {
            System.clearProperty("seonsql.lockTimeoutMs");
        }
    }

    @Test
    @DisplayName("다른 위치의 init 검사가 락을 기다리는 동안에도 이미 통과한 위치의 연결은 기다리지 않는다")
    void passedLocationDoesNotWaitForAnotherCheck() throws Exception {
        String plainUrl = TestDb.uniqueMemUrl();
        String passedUrl = plainUrl + ";init=classpath:init/v1.sql";
        connect(passedUrl).close();
        Path copy = write("copy.sql", classpathV1());
        try (Connection writer = connect(plainUrl); Statement st = writer.createStatement()) {
            writer.setAutoCommit(false);
            st.execute("ALTER TABLE " + HISTORY + " ADD COLUMN tmp_lock INT");
            FutureTask<Void> other = startBlocked(() -> connectAndClose(plainUrl + ";init=file:" + copy),
                    LockManager.class, "acquire");

            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> TestDb.connect(passedUrl).close());

            writer.rollback();
            other.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("진행 중인 init 이 있으면 closeAndRemove 는 그 init 이 끝난 뒤에 DB 를 닫는다")
    void closeWaitsForRunningInit() throws Exception {
        String plainUrl = TestDb.uniqueMemUrl();
        try (Connection writer = connect(plainUrl); Statement st = writer.createStatement()) {
            st.execute("CREATE TABLE tmp (id INT)");
            writer.setAutoCommit(false);
            st.execute("DROP TABLE tmp");
            FutureTask<Void> init = startBlocked(() -> connectAndClose(plainUrl + ";init=classpath:init/v1.sql"),
                    LockManager.class, "acquire");
            FutureTask<Void> close = startBlocked(() -> {
                TestDb.closeDatabase(plainUrl);
                return null;
            }, DatabaseRegistry.class, "closeAndRemove");

            assertFalse(close.isDone());
            writer.rollback();

            ExecutionException failure = assertThrows(ExecutionException.class, () -> init.get(30, TimeUnit.SECONDS));
            assertEquals("55000", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
            close.get(30, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("file: 접두어와 접두어 없는 경로 모두 읽는다")
    void filePrefixAndPlainPath() throws Exception {
        Path script = write("V1_init.sql", V1);

        for (String location : List.of("file:" + script, script.toString())) {
            try (Connection conn = connect(TestDb.uniqueMemUrl() + ";init=" + location);
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT script FROM " + HISTORY)) {
                assertTrue(rs.next());
                assertEquals(location, rs.getString(1));
            }
        }
    }

    @Test
    @DisplayName("classpath 의 앞 슬래시를 허용하고, 컨텍스트 클래스로더가 없으면 드라이버 클래스로더로 찾는다")
    void classpathFallsBackToDriverClassLoader() throws SQLException {
        Thread thread = Thread.currentThread();
        ClassLoader saved = thread.getContextClassLoader();
        thread.setContextClassLoader(null);
        try (Connection conn = connect(TestDb.uniqueMemUrl() + ";init=classpath:/init/v1.sql");
             Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
        } finally {
            thread.setContextClassLoader(saved);
        }
    }

    @Test
    @DisplayName("스크립트가 없으면 08001 연결 예외")
    void missingScriptFailsToConnect() {
        String classpathUrl = TestDb.uniqueMemUrl() + ";init=classpath:init/none.sql";
        String fileUrl = TestDb.uniqueMemUrl() + ";init=file:" + dir.resolve("none.sql");

        assertInstanceOf(SQLNonTransientConnectionException.class, assertSqlState("08001", () -> connect(classpathUrl)));
        assertInstanceOf(SQLNonTransientConnectionException.class, assertSqlState("08001", () -> connect(fileUrl)));
    }

    @Test
    @DisplayName("파일 DB 를 닫았다 다시 열어도 기록이 남아 스크립트를 다시 실행하지 않는다")
    void fileDatabaseKeepsHistoryAcrossReopen() throws Exception {
        Path script = write("V1_init.sql", V1);
        String url = TestDb.fileUrl(dir, "app") + ";init=file:" + script;
        connect(url).close();
        TestDb.closeDatabase(url);

        try (Connection conn = connect(url); Statement st = conn.createStatement()) {
            assertEquals(1, count(st, "SELECT COUNT(*) FROM member"));
            assertEquals(1, count(st, "SELECT COUNT(*) FROM " + HISTORY));
        }
    }

    @Test
    @DisplayName("줄바꿈만 CRLF 로 바뀐 스크립트는 같은 checksum 으로 본다")
    void crlfScriptHasSameChecksum() throws Exception {
        Path script = write("V1_init.sql", V1);
        String url = TestDb.fileUrl(dir, "app") + ";init=file:" + script;
        connect(url).close();
        TestDb.closeDatabase(url);
        Files.writeString(script, V1.replace("\n", "\r\n"));

        try (Connection conn = connect(url);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT checksum FROM " + HISTORY)) {
            assertTrue(rs.next());
            assertEquals(sha256(V1), rs.getString(1));
        }
    }

    @Test
    @DisplayName("스크립트 안의 COMMIT 은 0A000 으로 거부하고 앞 문장도 남기지 않는다")
    void transactionControlIsRejected() throws Exception {
        Path script = write("tx.sql", """
                CREATE TABLE a (id INT);
                COMMIT;
                CREATE TABLE b (id INT);
                """);
        String plainUrl = TestDb.fileUrl(dir, "app");

        SQLException e = assertSqlState("0A000", () -> connect(plainUrl + ";init=file:" + script));

        assertTrue(e.getMessage().contains("statement 2"), e.getMessage());
        TestDb.closeDatabase(plainUrl);
        try (Connection conn = connect(plainUrl); Statement st = conn.createStatement()) {
            assertSqlState("42P01", () -> st.executeQuery("SELECT COUNT(*) FROM a"));
        }
    }

    private Connection connect(String url) throws SQLException {
        openedUrls.add(url);
        return TestDb.connect(url);
    }

    private Path write(String name, String content) throws IOException {
        return Files.writeString(dir.resolve(name), content);
    }

    private static long count(Statement st, String sql) throws SQLException {
        try (ResultSet rs = st.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private static SQLException assertSqlState(String state, Executable executable) {
        SQLException e = assertThrows(SQLException.class, executable);
        assertEquals(state, e.getSQLState(), e.getMessage());
        return e;
    }

    private static Void connectAndClose(String url) throws SQLException {
        TestDb.connect(url).close();
        return null;
    }

    private static FutureTask<Void> startBlocked(Callable<Void> work, Class<?> owner, String method)
            throws InterruptedException {
        FutureTask<Void> task = new FutureTask<>(work);
        Thread thread = new Thread(task);
        thread.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            boolean inMethod = Arrays.stream(thread.getStackTrace()).anyMatch(frame
                    -> frame.getClassName().equals(owner.getName()) && frame.getMethodName().equals(method));
            Thread.State state = thread.getState();
            if (inMethod && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)) {
                return task;
            }
            Thread.sleep(10);
        }
        throw new AssertionError(thread.getName() + " never blocked in " + owner.getSimpleName() + "." + method);
    }

    private static String classpathV1() throws IOException {
        try (InputStream in = InitScriptTest.class.getResourceAsStream("/init/v1.sql")) {
            assertNotNull(in);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String sha256(String text) throws NoSuchAlgorithmException {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(digest);
    }
}
