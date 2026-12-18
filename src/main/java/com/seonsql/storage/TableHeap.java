package com.seonsql.storage;

import com.seonsql.catalog.TableMetadata;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

public final class TableHeap {
    private final BufferPoolManager bufferPool;
    private final TableMetadata metadata;

    public TableHeap(BufferPoolManager bufferPool, TableMetadata metadata) {
        this.bufferPool = bufferPool;
        this.metadata = metadata;
    }

    public TableMetadata getMetadata() {
        return metadata;
    }

    public RecordId insert(byte[] recordBytes) {
        return insertLogical(recordBytes, null, null);
    }

    /**
     * Inserts a row using per-page frame synchronization.
     * When callbacks are provided, onPageInit fires before the new page is used and beforeSlotWrite fires
     * with the exact target (pageId, slotId) before mutating the SlottedPage so WAL-before-page-modify holds.
     */
    public RecordId insertLogical(
            byte[] recordBytes,
            IntConsumer onPageInit,
            BiConsumer<Integer, Integer> beforeSlotWrite
    ) {
        boolean overflow = recordBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(recordBytes) : -1;
        return insertPreAllocated(recordBytes, overflow, firstOverflowPageId, onPageInit, beforeSlotWrite);
    }

    public byte[] read(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            boolean isOverflow;
            int[] ptr = null;
            byte[] inline = null;
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    return null;
                }
                isOverflow = page.isOverflowSlot(rid.slotId());
                if (isOverflow) {
                    ptr = page.readOverflowPointer(rid.slotId());
                } else {
                    inline = page.readInline(rid.slotId());
                }
            }
            return isOverflow ? readOverflowChain(ptr[0], ptr[1]) : inline;
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
        }
    }

    public RecordId update(RecordId rid, byte[] newBytes) {
        boolean overflow = newBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(newBytes) : -1;

        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            boolean updatedInPlace;
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    bufferPool.unpinPage(rid.pageId(), false);
                    return null;
                }
                bufferPool.captureBeforeModify(rid.pageId(), frame.getData());
                updatedInPlace = overflow
                        ? page.updateOverflowPointer(rid.slotId(), firstOverflowPageId, newBytes.length)
                        : page.updateInline(rid.slotId(), newBytes);
                if (!updatedInPlace) {
                    page.deleteSlot(rid.slotId());
                }
            }
            bufferPool.unpinPage(rid.pageId(), true);
            if (updatedInPlace) {
                return rid;
            }
        } catch (RuntimeException e) {
            bufferPool.unpinPage(rid.pageId(), false);
            throw e;
        }
        return insertPreAllocated(newBytes, overflow, firstOverflowPageId, null, null);
    }

    private RecordId insertPreAllocated(
            byte[] recordBytes,
            boolean overflow,
            int firstOverflowPageId,
            IntConsumer onPageInit,
            BiConsumer<Integer, Integer> beforeSlotWrite
    ) {
        int needed = overflow ? SlottedPage.OVERFLOW_POINTER_SIZE : recordBytes.length;
        List<Integer> pages = metadata.getPageIds();
        for (int i = pages.size() - 1; i >= 0; i--) {
            int pageId = pages.get(i);
            BufferFrame frame = bufferPool.fetchPage(pageId);
            int slotId = -1;
            try {
                synchronized (frame) {
                    SlottedPage page = new SlottedPage(frame.getData());
                    if (page.canInsert(needed)) {
                        int candidateSlot = page.peekNextSlotId();
                        if (beforeSlotWrite != null) {
                            beforeSlotWrite.accept(pageId, candidateSlot);
                        } else {
                            bufferPool.captureBeforeModify(pageId, frame.getData());
                        }
                        slotId = overflow
                                ? page.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                                : page.insertInline(recordBytes);
                    }
                }
            } finally {
                bufferPool.unpinPage(pageId, slotId != -1);
            }
            if (slotId != -1) {
                return new RecordId(pageId, slotId);
            }
        }
        BufferFrame newFrame = bufferPool.newPage();
        int newPageId = newFrame.getPageId();
        boolean dirty = false;
        try {
            int slotId;
            synchronized (newFrame) {
                SlottedPage newPage = SlottedPage.init(newFrame.getData());
                if (onPageInit != null) {
                    onPageInit.accept(newPageId);
                }
                if (beforeSlotWrite != null) {
                    beforeSlotWrite.accept(newPageId, 0);
                }
                slotId = overflow
                        ? newPage.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                        : newPage.insertInline(recordBytes);
                dirty = true;
            }
            metadata.addPageId(newPageId);
            bufferPool.unpinPage(newPageId, true);
            return new RecordId(newPageId, slotId);
        } catch (RuntimeException e) {
            bufferPool.unpinPage(newPageId, dirty);
            throw e;
        }
    }

    public boolean delete(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            boolean deleted;
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    bufferPool.unpinPage(rid.pageId(), false);
                    return false;
                }
                bufferPool.captureBeforeModify(rid.pageId(), frame.getData());
                deleted = page.deleteSlot(rid.slotId());
            }
            bufferPool.unpinPage(rid.pageId(), deleted);
            return deleted;
        } catch (RuntimeException e) {
            bufferPool.unpinPage(rid.pageId(), false);
            throw e;
        }
    }

    /** Physically clears a slot without capturing a page before-image (used by logical undo and MVCC GC). */
    public boolean deletePhysical(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        boolean deleted = false;
        try {
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (page.isSlotAlive(rid.slotId())) {
                    deleted = page.deleteSlot(rid.slotId());
                }
            }
            return deleted;
        } finally {
            bufferPool.unpinPage(rid.pageId(), deleted);
        }
    }

    public List<HeapRow> scanAll() {
        List<HeapRow> results = new ArrayList<>();
        for (int pageId : metadata.getPageIds()) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            List<int[]> overflowPtrs = null;
            List<RecordId> overflowRids = null;
            try {
                synchronized (frame) {
                    SlottedPage page = new SlottedPage(frame.getData());
                    int slotCount = page.getSlotCount();
                    for (int slotId = 0; slotId < slotCount; slotId++) {
                        if (!page.isSlotAlive(slotId)) {
                            continue;
                        }
                        if (page.isOverflowSlot(slotId)) {
                            if (overflowPtrs == null) {
                                overflowPtrs = new ArrayList<>();
                                overflowRids = new ArrayList<>();
                            }
                            overflowPtrs.add(page.readOverflowPointer(slotId));
                            overflowRids.add(new RecordId(pageId, slotId));
                        } else {
                            results.add(new HeapRow(new RecordId(pageId, slotId), page.readInline(slotId)));
                        }
                    }
                }
            } finally {
                bufferPool.unpinPage(pageId, false);
            }
            if (overflowPtrs != null) {
                for (int i = 0; i < overflowPtrs.size(); i++) {
                    int[] ptr = overflowPtrs.get(i);
                    results.add(new HeapRow(overflowRids.get(i), readOverflowChain(ptr[0], ptr[1])));
                }
            }
        }
        return results;
    }

    public void compactAllPages() {
        for (int pageId : metadata.getPageIds()) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                synchronized (frame) {
                    bufferPool.captureBeforeModify(pageId, frame.getData());
                    SlottedPage page = new SlottedPage(frame.getData());
                    page.compact();
                }
                bufferPool.unpinPage(pageId, true);
            } catch (RuntimeException e) {
                bufferPool.unpinPage(pageId, false);
                throw e;
            }
        }
    }

    private int writeOverflowChain(byte[] recordBytes) {
        int chunkCount = (recordBytes.length + OverflowPage.MAX_CHUNK_SIZE - 1) / OverflowPage.MAX_CHUNK_SIZE;
        int nextPageId = -1;
        for (int c = chunkCount - 1; c >= 0; c--) {
            int offset = c * OverflowPage.MAX_CHUNK_SIZE;
            int len = Math.min(OverflowPage.MAX_CHUNK_SIZE, recordBytes.length - offset);
            BufferFrame frame = bufferPool.newPage();
            int pid = frame.getPageId();
            try {
                synchronized (frame) {
                    OverflowPage.init(frame.getData(), nextPageId, recordBytes, offset, len);
                }
                bufferPool.unpinPage(pid, true);
                nextPageId = pid;
            } catch (RuntimeException e) {
                bufferPool.unpinPage(pid, false);
                throw e;
            }
        }
        return nextPageId;
    }

    private byte[] readOverflowChain(int firstOverflowPageId, int totalLength) {
        byte[] result = new byte[totalLength];
        int written = 0;
        int currentPageId = firstOverflowPageId;
        while (currentPageId != -1 && written < totalLength) {
            BufferFrame frame = bufferPool.fetchPage(currentPageId);
            try {
                synchronized (frame) {
                    OverflowPage op = new OverflowPage(frame.getData());
                    int chunkLen = op.getChunkLength();
                    op.copyPayloadTo(result, written);
                    written += chunkLen;
                    currentPageId = op.getNextPageId();
                }
            } finally {
                bufferPool.unpinPage(frame.getPageId(), false);
            }
        }
        return result;
    }

    public record HeapRow(RecordId rid, byte[] data) {
    }
}
