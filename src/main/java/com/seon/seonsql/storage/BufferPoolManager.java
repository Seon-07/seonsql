package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class BufferPoolManager {
    private final DiskManager diskManager;
    private final int poolSize;
    private final BufferFrame[] frames;
    private final Map<Integer, Integer> pageTable;
    private int clockHand = 0;
    private volatile PageWriteListener listener;

    public BufferPoolManager(DiskManager diskManager, int poolSize) {
        this.diskManager = diskManager;
        this.poolSize = poolSize;
        this.frames = new BufferFrame[poolSize];
        this.pageTable = new HashMap<>();
        for (int i = 0; i < poolSize; i++) {
            this.frames[i] = new BufferFrame();
        }
    }

    public void setPageWriteListener(PageWriteListener listener) {
        this.listener = listener;
    }

    public int getPoolSize() {
        return poolSize;
    }

    public synchronized int getCachedPageCount() {
        return pageTable.size();
    }

    /** @return the pinned frame of a page that is in memory already, or null */
    public synchronized BufferFrame fetchIfCached(int pageId) {
        Integer frameIndex = pageTable.get(pageId);
        if (frameIndex == null) {
            return null;
        }
        BufferFrame frame = frames[frameIndex];
        frame.pin();
        frame.setReferenced(true);
        return frame;
    }

    public synchronized BufferFrame fetchPage(int pageId) {
        BufferFrame cached = fetchIfCached(pageId);
        if (cached != null) {
            return cached;
        }
        // read first: a failure must not cost another page its frame
        return replaceVictim(pageId, diskManager.readPage(pageId));
    }

    public BufferFrame newPage() {
        BufferFrame victim;
        int newPageId;
        synchronized (this) {
            newPageId = diskManager.allocatePage();
            victim = replaceVictim(newPageId, new byte[DiskManager.PAGE_SIZE]);
            victim.setDirty(true);
        }
        PageWriteListener l = listener;
        if (l != null) {
            try {
                l.onPageAllocated(newPageId);
            } catch (RuntimeException e) {
                unpinPage(newPageId, true);
                throw e;
            }
        }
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

    /** Reports the current content of a pinned page as its before-image if the active writer has not captured it. */
    public void captureBeforeModify(int pageId, byte[] liveData) {
        PageWriteListener l = listener;
        if (l != null && l.needsBeforeImage(pageId)) {
            l.beforePageModify(pageId, liveData.clone());
        }
    }

    /** Overwrites a page with an earlier image without reporting it as a new modification. */
    public void restorePage(int pageId, byte[] image) {
        BufferFrame frame = fetchPage(pageId);
        try {
            synchronized (frame) {
                System.arraycopy(image, 0, frame.getData(), 0, DiskManager.PAGE_SIZE);
            }
        } finally {
            unpinPage(pageId, true);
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
        PageWriteListener l = listener;
        if (l != null) {
            l.beforeFlushAll();
        }
        List<BufferFrame> written = new ArrayList<>();
        for (BufferFrame frame : frames) {
            if (frame.isDirty() && frame.getPageId() != -1) {
                if (l != null) {
                    l.beforePageFlush(frame.getPageId());
                }
                byte[] snapshot;
                synchronized (frame) {
                    snapshot = frame.getData().clone();
                }
                diskManager.writePage(frame.getPageId(), snapshot);
                written.add(frame);
            }
        }
        // a page stays dirty until the fsync succeeds, so a failed sync never passes for a flushed page
        diskManager.sync();
        for (BufferFrame frame : written) {
            frame.setDirty(false);
        }
    }

    public synchronized void clear() {
        pageTable.clear();
        clockHand = 0;
        for (BufferFrame frame : frames) {
            frame.reset();
            frame.setData(null);
        }
    }

    public DiskManager getDiskManager() {
        return diskManager;
    }

    private BufferFrame replaceVictim(int pageId, byte[] data) {
        int victimIdx = findVictimFrame();
        BufferFrame victim = frames[victimIdx];
        flushIfDirty(victim);
        if (victim.getPageId() != -1) {
            pageTable.remove(victim.getPageId());
        }
        victim.reset();
        victim.setPageId(pageId);
        victim.setData(data);
        victim.pin();
        victim.setReferenced(true);
        pageTable.put(pageId, victimIdx);
        return victim;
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
            PageWriteListener l = listener;
            if (l != null) {
                l.beforePageFlush(frame.getPageId());
            }
            byte[] snapshot;
            synchronized (frame) {
                snapshot = frame.getData().clone();
            }
            diskManager.writePage(frame.getPageId(), snapshot);
            frame.setDirty(false);
        }
    }
}
