package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.ChildDatabase;
import com.seon.seonsql.support.TestDb;
import com.seon.seonsql.tx.Transaction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLNonTransientConnectionException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static com.seon.seonsql.engine.EngineTestSupport.autocommit;
import static com.seon.seonsql.engine.EngineTestSupport.exec;
import static com.seon.seonsql.engine.EngineTestSupport.rows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class DatabaseLockTest {
    private static final String REFUSED = "REFUSED 55006";

    @TempDir
    Path dir;

    private final List<SeonDatabase> opened = new ArrayList<>();

    @AfterEach
    void tearDown() {
        SeonDatabase.crashHookForTest(null);
        for (SeonDatabase db : opened) {
            db.close();
        }
    }

    @Test
    @DisplayName("Another process is refused with 55006 and our PID while the database is open, and may open it after the close")
    void otherProcessIsRefusedWhileOpen() throws Exception {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");

        // when
        String whileOpen = ChildDatabase.tryOpen(base());
        autocommit(db, "INSERT INTO t (id) VALUES (1)");
        db.close();
        String afterClose = ChildDatabase.tryOpen(base());

        // then
        assertTrue(whileOpen.startsWith(REFUSED), whileOpen);
        assertTrue(whileOpen.contains("pid " + ProcessHandle.current().pid() + ")"), whileOpen);
        assertEquals("OPENED", afterClose);
        assertEquals(List.of("1"), rows(open(), "SELECT id FROM t"));
    }

    @Test
    @DisplayName("A connection is refused while another process has the database open and works again once that process is killed")
    void killedProcessReleasesDatabase() throws Exception {
        // given
        String url = TestDb.fileUrl(dir, "db");
        try (ChildDatabase child = ChildDatabase.open(base(),
                "CREATE TABLE t (id INT PRIMARY KEY)", "INSERT INTO t (id) VALUES (7)")) {
            assertEquals("OPENED", child.outcome());

            // when
            SQLNonTransientConnectionException refused = assertThrows(SQLNonTransientConnectionException.class,
                    () -> TestDb.connect(url));
            child.kill();

            // then
            assertEquals("55006", refused.getSQLState());
            assertTrue(refused.getMessage().contains("pid " + child.pid() + ")"), refused.getMessage());
            try (Connection conn = TestDb.connect(url); Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id FROM t")) {
                assertTrue(rs.next());
                assertEquals(7, rs.getInt(1));
            }
        } finally {
            TestDb.closeDatabase(url);
        }
    }

    @Test
    @DisplayName("A second open in the same JVM is refused and leaves the first instance usable and locked")
    void secondInstanceIsRefused() throws Exception {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");

        // when
        SeonSqlException refused = assertThrows(SeonSqlException.class, this::open);
        autocommit(db, "INSERT INTO t (id) VALUES (1)");
        String otherProcess = ChildDatabase.tryOpen(base());

        // then
        assertEquals(SqlState.DATABASE_IN_USE, refused.getSqlState());
        assertEquals(List.of("1"), rows(db, "SELECT id FROM t"));
        assertTrue(otherProcess.startsWith(REFUSED), otherProcess);
    }

    @Test
    @DisplayName("An open that fails on the data file gives the lock back")
    void failedDataFileOpenReleasesLock() throws Exception {
        // given
        Path dataFile = Files.createDirectory(dir.resolve("db.db"));

        // when
        SeonSqlException failed = assertThrows(SeonSqlException.class, this::open);
        Files.delete(dataFile);
        String otherProcess = ChildDatabase.tryOpen(base());

        // then
        assertEquals(SqlState.INTERNAL_ERROR, failed.getSqlState());
        assertEquals("OPENED", otherProcess);
        autocommit(open(), "CREATE TABLE t (id INT PRIMARY KEY)");
    }

    @Test
    @DisplayName("An Error during recovery gives the lock back, so the next open recovers the data")
    void errorDuringRecoveryReleasesLock() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO t (id) VALUES (1)");
        db.simulateCrashForTest();
        SeonDatabase.crashHookForTest(point -> {
            if ("recovery.afterPages".equals(point)) {
                throw new StackOverflowError("injected");
            }
        });

        // when
        assertThrows(StackOverflowError.class, this::open);
        SeonDatabase.crashHookForTest(null);

        // then
        assertEquals(List.of("1"), rows(open(), "SELECT id FROM t"));
    }

    @Test
    @DisplayName("A failure while the checkpoint after recovery runs gives the lock back")
    void failureAfterRecoveryReleasesLock() {
        // given
        SeonDatabase db = open();
        autocommit(db, "CREATE TABLE t (id INT PRIMARY KEY)");
        autocommit(db, "INSERT INTO t (id) VALUES (1)");
        db.simulateCrashForTest();
        SeonDatabase.crashHookForTest(point -> {
            if ("checkpoint.afterFlush".equals(point)) {
                throw new IllegalStateException("injected");
            }
        });

        // when
        assertThrows(IllegalStateException.class, this::open);
        SeonDatabase.crashHookForTest(null);

        // then
        assertEquals(List.of("1"), rows(open(), "SELECT id FROM t"));
    }

    @Test
    @DisplayName("Reopening a poisoned database through the registry hands the lock over to the new instance")
    void poisonedReopenKeepsDatabaseLocked() throws Exception {
        // given
        String key = "lock-poison-" + dir.getFileName();
        SeonDatabase poisoned = DatabaseRegistry.getOrOpen(key, base());
        try {
            autocommit(poisoned, "CREATE TABLE t (id INT PRIMARY KEY)");
            autocommit(poisoned, "INSERT INTO t (id) VALUES (1)");
            Transaction tx = poisoned.beginTransaction();
            exec(poisoned, tx, "INSERT INTO t (id) VALUES (2)");
            SeonDatabase.crashHookForTest(point -> {
                if ("restore.begin".equals(point)) {
                    throw new IllegalStateException("injected restore failure");
                }
            });
            assertThrows(IllegalStateException.class, () -> poisoned.rollback(tx));
            SeonDatabase.crashHookForTest(null);
            assertTrue(poisoned.isPoisoned());

            // when
            SeonDatabase reopened = DatabaseRegistry.getOrOpen(key, base());
            String whileReopened = ChildDatabase.tryOpen(base());

            // then
            assertNotSame(poisoned, reopened);
            assertEquals(List.of("1"), rows(reopened, "SELECT id FROM t"));
            assertTrue(whileReopened.startsWith(REFUSED), whileReopened);
        } finally {
            DatabaseRegistry.closeAndRemove(key);
        }
        assertEquals("OPENED", ChildDatabase.tryOpen(base()));
    }

    private Path base() {
        return dir.resolve("db");
    }

    private SeonDatabase open() {
        SeonDatabase db = new SeonDatabase("lock", base(), 16);
        opened.add(db);
        return db;
    }
}
