package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.support.ChildDatabase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(120)
class DatabaseFileLockTest {
    private static final String REFUSED = "REFUSED 55006";

    @TempDir
    Path dir;

    @AfterEach
    void tearDown() {
        Thread.interrupted();
    }

    @Test
    @DisplayName("Refused acquires in the same JVM leave the first lock in place for other processes")
    void refusedAcquireKeepsFirstLock() throws Exception {
        // given
        Path base = dir.resolve("db");
        DatabaseFileLock lock = DatabaseFileLock.acquire(base);

        // when
        SeonSqlException first = assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));
        SeonSqlException second = assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));
        String whileHeld = ChildDatabase.tryOpen(base);
        lock.close();
        String afterClose = ChildDatabase.tryOpen(base);

        // then
        assertEquals(SqlState.DATABASE_IN_USE, first.getSqlState());
        assertEquals(SqlState.DATABASE_IN_USE, second.getSqlState());
        assertTrue(first.getMessage().contains("another instance of this JVM"), first.getMessage());
        assertTrue(whileHeld.startsWith(REFUSED), whileHeld);
        assertTrue(whileHeld.contains("pid " + ProcessHandle.current().pid() + ")"), whileHeld);
        assertEquals("OPENED", afterClose);
        assertTrue(Files.exists(dir.resolve("db.lock")), "the lock file must stay after a close");
    }

    @Test
    @DisplayName("The same database reached through a symbolic link is refused")
    void symbolicLinkIsTheSameDatabase() throws Exception {
        // given
        Path real = Files.createDirectory(dir.resolve("real"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), real);

        // when
        try (DatabaseFileLock ignored = DatabaseFileLock.acquire(real.resolve("db"))) {
            SeonSqlException refused = assertThrows(SeonSqlException.class,
                    () -> DatabaseFileLock.acquire(link.resolve("db")));

            // then
            assertEquals(SqlState.DATABASE_IN_USE, refused.getSqlState());
        }
    }

    @Test
    @DisplayName("Closing a lock twice does not give up the lock a later instance took")
    void secondCloseDoesNotReleaseNewerLock() {
        // given
        Path base = dir.resolve("db");
        DatabaseFileLock old = DatabaseFileLock.acquire(base);
        old.close();

        // when
        try (DatabaseFileLock ignored = DatabaseFileLock.acquire(base)) {
            old.close();

            // then
            assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));
        }
    }

    @Test
    @DisplayName("A pending interrupt survives acquire and close and breaks neither")
    void interruptFlagIsKept() throws Exception {
        // given
        Path base = dir.resolve("db");
        Thread.currentThread().interrupt();

        // when
        DatabaseFileLock lock = DatabaseFileLock.acquire(base);
        boolean keptByAcquire = Thread.interrupted();
        String whileHeld = ChildDatabase.tryOpen(base);
        Thread.currentThread().interrupt();
        lock.close();
        boolean keptByClose = Thread.interrupted();

        // then
        assertTrue(keptByAcquire);
        assertTrue(whileHeld.startsWith(REFUSED), whileHeld);
        assertTrue(keptByClose);
        assertEquals("OPENED", ChildDatabase.tryOpen(base));
    }

    @Test
    @DisplayName("A lock file that cannot be opened is HY000 on every attempt, not a database in use")
    void unusableLockFileIsInternalError() throws Exception {
        // given
        Path base = dir.resolve("db");
        Files.createDirectory(dir.resolve("db.lock"));

        // when
        SeonSqlException first = assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));
        SeonSqlException second = assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));

        // then
        assertEquals(SqlState.INTERNAL_ERROR, first.getSqlState());
        assertEquals(SqlState.INTERNAL_ERROR, second.getSqlState());
    }

    @Test
    @DisplayName("An instance in another class loader is refused without dropping the lock, and may take over after the close")
    void otherClassLoaderIsRefusedWithoutDroppingLock() throws Exception {
        // given
        Path base = dir.resolve("db");
        URL classes = DatabaseFileLock.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new URLClassLoader(new URL[] {classes}, ClassLoader.getPlatformClassLoader())) {
            Method foreignAcquire = loader.loadClass(DatabaseFileLock.class.getName()).getMethod("acquire", Path.class);
            DatabaseFileLock lock = DatabaseFileLock.acquire(base);

            // when
            Throwable first = assertThrows(InvocationTargetException.class, () -> foreignAcquire.invoke(null, base)).getCause();
            Throwable second = assertThrows(InvocationTargetException.class, () -> foreignAcquire.invoke(null, base)).getCause();
            String afterRefusals = ChildDatabase.tryOpen(base);
            lock.close();
            AutoCloseable foreignLock = (AutoCloseable) foreignAcquire.invoke(null, base);
            SeonSqlException ownRefusal = assertThrows(SeonSqlException.class, () -> DatabaseFileLock.acquire(base));
            String whileForeignHolds = ChildDatabase.tryOpen(base);
            foreignLock.close();

            // then
            assertTrue(first.getMessage().contains("different class loader"), first.getMessage());
            assertTrue(second.getMessage().contains("different class loader"), second.getMessage());
            assertTrue(afterRefusals.startsWith(REFUSED), afterRefusals);
            assertEquals(SqlState.DATABASE_IN_USE, ownRefusal.getSqlState());
            assertTrue(whileForeignHolds.startsWith(REFUSED), whileForeignHolds);
            DatabaseFileLock.acquire(base).close();
            assertEquals("OPENED", ChildDatabase.tryOpen(base));
        }
    }
}
