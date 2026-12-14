package com.seonsql.storage;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;

public final class FileDiskManager implements DiskManager {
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
            this.channel = file.getChannel();
            this.totalPageCount = (int) (channel.size() / PAGE_SIZE);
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
            ByteBuffer buf = ByteBuffer.wrap(data);
            long offset = (long) pageId * PAGE_SIZE;
            while (buf.hasRemaining()) {
                int read = channel.read(buf, offset + buf.position());
                if (read < 0) {
                    break;
                }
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
            ByteBuffer buf = ByteBuffer.wrap(data);
            long offset = (long) pageId * PAGE_SIZE;
            while (buf.hasRemaining()) {
                channel.write(buf, offset + buf.position());
            }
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

    @Override
    public synchronized void sync() {
        try {
            if (channel.isOpen()) {
                channel.force(true);
            }
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to sync database file", e);
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (channel.isOpen()) {
                channel.force(true);
                channel.close();
            }
            file.close();
        } catch (IOException e) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Failed to close database file", e);
        }
    }
}
