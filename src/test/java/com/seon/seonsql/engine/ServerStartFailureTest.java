package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.storage.DatabaseFileLock;
import com.seon.seonsql.support.ChildDatabase;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class ServerStartFailureTest {
    @TempDir
    Path dir;

    private ServerSocket taken;
    private String server;

    @BeforeEach
    void takePort() throws IOException {
        taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        server = ";server=true;serverPassword=secret-for-tests;serverPort=" + taken.getLocalPort();
    }

    @AfterEach
    void freePort() throws IOException {
        taken.close();
        assertEquals(-1, SeonServer.port());
    }

    private static <T> Future<T> async(Callable<T> task) {
        FutureTask<T> future = new FutureTask<>(task);
        Thread.ofPlatform().daemon().start(future);
        return future;
    }

    private static SQLException assertPortTaken(String url) {
        SQLException refused = assertThrows(SQLException.class, () -> TestDb.connect(url));
        assertEquals("08001", refused.getSQLState(), refused.getMessage());
        assertTrue(refused.getMessage().contains("Cannot start the SeonSQL server"), refused.getMessage());
        return refused;
    }

    private static int count(Connection conn, String table) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** Fails on the taken port after its init script, which is read once the database is open, has run the task. */
    private void failWhile(String url, Callable<?> task) throws Exception {
        Thread thread = Thread.currentThread();
        ClassLoader saved = thread.getContextClassLoader();
        AtomicInteger runs = new AtomicInteger();
        thread.setContextClassLoader(new ClassLoader(saved) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (!"hooked.sql".equals(name)) {
                    return super.getResourceAsStream(name);
                }
                try {
                    async(task).get(30, TimeUnit.SECONDS);
                    runs.incrementAndGet();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return new ByteArrayInputStream("CREATE TABLE by_init (id INT)".getBytes(StandardCharsets.UTF_8));
            }
        });
        try {
            assertPortTaken(url + server + ";init=classpath:hooked.sql");
        } finally {
            thread.setContextClassLoader(saved);
        }
        assertEquals(1, runs.get());
    }

    @Test
    @DisplayName("A connect that fails on a taken port gives the file back, and the same URL works once the port is free")
    void fileIsReleased() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");

        // when
        assertPortTaken(url + server);

        // then
        assertEquals("OPENED", ChildDatabase.tryOpen(dir.resolve("db")));

        // when
        taken.close();
        try (Connection conn = TestDb.connect(url + server); Statement st = conn.createStatement()) {
            // then
            st.execute("CREATE TABLE t (id INT)");
            assertEquals(0, count(conn, "t"));
            assertEquals(taken.getLocalPort(), SeonServer.port());
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("A database that was open before stays open with its data, whether a connection uses it or not")
    void openDatabaseIsKept() throws Exception {
        for (String url : List.of(TestDb.fileUrl(dir, "db"), TestDb.uniqueMemUrl())) {
            // given
            try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE t (id INT)");
                conn.setAutoCommit(false);
                st.execute("INSERT INTO t VALUES (1)");

                // when
                assertPortTaken(url + server);

                // then
                st.execute("INSERT INTO t VALUES (2)");
                conn.commit();
                assertEquals(2, count(conn, "t"));
            }

            // when
            assertPortTaken(url + server);

            // then
            try (Connection conn = TestDb.connect(url)) {
                assertEquals(2, count(conn, "t"));
            } finally {
                TestDb.closeDatabase(url);
            }
        }
    }

    @Test
    @DisplayName("An in-memory database opened by the failed connect is dropped, so the next connect starts empty")
    void memoryDatabaseIsDropped() throws Exception {
        // given
        String url = TestDb.uniqueMemUrl();

        // when
        assertPortTaken(url + server + ";init=classpath:init/v1.sql");

        // then
        try (Connection conn = TestDb.connect(url)) {
            assertEquals("42P01", assertThrows(SQLException.class, () -> count(conn, "member")).getSQLState());
        } finally {
            TestDb.closeDatabase(url);
        }
        try (Connection conn = TestDb.connect(url + ";init=classpath:init/v1.sql")) {
            assertEquals(1, count(conn, "member"));
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("A connection made between the open and the failure keeps the database, even if its thread fails later")
    void connectionMadeMeanwhileIsKept() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");
        List<Connection> meanwhile = new ArrayList<>();

        // when
        failWhile(url, () -> {
            meanwhile.add(TestDb.connect(url));
            return assertPortTaken(url + server);
        });

        // then
        try (Connection conn = meanwhile.get(0); Statement st = conn.createStatement();
             Connection next = TestDb.connect(url)) {
            st.execute("INSERT INTO by_init VALUES (1)");
            assertEquals(1, count(next, "by_init"));
            assertSame(conn.unwrap(SeonConnection.class).getDatabase(),
                    next.unwrap(SeonConnection.class).getDatabase());
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("A caller that got the database from the registry between the open and the failure keeps it")
    void databaseGivenOutMeanwhileIsKept() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");
        SeonDriver.ParsedUrl target = SeonDriver.parseUrl(url);
        List<SeonDatabase> given = new ArrayList<>();

        // when
        failWhile(url, () -> given.add(DatabaseRegistry.getOrOpen(target.canonicalKey(), target.basePath())));

        // then
        try {
            assertFalse(given.get(0).isClosed());
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("When every connect that shares the new database fails, only the last one closes it")
    void lastFailureReleasesFile() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");

        // when
        failWhile(url, () -> assertPortTaken(url + server));

        // then
        assertEquals("OPENED", ChildDatabase.tryOpen(dir.resolve("db")));
    }

    @Test
    @DisplayName("A failure to close does not hide the taken port, and the file is free anyway")
    void closeFailureIsSuppressed() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterFlush".equals(point)) {
                throw new IllegalStateException("injected");
            }
        });

        // when
        SQLException refused;
        try {
            refused = assertPortTaken(url + server);
        } finally {
            SeonDatabase.crashHookForTest(null);
        }

        // then
        assertEquals("injected", refused.getCause().getSuppressed()[0].getMessage());
        assertEquals("OPENED", ChildDatabase.tryOpen(dir.resolve("db")));
        TestDb.connect(url).close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("Concurrent connects never lose a database in use and never leave an unused file locked")
    void concurrentConnects() throws Exception {
        for (int round = 0; round < 40; round++) {
            // given
            String name = "db" + round;
            String url = TestDb.fileUrl(dir, name);
            boolean hasUser = round % 2 == 0;
            CyclicBarrier start = new CyclicBarrier(hasUser ? 4 : 3);
            List<Future<SQLException>> failing = new ArrayList<>();

            // when
            for (int i = 0; i < 3; i++) {
                failing.add(async(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return assertPortTaken(url + server);
                }));
            }
            Connection user = null;
            if (hasUser) {
                start.await(30, TimeUnit.SECONDS);
                Thread.sleep(round);
                user = TestDb.connect(url);
            }
            for (Future<SQLException> each : failing) {
                each.get(30, TimeUnit.SECONDS);
            }

            // then
            if (hasUser) {
                try (Connection conn = user; Statement st = conn.createStatement()) {
                    st.execute("CREATE TABLE t (id INT)");
                    assertEquals(0, count(conn, "t"));
                } finally {
                    TestDb.closeDatabase(url);
                }
            }
            DatabaseFileLock.acquire(dir.resolve(name)).close();
        }
    }
}
