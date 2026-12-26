package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;

public final class FileDiskManager implements DiskManager {
    private static final AtomicBoolean syncFaultForTest = new AtomicBoolean();

    private final RandomAccessFile file;
    private final FileChannel channel;
    private int totalPageCount;

    public FileDiskManager(Path dbFilePath) {
        try {
            Path parent = dbFilePath.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            this.file = new RandomAccessFile(dbFilePath.toFile(), "rw");
            // channel only for force(): its reads and writes would close the file when the caller is interrupted
            this.channel = file.getChannel();
            this.totalPageCount = (int) (file.length() / PAGE_SIZE);
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to open database file: " + dbFilePath, e);
        }
    }

    @Override
    public synchronized byte[] readPage(int pageId) {
        if (pageId < 0 || pageId >= totalPageCount) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Invalid pageId: " + pageId);
        }
        try {
            byte[] data = new byte[PAGE_SIZE];
            file.seek((long) pageId * PAGE_SIZE);
            int total = 0;
            while (total < PAGE_SIZE) {
                int read = file.read(data, total, PAGE_SIZE - total);
                if (read < 0) {
                    break;
                }
                total += read;
            }
            return data;
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to read page " + pageId, e);
        }
    }

    @Override
    public synchronized void writePage(int pageId, byte[] data) {
        if (data == null || data.length != PAGE_SIZE) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Page data must be exactly " + PAGE_SIZE + " bytes");
        }
        try {
            file.seek((long) pageId * PAGE_SIZE);
            file.write(data);
            if (pageId >= totalPageCount) {
                totalPageCount = pageId + 1;
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to write page " + pageId, e);
        }
    }

    @Override
    public synchronized int allocatePage() {
        int newPageId = totalPageCount;
        writePage(newPageId, new byte[PAGE_SIZE]);
        return newPageId;
    }

    @Override
    public synchronized int getTotalPageCount() {
        return totalPageCount;
    }

    public synchronized void copyTo(Path target) {
        try {
            Path parent = target.getParent();
            if (parent != null && !Files.exists(parent)) {
                Files.createDirectories(parent);
            }
            fsync();
            long length = (long) totalPageCount * PAGE_SIZE;
            file.seek(0L);
            try (java.io.OutputStream out = new java.io.BufferedOutputStream(Files.newOutputStream(target), 64 * 1024)) {
                byte[] buf = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int n = file.read(buf, 0, (int) Math.min(buf.length, remaining));
                    if (n < 0) {
                        break;
                    }
                    out.write(buf, 0, n);
                    remaining -= n;
                }
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to copy database file to snapshot: " + target, e);
        }
    }

    public synchronized void replaceFrom(Path source) {
        try {
            long newLen = Files.size(source);
            if (newLen % PAGE_SIZE != 0) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Corrupt snapshot file size: " + newLen);
            }
            file.seek(0L);
            file.setLength(newLen);
            try (java.io.InputStream in = new java.io.BufferedInputStream(Files.newInputStream(source), 64 * 1024)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n > 0) {
                        file.write(buf, 0, n);
                    }
                }
            }
            totalPageCount = (int) (newLen / PAGE_SIZE);
            fsync();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to restore database file from snapshot: " + source, e);
        }
    }

    @Override
    public synchronized void sync() {
        try {
            if (syncFaultForTest.getAndSet(false)) {
                throw new IOException("injected data file fsync failure");
            }
            if (channel.isOpen()) {
                fsync();
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to sync database file", e);
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (channel.isOpen()) {
                fsync();
                channel.close();
            }
            file.close();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to close database file", e);
        }
    }

    static void injectSyncFaultForTest(boolean isFailingNextSync) {
        syncFaultForTest.set(isFailingNextSync);
    }

    /** force() lowers a pending interrupt first: an interrupted force closes the channel and with it the data file. */
    private void fsync() throws IOException {
        boolean interrupted = Thread.interrupted();
        try {
            channel.force(true);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
