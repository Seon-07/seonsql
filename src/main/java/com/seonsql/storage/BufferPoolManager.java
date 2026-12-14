package com.seonsql.storage;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;

import java.util.HashMap;
import java.util.Map;

public final class BufferPoolManager {
    private final DiskManager diskManager;
    private final int poolSize;
    private final BufferFrame[] frames;
    private final Map<Integer, Integer> pageTable;
    private int clockHand = 0;

    public BufferPoolManager(DiskManager diskManager, int poolSize) {
        this.diskManager = diskManager;
        this.poolSize = poolSize;
        this.frames = new BufferFrame[poolSize];
        this.pageTable = new HashMap<>(poolSize * 2);
        for (int i = 0; i < poolSize; i++) {
            this.frames[i] = new BufferFrame();
        }
    }

    public synchronized BufferFrame fetchPage(int pageId) {
        Integer frameIndex = pageTable.get(pageId);
        if (frameIndex != null) {
            BufferFrame frame = frames[frameIndex];
            frame.pin();
            frame.setReferenced(true);
            return frame;
        }
        int victimIdx = findVictimFrame();
        BufferFrame victim = frames[victimIdx];
        flushIfDirty(victim);
        if (victim.getPageId() != -1) {
            pageTable.remove(victim.getPageId());
        }
        byte[] data = diskManager.readPage(pageId);
        victim.reset();
        victim.setPageId(pageId);
        victim.setData(data);
        victim.pin();
        victim.setReferenced(true);
        pageTable.put(pageId, victimIdx);
        return victim;
    }

    public synchronized BufferFrame newPage() {
        int newPageId = diskManager.allocatePage();
        int victimIdx = findVictimFrame();
        BufferFrame victim = frames[victimIdx];
        flushIfDirty(victim);
        if (victim.getPageId() != -1) {
            pageTable.remove(victim.getPageId());
        }
        victim.reset();
        victim.setPageId(newPageId);
        victim.setData(new byte[DiskManager.PAGE_SIZE]);
        victim.setDirty(true);
        victim.pin();
        victim.setReferenced(true);
        pageTable.put(newPageId, victimIdx);
        return victim;
    }

    public synchronized void unpinPage(int pageId, boolean isDirty) {
        Integer frameIndex = pageTable.get(pageId);
        if (frameIndex == null) {
            return;
        }
        BufferFrame frame = frames[frameIndex];
        frame.unpin();
        if (isDirty) {
            frame.setDirty(true);
        }
    }

    public synchronized void flushPage(int pageId) {
        Integer frameIndex = pageTable.get(pageId);
        if (frameIndex == null) {
            return;
        }
        flushIfDirty(frames[frameIndex]);
    }

    public synchronized void flushAll() {
        for (BufferFrame frame : frames) {
            flushIfDirty(frame);
        }
        diskManager.sync();
    }

    public synchronized void clear() {
        pageTable.clear();
        clockHand = 0;
        for (BufferFrame frame : frames) {
            frame.reset();
            frame.setData(new byte[DiskManager.PAGE_SIZE]);
        }
    }

    public DiskManager getDiskManager() {
        return diskManager;
    }

    private int findVictimFrame() {
        int scanned = 0;
        while (scanned < poolSize * 2) {
            BufferFrame current = frames[clockHand];
            if (current.getPinCount() == 0) {
                if (current.isReferenced()) {
                    current.setReferenced(false);
                } else {
                    int idx = clockHand;
                    clockHand = (clockHand + 1) % poolSize;
                    return idx;
                }
            }
            clockHand = (clockHand + 1) % poolSize;
            scanned++;
        }
        throw new SeonSqlException(SqlState.INTERNAL_ERROR, "All buffer frames are pinned");
    }

    private void flushIfDirty(BufferFrame frame) {
        if (frame.isDirty() && frame.getPageId() != -1) {
            diskManager.writePage(frame.getPageId(), frame.getData());
            frame.setDirty(false);
        }
    }
}
