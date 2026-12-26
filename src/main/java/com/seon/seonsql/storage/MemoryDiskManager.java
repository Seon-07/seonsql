package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class MemoryDiskManager implements DiskManager {
    private final List<byte[]> pages = new ArrayList<>();

    @Override
    public synchronized byte[] readPage(int pageId) {
        if (pageId < 0 || pageId >= pages.size()) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Invalid pageId: " + pageId);
        }
        return Arrays.copyOf(pages.get(pageId), PAGE_SIZE);
    }

    @Override
    public synchronized void writePage(int pageId, byte[] data) {
        if (data == null || data.length != PAGE_SIZE) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Page data must be exactly " + PAGE_SIZE + " bytes");
        }
        while (pages.size() <= pageId) {
            pages.add(new byte[PAGE_SIZE]);
        }
        pages.set(pageId, Arrays.copyOf(data, PAGE_SIZE));
    }

    @Override
    public synchronized int allocatePage() {
        int id = pages.size();
        pages.add(new byte[PAGE_SIZE]);
        return id;
    }

    @Override
    public synchronized int getTotalPageCount() {
        return pages.size();
    }

    public synchronized List<byte[]> snapshotPages() {
        List<byte[]> copy = new ArrayList<>(pages.size());
        for (byte[] p : pages) {
            copy.add(Arrays.copyOf(p, PAGE_SIZE));
        }
        return copy;
    }

    public synchronized void restorePages(List<byte[]> snapshot) {
        pages.clear();
        for (byte[] p : snapshot) {
            pages.add(Arrays.copyOf(p, PAGE_SIZE));
        }
    }

    @Override
    public void sync() {
    }

    @Override
    public synchronized void close() {
    }
}
