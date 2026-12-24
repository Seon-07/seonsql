package com.seon.seonsql.net;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.net.RawClient.ServerError;
import com.seon.seonsql.security.LicensePayload;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class SeonServerTest {
    private static final String SERVER = ";server=true;serverPort=0;serverPassword=secret-for-tests";

    private final List<String> opened = new ArrayList<>();
    private final String url = TestDb.uniqueMemUrl();
    private final String name = url.substring(url.lastIndexOf(':') + 1);

    @AfterEach
    void stop() throws SQLException {
        System.clearProperty("seonsql.serverHandshakeTimeoutMs");
        System.clearProperty("seonsql.serverWriteTimeoutMs");
        System.clearProperty("seonsql.serverAnswerTimeoutMs");
        System.clearProperty("seonsql.serverPasswordFile");
        for (String each : opened) {
            TestDb.closeDatabase(each);
        }
        assertEquals(-1, SeonServer.port());
    }

    private Connection open(String url) throws SQLException {
        opened.add(url);
        return TestDb.connect(url);
    }

    /** The server notices a closed socket a moment later, so a freed slot needs a few attempts. */
    private static void eventually(Executable check) throws Throwable {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            try {
                check.execute();
                return;
            } catch (IOException | SQLException | AssertionError e) {
                if (System.nanoTime() > deadline) {
                    throw e;
                }
                Thread.sleep(50);
            }
        }
    }

    @Test
    @DisplayName("The server listens on loopback only unless told otherwise")
    void bindsToLoopback() throws SQLException {
        // when
        open(url + SERVER).close();

        // then
        assertTrue(SeonServer.port() > 0);
        assertTrue(SeonServer.boundAddress().isLoopbackAddress());
    }

    @Test
    @DisplayName("A taken port fails the embedded connection with 08001")
    void takenPortFailsConnect() throws IOException {
        // given
        try (ServerSocket other = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            // when
            SQLException refused = assertThrows(SQLNonTransientConnectionException.class,
                    () -> open(url + ";server=true;serverPassword=secret-for-tests;serverPort=" + other.getLocalPort()));

            // then
            assertEquals("08001", refused.getSQLState());
            assertFalse(refused.getMessage().contains("secret"));
        }
    }

    @Test
    @DisplayName("A foreign client is told 08P01 and disconnected")
    void wrongMagic() throws Exception {
        // given
        open(url + SERVER).close();

        try (RawClient client = new RawClient()) {
            // when
            ServerError error = RawClient.error(client.send(WireProtocol.HELLO, RawClient.hello(42, 1, name)));

            // then
            assertEquals("08P01", error.sqlState());
            assertTrue(error.isFatal());
            assertTrue(client.isEnded());
        }
    }

    @Test
    @DisplayName("A client of another protocol version is told to use the same jar")
    void otherVersion() throws Exception {
        // given
        open(url + SERVER).close();

        try (RawClient client = new RawClient()) {
            // when
            ServerError error = RawClient.error(
                    client.send(WireProtocol.HELLO, RawClient.hello(WireProtocol.MAGIC, WireProtocol.VERSION - 1, name)));

            // then
            assertEquals("08P01", error.sqlState());
            assertTrue(error.message().contains("same seonsql jar"));
        }
    }

    @Test
    @DisplayName("A frame over 4 KiB before the login ends the connection")
    void oversizedFrameBeforeLogin() throws Exception {
        // given
        open(url + SERVER).close();

        try (RawClient client = new RawClient()) {
            // when
            client.socket.getOutputStream().write(new byte[] {0, 0, 0x10, 1, 1});

            // then
            assertEquals("08P01", RawClient.error(client.channel.read()).sqlState());
            assertTrue(client.isEnded());
        }
    }

    @Test
    @DisplayName("A wrong password is refused after a second, with the same answer for an unknown database")
    void wrongPassword() throws Exception {
        // given
        open(url + SERVER).close();

        try (RawClient known = new RawClient(); RawClient unknown = new RawClient()) {
            // when
            long start = System.nanoTime();
            ServerError forKnown = RawClient.error(known.logIn(name, "guess"));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            ServerError forUnknown = RawClient.error(unknown.logIn("nope", "guess"));

            // then
            assertEquals(new ServerError("28P01", "Password authentication failed", true), forKnown);
            assertEquals(forKnown, forUnknown);
            assertTrue(elapsedMs >= 1_000, "answered after " + elapsedMs + " ms");
            assertTrue(known.isEnded());
        }
    }

    @Test
    @DisplayName("Only databases opened with the server option can be reached, and only by name")
    void onlyExposedDatabases() throws Exception {
        // given
        String hidden = TestDb.uniqueMemUrl();
        open(url + SERVER).close();
        open(hidden).close();

        for (String target : List.of(hidden.substring(hidden.lastIndexOf(':') + 1), "/tmp/other", "mem:" + name)) {
            try (RawClient client = new RawClient()) {
                // when
                ServerError error = RawClient.error(client.logIn(target, "secret-for-tests"));

                // then
                assertEquals("08001", error.sqlState());
                assertTrue(error.isFatal());
            }
        }
    }

    @Test
    @DisplayName("A client that never logs in is disconnected at the login deadline")
    void loginDeadline() throws Exception {
        // given
        System.setProperty("seonsql.serverHandshakeTimeoutMs", "300");
        open(url + SERVER).close();

        try (RawClient silent = new RawClient(); RawClient loggedIn = RawClient.loggedIn(name, "secret-for-tests")) {
            // when
            boolean isEnded = silent.isEnded();
            Thread.sleep(1_500);

            // then
            assertTrue(isEnded);
            assertEquals(WireProtocol.DONE, loggedIn.send(WireProtocol.PING, new byte[0]).type());
        }
    }

    @Test
    @DisplayName("The ninth client waiting to log in replaces the one that has waited longest")
    void handshakeLimit() throws Exception {
        // given
        open(url + SERVER).close();
        List<RawClient> waiting = new ArrayList<>();
        try {
            for (int i = 0; i < SeonServer.MAX_HANDSHAKES; i++) {
                waiting.add(new RawClient());
            }

            // when
            RawClient.loggedIn(name, "secret-for-tests").close();

            // then
            assertTrue(waiting.get(0).isEnded());
            for (RawClient client : waiting.subList(1, waiting.size())) {
                assertEquals(WireProtocol.AUTH_OK, client.logIn(name, "secret-for-tests").type());
            }
        } finally {
            for (RawClient client : waiting) {
                client.close();
            }
        }
    }

    @Test
    @DisplayName("Any number of clients that say nothing keeps 8 threads at most and does not stop a login")
    void silentClients() throws Throwable {
        // given
        open(url + SERVER).close();
        List<RawClient> silent = new ArrayList<>();
        try {
            for (int i = 0; i < 5 * SeonServer.MAX_HANDSHAKES; i++) {
                silent.add(new RawClient());
            }

            // when
            RawClient.loggedIn(name, "secret-for-tests").close();

            // then
            eventually(() -> assertTrue(Thread.getAllStackTraces().keySet().stream()
                    .filter(thread -> thread.getName().startsWith("seonsql-session-")).count() <= SeonServer.MAX_HANDSHAKES));
        } finally {
            for (RawClient client : silent) {
                client.close();
            }
        }
    }

    @Test
    @DisplayName("Logins that wait for the answer to a wrong password take no place away and still get their answer")
    void failedLoginsFreeTheirPlace() throws Exception {
        // given
        open(url + SERVER).close();
        List<RawClient> guessing = new ArrayList<>();
        try {
            for (int i = 0; i < SeonServer.MAX_HANDSHAKES; i++) {
                guessing.add(new RawClient());
            }
            CompletableFuture<?>[] guesses = guessing.stream().map(client -> CompletableFuture.runAsync(() -> {
                try {
                    client.startLogIn(name, "guess");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            })).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(guesses).get(10, TimeUnit.SECONDS);
            Thread.sleep(100);

            // when
            RawClient.loggedIn(name, "secret-for-tests").close();

            // then
            for (RawClient client : guessing) {
                assertEquals("28P01", RawClient.error(client.channel.read()).sqlState());
            }
        } finally {
            for (RawClient client : guessing) {
                client.close();
            }
        }
    }

    /** Accepts into a socket that runs a task once, right before it is closed for the first time. */
    private static final class HookedListener extends ServerSocket {
        private final AtomicReference<Runnable> beforeClose = new AtomicReference<>();

        private HookedListener() throws IOException {
            super(0, 1, InetAddress.getLoopbackAddress());
        }

        private Socket acceptHooked() throws IOException {
            Socket socket = new Socket() {
                @Override
                public void close() throws IOException {
                    Runnable task = beforeClose.getAndSet(null);
                    if (task != null) {
                        task.run();
                    }
                    super.close();
                }
            };
            implAccept(socket);
            return socket;
        }
    }

    @Test
    @DisplayName("A request that arrives when its idle session is already being ended is not run")
    void requestAtTheIdleDeadline() throws Exception {
        // given
        try (Connection conn = open(url + SERVER + ";serverIdleTimeoutMs=100"); Statement st = conn.createStatement();
             HookedListener listener = new HookedListener(); RawClient client = new RawClient(listener.getLocalPort())) {
            st.execute("CREATE TABLE t (id INT)");
            Field current = SeonServer.class.getDeclaredField("current");
            current.setAccessible(true);
            ServerSession session = new ServerSession((SeonServer) current.get(null), listener.acceptHooked());
            session.start();
            assertEquals(WireProtocol.AUTH_OK, client.logIn(name, "secret-for-tests").type());
            AtomicReference<String> answer = new AtomicReference<>();
            listener.beforeClose.set(() -> {
                try {
                    answer.set("type " + client.execute("INSERT INTO t VALUES (1)", 0).type());
                } catch (IOException e) {
                    answer.set("none");
                }
            });

            // when
            while (answer.get() == null) {
                Thread.sleep(20);
                session.disconnectIfOverdue();
            }

            // then
            assertTrue(session.awaitEnd(5_000));
            try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM t")) {
                rs.next();
                assertEquals(0, rs.getInt(1));
            }
            assertEquals("none", answer.get());
        }
    }

    @Test
    @DisplayName("Failed logins are logged with the address only, and not once per attempt")
    void failedLoginIsLogged() throws Exception {
        // given
        open(url + SERVER).close();
        List<LogRecord> records = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(SeonServer.class.getName());
        Handler handler = handler(records::add);
        logger.addHandler(handler);
        try (RawClient first = new RawClient(); RawClient second = new RawClient(); RawClient third = new RawClient()) {
            // when
            List<CompletableFuture<String>> answers = new ArrayList<>();
            for (RawClient client : List.of(first, second, third)) {
                answers.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        return RawClient.error(client.logIn(name, "guess")).sqlState();
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }));
            }

            // then
            for (CompletableFuture<String> answer : answers) {
                assertEquals("28P01", answer.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, records.size());
            assertEquals(Level.WARNING, records.get(0).getLevel());
            assertEquals("Remote login failed from 127.0.0.1", records.get(0).getMessage());
        } finally {
            logger.removeHandler(handler);
        }
    }

    @Test
    @DisplayName("An exception while ending one overdue client neither saves that client nor stops the checks")
    void reaperSurvivesException() throws Exception {
        // given
        System.setProperty("seonsql.serverHandshakeTimeoutMs", "300");
        open(url + SERVER).close();
        Logger logger = Logger.getLogger(ServerSession.class.getName());
        Handler handler = handler(record -> {
            throw new IllegalStateException("broken log handler");
        });
        logger.addHandler(handler);
        try (RawClient first = new RawClient()) {
            // when
            boolean isFirstEnded = first.isEnded();

            // then
            assertTrue(isFirstEnded);
            try (RawClient second = new RawClient()) {
                assertTrue(second.isEnded());
            }
        } finally {
            logger.removeHandler(handler);
        }
    }

    private static Handler handler(Consumer<LogRecord> sink) {
        return new Handler() {
            @Override
            public void publish(LogRecord record) {
                sink.accept(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
    }

    @Test
    @DisplayName("A running server does not need its password source again for new connections to the same database")
    void passwordSourceGone(@TempDir Path dir) throws Exception {
        // given
        Path file = Files.writeString(dir.resolve("pw"), "secret-for-tests");
        System.setProperty("seonsql.serverPasswordFile", file.toString());
        String fromFile = url + ";server=true;serverPort=0";
        open(fromFile).close();
        int port = SeonServer.port();

        // when
        Files.delete(file);
        open(fromFile).close();
        Files.writeString(file, "a different password");
        open(fromFile).close();
        Files.writeString(file, "short");
        open(fromFile + ";serverName=" + name.toUpperCase() + ";serverHost=127.0.0.1").close();

        // then
        assertEquals(port, SeonServer.port());
        RawClient.loggedIn(name, "secret-for-tests").close();
        for (String conflict : List.of(";server=true;serverPort=1", fromFile.substring(url.length()) + ";serverHost=0.0.0.0",
                fromFile.substring(url.length()) + ";serverPassword=another-password",
                fromFile.substring(url.length()) + ";serverName=other")) {
            assertEquals("55000", assertThrows(SQLException.class, () -> open(url + conflict)).getSQLState(), conflict);
        }
        assertEquals("28000", assertThrows(SQLException.class,
                () -> open(TestDb.uniqueMemUrl() + ";server=true;serverPort=0")).getSQLState());
    }

    @Test
    @DisplayName("A server that stopped needs its password again")
    void passwordIsRequiredAfterStop(@TempDir Path dir) throws Exception {
        // given
        Path file = Files.writeString(dir.resolve("pw"), "secret-for-tests");
        System.setProperty("seonsql.serverPasswordFile", file.toString());
        String fromFile = url + ";server=true;serverPort=0";
        open(fromFile).close();
        TestDb.closeDatabase(url);
        Files.delete(file);

        // when
        SQLException refused = assertThrows(SQLException.class, () -> open(fromFile));

        // then
        assertEquals("28000", refused.getSQLState());
        assertEquals(-1, SeonServer.port());
    }

    @Test
    @DisplayName("A client that reads its answer very slowly is cut off by the limit for the whole answer")
    void tricklingReader() throws Throwable {
        // given
        System.setProperty("seonsql.serverAnswerTimeoutMs", "1000");
        try (Connection conn = open(url + SERVER); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE big (a TEXT)");
            st.execute("CREATE TABLE n (i INT)");
            st.execute("INSERT INTO big VALUES ('" + "x".repeat(1024 * 1024) + "')");
            st.execute("INSERT INTO n VALUES " + "(1),".repeat(63) + "(1)");
            try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
                client.execute("SELECT a FROM big CROSS JOIN n", 0);

                // when
                boolean isDone = false;
                boolean isCut = false;
                while (!isDone && !isCut) {
                    Thread.sleep(100);
                    try {
                        isDone = client.channel.read().type() == WireProtocol.DONE;
                    } catch (EOFException | SocketException e) {
                        isCut = true;
                    }
                }

                // then
                assertTrue(isCut);
            }
        }
    }

    @Test
    @DisplayName("A silent session gives its place back, except while the writer limit is in charge")
    void idleSessionIsReclaimed() throws Exception {
        // given
        try (Connection conn = open(url + SERVER + ";serverIdleTimeoutMs=500;serverIdleTxTimeoutMs=0");
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            try (RawClient writer = RawClient.loggedIn(name, "secret-for-tests");
                 RawClient reader = RawClient.loggedIn(name, "secret-for-tests")) {
                writer.execute("BEGIN", 0);
                writer.execute("INSERT INTO t VALUES (1)", 0);
                reader.execute("BEGIN", 0);

                // when
                boolean isReaderEnded = reader.isEnded();

                // then
                assertTrue(isReaderEnded);
                assertEquals(WireProtocol.DONE, writer.execute("COMMIT", 0).type());
            }
        }
    }

    @Test
    @DisplayName("The seventeenth logged-in client gets 08004 until a place is free")
    void sessionLimit() throws Throwable {
        // given
        open(url + SERVER).close();
        List<RawClient> active = new ArrayList<>();
        try {
            for (int i = 0; i < SeonServer.MAX_SESSIONS; i++) {
                active.add(RawClient.loggedIn(name, "secret-for-tests"));
            }

            // when
            ServerError refused;
            try (RawClient extra = new RawClient()) {
                refused = RawClient.error(extra.logIn(name, "secret-for-tests"));
            }
            active.get(0).close();

            // then
            assertEquals("08004", refused.sqlState());
            eventually(() -> RawClient.loggedIn(name, "secret-for-tests").close());
        } finally {
            for (RawClient client : active) {
                client.close();
            }
        }
    }

    @Test
    @DisplayName("Name clashes and different server settings are 55000; the same settings connect again")
    void conflictingSettings() throws SQLException {
        // given
        open(url + SERVER).close();
        String other = TestDb.uniqueMemUrl();

        for (String conflict : List.of(other + SERVER + ";serverName=" + name.toUpperCase(),
                url + SERVER + ";serverName=second", other + SERVER + "2",
                other + ";server=true;serverPort=1;serverPassword=secret-for-tests")) {
            // when
            SQLException refused = assertThrows(SQLException.class, () -> open(conflict));

            // then
            assertEquals("55000", refused.getSQLState(), conflict);
            assertFalse(refused.getMessage().contains("secret"));
        }
        open(url + SERVER).close();
        open(other + SERVER + ";serverName=second").close();
    }

    @Test
    @DisplayName("The license is checked again for every remote connection")
    void expiredLicense() throws Exception {
        // given
        open(url + SERVER).close();
        LicensePayload expired = new LicensePayload("test", LocalDate.now().minusDays(1), LocalDate.now().minusDays(9));
        ServerConfig config = ServerConfig.resolve(null,
                Map.of("server", "true", "serverport", "0", "serverpassword", "secret-for-tests"), name);
        SeonServer.expose(config, "mem:" + name, null, expired);

        try (RawClient client = new RawClient()) {
            // when
            ServerError error = RawClient.error(client.logIn(name, "secret-for-tests"));

            // then
            assertEquals("28000", error.sqlState());
        }
    }

    @Test
    @DisplayName("Closing a database ends only its own sessions; the last one stops the server")
    void closingDatabaseEndsSessions() throws Exception {
        // given
        String other = TestDb.uniqueMemUrl();
        open(url + SERVER).close();
        open(other + SERVER).close();
        int port = SeonServer.port();

        try (RawClient first = RawClient.loggedIn(name, "secret-for-tests");
             RawClient second = RawClient.loggedIn(other.substring(other.lastIndexOf(':') + 1), "secret-for-tests");
             RawClient late = new RawClient()) {
            // when
            TestDb.closeDatabase(url);

            // then
            assertTrue(first.isEnded());
            assertEquals(WireProtocol.DONE, second.send(WireProtocol.PING, new byte[0]).type());
            assertEquals("08001", RawClient.error(late.logIn(name, "secret-for-tests")).sqlState());

            // when
            TestDb.closeDatabase(other);

            // then
            assertTrue(second.isEnded());
            assertEquals(-1, SeonServer.port());
            assertThrows(ConnectException.class, () -> new Socket(InetAddress.getLoopbackAddress(), port).close());
        }
    }

    @Test
    @DisplayName("A parameter out of range fails its request only; a malformed one ends the connection")
    void parameterErrors() throws Exception {
        // given
        open(url + SERVER).close();
        byte[] hugeDecimal = WireProtocol.encode(out -> {
            out.writeByte(0);
            out.writeInt(0);
            out.writeLong(0);
            WireProtocol.writeString(out, "SELECT ?");
            out.writeInt(1);
            // scale 0 and length 2000 as varints
            out.write(new byte[]{4, 0, (byte) 0xA0, 0x1F});
            out.write(new byte[2_000]);
        });
        byte[] unknownType = WireProtocol.encode(out -> {
            out.writeByte(0);
            out.writeInt(0);
            out.writeLong(0);
            WireProtocol.writeString(out, "SELECT ?");
            out.writeInt(1);
            out.writeByte(77);
        });

        try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
            // when
            ServerError outOfRange = RawClient.error(client.send(WireProtocol.EXECUTE, hugeDecimal));
            byte afterwards = client.send(WireProtocol.PING, new byte[0]).type();
            ServerError malformed = RawClient.error(client.send(WireProtocol.EXECUTE, unknownType));

            // then
            assertEquals("22003", outOfRange.sqlState());
            assertFalse(outOfRange.isFatal());
            assertEquals(WireProtocol.DONE, afterwards);
            assertEquals("08P01", malformed.sqlState());
            assertTrue(malformed.isFatal());
            assertTrue(client.isEnded());
        }
    }

    @Test
    @DisplayName("An error message is cut to 8 KiB at a character boundary")
    void errorMessageIsCut() throws Exception {
        // given
        open(url + SERVER).close();

        try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
            for (String shift : List.of("a", "aa", "aaa")) {
                // when
                ServerError error = RawClient.error(client.execute("SELECT * FROM " + shift + "\uAC00".repeat(10_000), 0));

                // then
                int bytes = error.message().getBytes(StandardCharsets.UTF_8).length;
                assertTrue(bytes <= 8 * 1024 && bytes > 8 * 1024 - 3, "message of " + bytes + " bytes");
                assertFalse(error.message().contains("\uFFFD"));
                assertFalse(error.isFatal());
            }
        }
    }

    @Test
    @DisplayName("The row limit is applied before the rows are sent")
    void maxRowsOnServer() throws Exception {
        // given
        try (Connection conn = open(url + SERVER); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            st.execute("INSERT INTO t VALUES (1), (2), (3), (4), (5)");
        }

        try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
            // when
            byte columns = client.execute("SELECT id FROM t ORDER BY id", 2).type();
            WireChannel.Frame rows = client.channel.read();
            byte done = client.channel.read().type();

            // then
            assertEquals(List.of(WireProtocol.COLUMNS, WireProtocol.ROWS, WireProtocol.DONE),
                    List.of(columns, rows.type(), done));
            assertEquals(4 + 2 * 2, rows.payload().length);
        }
    }

    @Test
    @DisplayName("A row over 16 MiB is 54000 and leaves the session usable")
    void oversizedRow() throws Exception {
        // given
        try (Connection conn = open(url + SERVER); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (a TEXT)");
            st.execute("INSERT INTO t VALUES ('" + "x".repeat(9 * 1024 * 1024) + "')");
        }

        try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
            // when
            byte columns = client.execute("SELECT a, a FROM t", 0).type();
            ServerError error = RawClient.error(client.channel.read());

            // then
            assertEquals(WireProtocol.COLUMNS, columns);
            assertEquals("54000", error.sqlState());
            assertFalse(error.isFatal());
            assertEquals(WireProtocol.DONE, client.send(WireProtocol.PING, new byte[0]).type());
        }
    }

    @Test
    @DisplayName("A client that stops reading its answer loses the connection and the writer lock")
    void stalledReader() throws Throwable {
        // given
        System.setProperty("seonsql.serverWriteTimeoutMs", "500");
        try (Connection conn = open(url + SERVER); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE big (a TEXT)");
            st.execute("CREATE TABLE n (i INT)");
            st.execute("INSERT INTO big VALUES ('" + "x".repeat(1024 * 1024) + "')");
            st.execute("INSERT INTO n VALUES " + "(1),".repeat(63) + "(1)");
            try (RawClient client = RawClient.loggedIn(name, "secret-for-tests")) {
                client.execute("BEGIN", 0);
                client.execute("INSERT INTO n VALUES (2)", 0);

                // when
                client.execute("SELECT a FROM big CROSS JOIN n", 0);

                // then
                assertEquals(1, st.executeUpdate("INSERT INTO n VALUES (3)"));
                assertEquals(0, st.executeUpdate("DELETE FROM n WHERE i = 2"));
            }
        }
    }

    @Test
    @DisplayName("A second configuration with the same random port setting joins the running server")
    void sharedServer() throws Exception {
        // given
        String other = TestDb.uniqueMemUrl();
        open(url + SERVER).close();
        int port = SeonServer.port();

        // when
        open(other + SERVER).close();

        // then
        assertEquals(port, SeonServer.port());
        RawClient.loggedIn(other.substring(other.lastIndexOf(':') + 1), "secret-for-tests").close();
        RawClient.loggedIn(name, "secret-for-tests").close();
    }
}
