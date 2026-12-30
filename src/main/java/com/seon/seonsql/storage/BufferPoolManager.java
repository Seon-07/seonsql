package com.seon.seonsql.storage;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;

public final class BufferPoolManager {
    private final DiskManager diskManager;
    private final int poolSize;
    private final BufferFrame[] frames;
    /** Hash chains of the frames that hold a page; read without a lock, changed only under that of the pool. */
    private final AtomicReferenceArray<BufferFrame> chains;
    private int clockHand = 0;
    private volatile PageWriteListener listener;
    /** Null until several threads read a table at a time. */
    private SpareReaders spareReaders;

    public BufferPoolManager(DiskManager diskManager, int poolSize) {
        this.diskManager = diskManager;
        this.poolSize = poolSize;
        this.frames = new BufferFrame[poolSize];
        this.chains = new AtomicReferenceArray<>(Integer.highestOneBit(poolSize));
        for (int i = 0; i < poolSize; i++) {
            this.frames[i] = new BufferFrame();
        }
    }

    public void setPageWriteListener(PageWriteListener listener) {
        this.listener = listener;
    }

    synchronized SpareReaders spareReaders() {
        if (spareReaders == null) {
            spareReaders = new SpareReaders();
        }
        return spareReaders;
    }

    public int getPoolSize() {
        return poolSize;
    }

    public int getCachedPageCount() {
        int count = 0;
        for (BufferFrame frame : frames) {
            count += frame.getPageId() == -1 ? 0 : 1;
        }
        return count;
    }

    /**
     * Takes no lock.
     * @return the pinned frame of a page that is in memory already, or null; rarely also while its chain changes
     */
    public BufferFrame fetchIfCached(int pageId) {
        for (BufferFrame frame = chains.get(chainOf(pageId)); frame != null; frame = frame.next) {
            if (frame.tryPin(pageId)) {
                return frame;
            }
        }
        return null;
    }

    public BufferFrame fetchPage(int pageId) {
        BufferFrame cached = fetchIfCached(pageId);
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            // chains change only under this lock, so now the answer is certain
            cached = fetchIfCached(pageId);
            // read first: a failure must not cost another page its frame
            return cached != null ? cached : replaceVictim(pageId, diskManager.readPage(pageId), false);
        }
    }

    public BufferFrame newPage() {
        BufferFrame victim;
        int newPageId;
        synchronized (this) {
            newPageId = diskManager.allocatePage();
            victim = replaceVictim(newPageId, new byte[DiskManager.PAGE_SIZE], true);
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

    /** Takes no lock, so it may run while the content of a page is locked. */
    public void unpinPage(int pageId, boolean isDirty) {
        for (BufferFrame frame = chains.get(chainOf(pageId)); frame != null; frame = frame.next) {
            if (frame.unpin(pageId, isDirty)) {
                return;
            }
        }
        // a change of the chain can hide the frame, but the pin keeps the page in it
        for (BufferFrame frame : frames) {
            if (frame.unpin(pageId, isDirty)) {
                return;
            }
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
        for (BufferFrame frame = chains.get(chainOf(pageId)); frame != null; frame = frame.next) {
            if (frame.getPageId() == pageId && writeIfDirty(frame)) {
                frame.endWrite();
            }
        }
    }

    public synchronized void flushAll() {
        PageWriteListener l = listener;
        if (l != null) {
            l.beforeFlushAll();
        }
        List<BufferFrame> written = new ArrayList<>();
        for (BufferFrame frame : frames) {
            if (writeIfDirty(frame)) {
                written.add(frame);
            }
        }
        // a page stays dirty until the fsync succeeds, so a failed sync never passes for a flushed page
        diskManager.sync();
        for (BufferFrame frame : written) {
            frame.endWrite();
        }
    }

    public synchronized void clear() {
        for (int i = 0; i < chains.length(); i++) {
            chains.set(i, null);
        }
        clockHand = 0;
        for (BufferFrame frame : frames) {
            frame.clear();
        }
    }

    public DiskManager getDiskManager() {
        return diskManager;
    }

    private int chainOf(int pageId) {
        return pageId & chains.length() - 1;
    }

    private BufferFrame replaceVictim(int pageId, byte[] data, boolean isDirty) {
        BufferFrame victim = claimVictim();
        boolean isClean = false;
        try {
            if (writeIfDirty(victim)) {
                victim.endWrite();
            }
            isClean = true;
        } finally {
            if (!isClean) {
                victim.unclaim();
            }
        }
        if (victim.getPageId() != -1) {
            int chain = chainOf(victim.getPageId());
            BufferFrame before = null;
            for (BufferFrame frame = chains.get(chain); frame != victim; frame = frame.next) {
                before = frame;
            }
            if (before == null) {
                chains.set(chain, victim.next);
            } else {
                before.next = victim.next;
            }
        }
        victim.hold(pageId, data, isDirty);
        victim.next = chains.get(chainOf(pageId));
        chains.set(chainOf(pageId), victim);
        return victim;
    }

    private BufferFrame claimVictim() {
        long start = System.nanoTime();
        while (true) {
            for (int i = 0; i < poolSize * 2; i++) {
                BufferFrame current = frames[clockHand];
                clockHand = (clockHand + 1) % poolSize;
                if (current.tryClaim()) {
                    return current;
                }
            }
            // pins come and go while the hand moves, so one round does not prove that no frame is free
            if (System.nanoTime() - start > 100_000_000L) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, "All buffer frames are pinned");
            }
            LockSupport.parkNanos(20_000L);
        }
    }

    /** @return true when the page was written; it stays dirty until endWrite, so also when the write fails */
    private boolean writeIfDirty(BufferFrame frame) {
        int pageId = frame.getPageId();
        if (!frame.isDirty() || pageId == -1) {
            return false;
        }
        PageWriteListener l = listener;
        if (l != null) {
            l.beforePageFlush(pageId);
        }
        frame.beginWrite();
        byte[] snapshot;
        synchronized (frame) {
            snapshot = frame.getData().clone();
        }
        diskManager.writePage(pageId, snapshot);
        return true;
    }
}
