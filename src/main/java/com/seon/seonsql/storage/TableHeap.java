package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.IntConsumer;

public final class TableHeap {
    /** Pages one insert looks at before it opens a new one: the last page, then pages remembered to have room. */
    private static final int MAX_PAGES_PER_INSERT = 4;

    private final BufferPoolManager bufferPool;
    private final TableMetadata metadata;
    private final FreeSpaceHints freeSpace;

    public TableHeap(BufferPoolManager bufferPool, TableMetadata metadata) {
        this(bufferPool, metadata, new FreeSpaceHints());
    }

    private TableHeap(BufferPoolManager bufferPool, TableMetadata metadata, FreeSpaceHints freeSpace) {
        this.bufferPool = bufferPool;
        this.metadata = metadata;
        this.freeSpace = freeSpace;
    }

    /** @return a heap over an earlier definition of the same table that still knows which pages have room */
    public TableHeap withMetadata(TableMetadata restored) {
        return new TableHeap(bufferPool, restored, freeSpace);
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
                    trackFreeSpace(rid.pageId(), page);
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
        int pageId = metadata.lastPageId();
        for (int checked = 0; pageId != -1 && checked < MAX_PAGES_PER_INSERT; checked++) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            int slotId = -1;
            try {
                synchronized (frame) {
                    SlottedPage page = new SlottedPage(frame.getData());
                    // a rollback may have dropped the page from the table since it was picked
                    if (page.canInsert(needed) && metadata.hasPageId(pageId)) {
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
                    // rows that keep fitting into the last page need no hint until it refuses one
                    if (checked > 0 || slotId == -1) {
                        trackFreeSpace(pageId, page);
                    }
                }
            } finally {
                bufferPool.unpinPage(pageId, slotId != -1);
            }
            if (slotId != -1) {
                return new RecordId(pageId, slotId);
            }
            pageId = freeSpace.findPage(needed);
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
                metadata.addPageId(newPageId);
                // now, because it may stop being the last page before it ever refuses a row
                trackFreeSpace(newPageId, newPage);
            }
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
                trackFreeSpace(rid.pageId(), page);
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
                    trackFreeSpace(rid.pageId(), page);
                }
            }
            return deleted;
        } finally {
            bufferPool.unpinPage(rid.pageId(), deleted);
        }
    }

    /** Must run while the caller holds the lock of the page, so the last change of a page is also its last record. */
    private void trackFreeSpace(int pageId, SlottedPage page) {
        freeSpace.record(pageId, metadata.hasPageId(pageId) ? page.getInsertableBytes() : 0);
    }

    /** Stops inserts from looking at a page that was dropped from the table. */
    public void forgetFreeSpace(int pageId) {
        freeSpace.record(pageId, 0);
    }

    public List<HeapRow> scanAll() {
        return scanAll(false);
    }

    /** @param isFreeSpaceRefreshed true to learn the room of every page anew, as after opening or restored pages */
    public List<HeapRow> scanAll(boolean isFreeSpaceRefreshed) {
        if (isFreeSpaceRefreshed) {
            freeSpace.clear();
        }
        List<HeapRow> results = new ArrayList<>();
        for (int pageId : metadata.getPageIds()) {
            scanPage(pageId, isFreeSpaceRefreshed, results);
        }
        return results;
    }

    public List<HeapRow> scanPage(int pageId) {
        List<HeapRow> results = new ArrayList<>();
        scanPage(pageId, false, results);
        return results;
    }

    private void scanPage(int pageId, boolean isFreeSpaceRefreshed, List<HeapRow> results) {
        BufferFrame frame = bufferPool.fetchPage(pageId);
        List<int[]> overflowPtrs = null;
        List<RecordId> overflowRids = null;
        try {
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (isFreeSpaceRefreshed) {
                    trackFreeSpace(pageId, page);
                }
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

    /** Reads rows in the order of rids without those gone from their slot; neighbours on one page share one access. */
    public List<HeapRow> readAll(List<RecordId> rids) {
        List<HeapRow> rows = new ArrayList<>(rids.size());
        int next = 0;
        while (next < rids.size()) {
            next = readNeighbours(rids, next, rows);
        }
        return rows;
    }

    /** @return the position of the first rid after from that is on another page */
    private int readNeighbours(List<RecordId> rids, int from, List<HeapRow> rows) {
        int pageId = rids.get(from).pageId();
        int next = from;
        List<int[]> overflows = null;
        BufferFrame frame = bufferPool.fetchPage(pageId);
        try {
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                for (; next < rids.size() && rids.get(next).pageId() == pageId; next++) {
                    RecordId rid = rids.get(next);
                    if (!page.isSlotAlive(rid.slotId())) {
                        continue;
                    }
                    if (page.isOverflowSlot(rid.slotId())) {
                        int[] ptr = page.readOverflowPointer(rid.slotId());
                        overflows = overflows == null ? new ArrayList<>() : overflows;
                        overflows.add(new int[]{rows.size(), ptr[0], ptr[1]});
                        rows.add(new HeapRow(rid, null));
                    } else {
                        rows.add(new HeapRow(rid, page.readInline(rid.slotId())));
                    }
                }
            }
            for (int i = 0; overflows != null && i < overflows.size(); i++) {
                int[] overflow = overflows.get(i);
                rows.set(overflow[0], new HeapRow(rows.get(overflow[0]).rid(), readOverflowChain(overflow[1], overflow[2])));
            }
            return next;
        } finally {
            bufferPool.unpinPage(pageId, false);
        }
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

    /** @throws SeonSqlException HY000 when a page of the chain is not the next full chunk of the row */
    private byte[] readOverflowChain(int firstOverflowPageId, int totalLength) {
        byte[] result = new byte[totalLength];
        int written = 0;
        int currentPageId = firstOverflowPageId;
        while (written < totalLength) {
            BufferFrame frame = bufferPool.fetchPage(currentPageId);
            try {
                synchronized (frame) {
                    OverflowPage op = new OverflowPage(frame.getData());
                    int expected = Math.min(OverflowPage.MAX_CHUNK_SIZE, totalLength - written);
                    boolean isLast = written + expected == totalLength;
                    if (!op.isOverflowPage() || op.getChunkLength() != expected || (op.getNextPageId() == -1) != isLast) {
                        throw new SeonSqlException(SqlState.INTERNAL_ERROR, "Broken overflow chain of a row of " + totalLength
                                + " bytes at page " + currentPageId + ": type " + frame.getData()[0] + ", chunk length "
                                + op.getChunkLength() + " instead of " + expected + ", next page " + op.getNextPageId());
                    }
                    op.copyPayloadTo(result, written);
                    written += expected;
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
