package com.seon.seonsql.engine;

import com.seon.seonsql.jdbc.SeonConnection;
import com.seon.seonsql.jdbc.SeonDriver;
import com.seon.seonsql.net.SeonServer;
import com.seon.seonsql.support.TestDb;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class CloseListenerTest {
    private static final String SERVER = ";server=true;serverPort=0;serverPassword=secret-for-tests";

    private static <T> Future<T> async(Callable<T> task) {
        FutureTask<T> future = new FutureTask<>(task);
        Thread.ofPlatform().daemon().start(future);
        return future;
    }

    /** Long enough for the other thread to get through when nothing holds it back. */
    private static void waitBriefly(Future<?> future) {
        try {
            future.get(500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException | InterruptedException ignored) {
        }
    }

    private static Connection remote(String name) throws SQLException {
        return DriverManager.getConnection("jdbc:seonsql:tcp://localhost:" + SeonServer.port() + "/" + name, "anyone",
                "secret-for-tests");
    }

    @Test
    @DisplayName("A listener that fails with an Error does not keep the database from closing")
    void errorInListener(@TempDir Path dir) throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "listener");
        Connection conn = TestDb.connect(url);
        SeonDatabase database = conn.unwrap(SeonConnection.class).getDatabase();
        conn.createStatement().execute("CREATE TABLE t (id INT)");
        DatabaseRegistry.CloseListener previous = DatabaseRegistry.setCloseListener(new DatabaseRegistry.CloseListener() {
            @Override
            public void beforeClose(String key) {
                throw new NoClassDefFoundError("injected");
            }

            @Override
            public void beforeCloseAll() {
                throw new NoClassDefFoundError("injected");
            }
        });

        // when
        try {
            TestDb.closeDatabase(url);
        } finally {
            DatabaseRegistry.setCloseListener(previous);
        }

        // then
        assertTrue(database.isClosed());
        assertEquals(0, Files.size(dir.resolve("listener.wal")));
        TestDb.connect(url).close();
        TestDb.closeDatabase(url);
    }

    @Test
    @DisplayName("A connect that arrives while its database closes gets the next instance, and only that one is served")
    void connectDuringClose(@TempDir Path dir) throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "race");
        TestDb.connect(url + SERVER).close();
        AtomicReference<Future<Connection>> late = new AtomicReference<>();
        DatabaseRegistry.CloseListener server = DatabaseRegistry.setCloseListener(null);
        DatabaseRegistry.setCloseListener(new DatabaseRegistry.CloseListener() {
            @Override
            public void beforeClose(String key) {
                server.beforeClose(key);
                late.set(async(() -> TestDb.connect(url + SERVER)));
                waitBriefly(late.get());
            }

            @Override
            public void beforeCloseAll() {
                server.beforeCloseAll();
            }
        });

        // when
        try {
            TestDb.closeDatabase(url);
        } finally {
            DatabaseRegistry.setCloseListener(server);
        }

        // then
        try (Connection conn = late.get().get(10, TimeUnit.SECONDS); Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE t (id INT)");
            st.execute("INSERT INTO t VALUES (7)");
            try (Connection remote = remote("race"); Statement query = remote.createStatement();
                 ResultSet rs = query.executeQuery("SELECT id FROM t")) {
                assertTrue(rs.next());
                assertEquals(7, rs.getInt(1));
            }
        } finally {
            TestDb.closeDatabase(url);
        }
        assertEquals(-1, SeonServer.port());
    }

    @Test
    @DisplayName("Opening a file database while it closes waits for the close instead of failing with 55006")
    void openDuringClose(@TempDir Path dir) throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "closing");
        SeonDriver.ParsedUrl target = SeonDriver.parseUrl(url);
        TestDb.connect(url).close();
        List<Future<SeonDatabase>> late = new CopyOnWriteArrayList<>();
        AtomicBoolean isStarted = new AtomicBoolean();
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterFlush".equals(point) && isStarted.compareAndSet(false, true)) {
                late.add(async(() -> TestDb.connect(url).unwrap(SeonConnection.class).getDatabase()));
                late.add(async(() -> DatabaseRegistry.getOrOpen(target.canonicalKey(), target.basePath())));
                late.forEach(CloseListenerTest::waitBriefly);
            }
        });

        // when
        try {
            TestDb.closeDatabase(url);
        } finally {
            SeonDatabase.crashHookForTest(null);
        }

        // then
        try {
            SeonDatabase byConnect = late.get(0).get(10, TimeUnit.SECONDS);
            assertSame(byConnect, late.get(1).get(10, TimeUnit.SECONDS));
            assertFalse(byConnect.isClosed());
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("Closing every database at JVM shutdown does not wait for a connect that never ends")
    void closeAllBesideStuckConnect() throws Exception {
        // given
        String url = TestDb.uniqueMemUrl();
        SeonDatabase database = TestDb.connect(url).unwrap(SeonConnection.class).getDatabase();
        CountDownLatch isConnecting = new CountDownLatch(1);
        CountDownLatch isReleased = new CountDownLatch(1);
        Future<Boolean> stuck = async(() -> DatabaseRegistry.connecting(database.getKey(), () -> {
            isConnecting.countDown();
            try {
                return isReleased.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                return false;
            }
        }));
        isConnecting.await();

        // when
        long start = System.nanoTime();
        DatabaseRegistry.closeAll();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        isReleased.countDown();

        // then
        assertTrue(stuck.get(10, TimeUnit.SECONDS));
        assertTrue(database.isClosed());
        assertTrue(elapsedMs < 10_000, "closed after " + elapsedMs + " ms");
    }

    @Test
    @DisplayName("Repeated closes under embedded connects and remote logins neither hang, fail a connect nor leave a server")
    void closeUnderLoad(@TempDir Path dir) throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "load");
        AtomicBoolean isStopped = new AtomicBoolean();
        Set<String> embeddedFailures = ConcurrentHashMap.newKeySet();
        List<Future<Void>> clients = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            clients.add(async(() -> {
                while (!isStopped.get()) {
                    try {
                        TestDb.connect(url + SERVER).close();
                    } catch (SQLException e) {
                        embeddedFailures.add(e.getSQLState() + " " + e.getMessage());
                    }
                }
                return null;
            }));
            clients.add(async(() -> {
                while (!isStopped.get()) {
                    if (SeonServer.port() > 0) {
                        try (Connection conn = remote("load"); Statement st = conn.createStatement()) {
                            st.execute("SELECT 1");
                        } catch (SQLException ignored) {
                        }
                    }
                }
                return null;
            }));
        }

        // when
        for (int i = 0; i < 40; i++) {
            Thread.sleep(20);
            TestDb.closeDatabase(url);
        }
        isStopped.set(true);
        for (Future<Void> client : clients) {
            client.get(20, TimeUnit.SECONDS);
        }
        TestDb.closeDatabase(url);

        // then
        assertEquals(Set.of(), embeddedFailures);
        assertEquals(-1, SeonServer.port());
    }
}
