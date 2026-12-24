package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Cross-process lock of one file database, held on {@code <basePath>.lock}; the file outlives the lock. */
public final class DatabaseFileLock implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(DatabaseFileLock.class.getName());
    // far behind the PID text, which other processes must be able to read even where locks are mandatory (Windows)
    private static final long LOCK_POSITION = 1L << 30;
    // POSIX drops every lock a process has on a file once it closes any descriptor of it, so a held file is never reopened
    private static final Set<Object> HELD = new HashSet<>();
    // descriptors of files another class loader of this JVM has locked; a retry reuses them instead of opening more
    private static final Map<Object, RandomAccessFile> KEPT_OPEN = new HashMap<>();

    private final Path lockPath;
    private final Object fileIdentity;
    private final RandomAccessFile file;
    private final FileLock lock;
    private boolean closed;

    private DatabaseFileLock(Path lockPath, Object fileIdentity, RandomAccessFile file, FileLock lock) {
        this.lockPath = lockPath;
        this.fileIdentity = fileIdentity;
        this.file = file;
        this.lock = lock;
    }

    /**
     * Never waits for the current holder.
     * @throws SeonSqlException DATABASE_IN_USE when another process or instance has the database open
     */
    public static DatabaseFileLock acquire(Path basePath) {
        Path lockPath = Path.of(basePath + ".lock");
        boolean interrupted = Thread.interrupted();
        try {
            // also covers createFile, whose short-lived descriptor must not overlap a lock taken by another thread
            synchronized (HELD) {
                Path parent = lockPath.getParent();
                if (parent != null && !Files.exists(parent)) {
                    Files.createDirectories(parent);
                }
                try {
                    Files.createFile(lockPath);
                } catch (FileAlreadyExistsException ignored) {
                }
                Object fileKey = Files.readAttributes(lockPath, BasicFileAttributes.class).fileKey();
                Object fileIdentity = fileKey != null ? fileKey : lockPath.toRealPath();
                if (!HELD.add(fileIdentity)) {
                    throw new SeonSqlException(SqlState.DATABASE_IN_USE,
                            "Database " + basePath + " is already open in another instance of this JVM");
                }
                RandomAccessFile file = KEPT_OPEN.remove(fileIdentity);
                try {
                    if (file == null) {
                        file = new RandomAccessFile(lockPath.toFile(), "rw");
                    }
                    FileLock lock;
                    try {
                        lock = file.getChannel().tryLock(LOCK_POSITION, 1, false);
                    } catch (OverlappingFileLockException e) {
                        KEPT_OPEN.put(fileIdentity, file);
                        file = null;
                        throw new SeonSqlException(SqlState.DATABASE_IN_USE, "Database " + basePath
                                + " is already open in another instance of this JVM (different class loader)", e);
                    }
                    file.seek(0);
                    if (lock == null) {
                        String pid = file.readLine();
                        throw new SeonSqlException(SqlState.DATABASE_IN_USE, "Database " + basePath
                                + " is in use by another process (pid " + (pid == null ? "unknown" : pid) + ")");
                    }
                    try {
                        file.write((ProcessHandle.current().pid() + "\n").getBytes(StandardCharsets.US_ASCII));
                    } catch (IOException e) {
                        LOG.log(System.Logger.Level.WARNING, "Could not record the PID in " + lockPath, e);
                    }
                    return new DatabaseFileLock(lockPath, fileIdentity, file, lock);
                } catch (IOException | RuntimeException | Error e) {
                    HELD.remove(fileIdentity);
                    if (file != null) {
                        try {
                            file.close();
                        } catch (IOException closeFailure) {
                            e.addSuppressed(closeFailure);
                        }
                    }
                    throw e;
                }
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to lock database file: " + lockPath, e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        boolean interrupted = Thread.interrupted();
        try {
            synchronized (HELD) {
                if (closed) {
                    return;
                }
                closed = true;
                try {
                    try {
                        lock.release();
                    } finally {
                        file.close();
                    }
                } finally {
                    HELD.remove(fileIdentity);
                }
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to release database lock file: " + lockPath, e);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
