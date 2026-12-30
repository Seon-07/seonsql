package com.seon.seonsql.storage;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.type.RowReader;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/** Rows of a table in the form that needs no template; inside a page they are packed with the template of that page. */
public final class TableHeap {
    /** Pages one insert looks at before it opens a new one: the last page, then pages remembered to have room. */
    private static final int MAX_PAGES_PER_INSERT = 4;

    private final BufferPoolManager bufferPool;
    private final TableMetadata metadata;
    private final FreeSpaceHints freeSpace;
    private final PageBounds bounds;
    /** Of the page that takes most inserts; null until one looked at it. */
    private volatile KnownTemplate lastTemplate;
    /** For readColumns, null while a thread uses it; all indexes of the table share it, for it takes about 1 KB. */
    private final AtomicReference<RowReader> spareReader = new AtomicReference<>();
    /** Those of the pool, set for good once two threads used readColumns at a time; from then on used instead. */
    private volatile SpareReaders sharedReaders;

    public TableHeap(BufferPoolManager bufferPool, TableMetadata metadata) {
        this(bufferPool, metadata, new FreeSpaceHints(), new PageBounds());
    }

    private TableHeap(BufferPoolManager bufferPool, TableMetadata metadata, FreeSpaceHints freeSpace, PageBounds bounds) {
        this.bufferPool = bufferPool;
        this.metadata = metadata;
        this.freeSpace = freeSpace;
        this.bounds = bounds;
    }

    /** @return a heap over an earlier definition of the same table that still knows which pages have room */
    public TableHeap withMetadata(TableMetadata restored) {
        return new TableHeap(bufferPool, restored, freeSpace, bounds);
    }

    public PageBounds getBounds() {
        return bounds;
    }

    /** Must run when pages or columns of the table were replaced other than by an insert or update of this heap. */
    public void forgetBounds() {
        bounds.clear();
    }

    public TableMetadata getMetadata() {
        return metadata;
    }

    public RecordId insert(byte[] recordBytes) {
        return insertLogical(recordBytes, null, null);
    }

    /**
     * Inserts a row using per-page frame synchronization.
     * When callbacks are provided, onPageInit fires with the page and its template before the new page is used and
     * beforeSlotWrite with the exact target (pageId, slotId) before mutating the SlottedPage so WAL-before-page-modify holds.
     */
    public RecordId insertLogical(
            byte[] recordBytes,
            BiConsumer<Integer, byte[]> onPageInit,
            BiConsumer<Integer, Integer> beforeSlotWrite
    ) {
        boolean overflow = recordBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(recordBytes) : -1;
        return insertPreAllocated(recordBytes, overflow, firstOverflowPageId, onPageInit, beforeSlotWrite);
    }

    public byte[] read(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            int[] pointer;
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    return null;
                }
                if (!page.isOverflowSlot(rid.slotId())) {
                    RowReader reader = new RowReader();
                    page.readTemplate(reader);
                    page.readRow(rid.slotId(), reader);
                    return reader.standalone();
                }
                pointer = page.readOverflowPointer(rid.slotId());
            }
            return readOverflowChain(pointer[0], pointer[1], pointer[1]);
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
        }
    }

    /**
     * Reads some columns of a row where it lies, without the rest of a long row when they are at its beginning.
     * @param read runs while a page is locked, so it must neither touch another page nor keep the reader
     * @return what read returns, or null when no row is there
     */
    public <T> T readColumns(RecordId rid, int[] columns, Function<RowReader, T> read) {
        SpareReaders shared = sharedReaders;
        RowReader reader = shared != null ? shared.take(this) : spareReader.getAndSet(null);
        if (reader == null || !reader.isFor(metadata.getColumns())) {
            reader = new RowReader(metadata.getColumns());
        }
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            int[] pointer;
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    return null;
                }
                if (!page.isOverflowSlot(rid.slotId())) {
                    page.readTemplate(reader);
                    page.readRow(rid.slotId(), reader);
                    return read.apply(reader);
                }
                pointer = page.readOverflowPointer(rid.slotId());
            }
            readLongRow(pointer, reader, columns);
            return read.apply(reader);
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
            reader.clear();
            if (shared != null) {
                shared.put(this, reader);
            } else if (!spareReader.compareAndSet(null, reader)) {
                sharedReaders = bufferPool.spareReaders();
                spareReader.set(null);
            }
        }
    }

    /**
     * Sends reader to a row outside of its page.
     * @param columns those to be read, for which the first chunk may do, or null for all
     */
    void readLongRow(int[] pointer, RowReader reader, int[] columns) {
        int length = pointer[1];
        // the codes of this many columns take half of a chunk
        boolean isFewColumns = metadata.getColumns().size() <= OverflowPage.MAX_CHUNK_SIZE;
        if (columns != null && length > OverflowPage.MAX_CHUNK_SIZE && isFewColumns) {
            byte[] first = readOverflowChain(pointer[0], length, OverflowPage.MAX_CHUNK_SIZE);
            reader.row(first, 0, first.length);
            boolean isEnough = true;
            for (int column : columns) {
                isEnough &= reader.isWithin(column);
            }
            if (isEnough) {
                return;
            }
        }
        reader.row(readOverflowChain(pointer[0], length, length), 0, length);
    }

    public RecordId update(RecordId rid, byte[] newBytes) {
        boolean overflow = newBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(newBytes) : -1;

        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            boolean updatedInPlace;
            byte[] packed = overflow ? null : templateOf(frame).toPage(newBytes);
            synchronized (frame) {
                SlottedPage page = new SlottedPage(frame.getData());
                if (!page.isSlotAlive(rid.slotId())) {
                    bufferPool.unpinPage(rid.pageId(), false);
                    return null;
                }
                bufferPool.captureBeforeModify(rid.pageId(), frame.getData());
                bounds.forget(rid.pageId());
                updatedInPlace = overflow
                        ? page.updateOverflowPointer(rid.slotId(), firstOverflowPageId, newBytes.length)
                        : page.updateInline(rid.slotId(), packed);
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
            BiConsumer<Integer, byte[]> onPageInit,
            BiConsumer<Integer, Integer> beforeSlotWrite
    ) {
        int needed = overflow ? SlottedPage.OVERFLOW_POINTER_SIZE : 0;
        int lastPageId = metadata.lastPageId();
        int pageId = lastPageId;
        int checked = 0;
        PageTemplate template;
        while (true) {
            if (pageId == -1 || checked == MAX_PAGES_PER_INSERT) {
                PageTemplate previous = PageTemplate.EMPTY;
                List<byte[]> previousRows = new ArrayList<>();
                if (lastPageId != -1) {
                    BufferFrame frame = bufferPool.fetchPage(lastPageId);
                    SlottedPage page;
                    try {
                        previous = templateOf(frame);
                        synchronized (frame) {
                            page = new SlottedPage(frame.getData().clone());
                        }
                    } finally {
                        bufferPool.unpinPage(lastPageId, false);
                    }
                    for (int slotId = 0; slotId < page.getSlotCount(); slotId++) {
                        byte[] row = page.readInline(slotId);
                        if (row != null) {
                            previousRows.add(row);
                        }
                    }
                }
                template = PageTemplate.create(recordBytes, metadata.getColumns(), previous, previousRows);
                // another thread may have opened a page meanwhile, or a rollback may have dropped the last one
                pageId = metadata.lastPageId();
                if (pageId == lastPageId || pageId == -1) {
                    break;
                }
                lastPageId = pageId;
                checked = MAX_PAGES_PER_INSERT - 1;
            }
            BufferFrame frame = bufferPool.fetchPage(pageId);
            int slotId = -1;
            try {
                byte[] packed = overflow ? null : templateOf(frame).toPage(recordBytes);
                int length = overflow ? SlottedPage.OVERFLOW_POINTER_SIZE : packed.length;
                synchronized (frame) {
                    SlottedPage page = new SlottedPage(frame.getData());
                    // a rollback may have dropped the page from the table since it was picked
                    if (page.canInsert(length) && metadata.hasPageId(pageId)) {
                        int candidateSlot = page.peekNextSlotId();
                        if (beforeSlotWrite != null) {
                            beforeSlotWrite.accept(pageId, candidateSlot);
                        } else {
                            bufferPool.captureBeforeModify(pageId, frame.getData());
                        }
                        bounds.forget(pageId);
                        slotId = overflow
                                ? page.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                                : page.insertInline(packed);
                    }
                    // rows that keep fitting into the last page need no hint until it refuses one
                    if (checked > 0 || slotId == -1) {
                        trackFreeSpace(pageId, page);
                    }
                }
                needed = Math.max(needed, length);
            } finally {
                bufferPool.unpinPage(pageId, slotId != -1);
            }
            if (slotId != -1) {
                return new RecordId(pageId, slotId);
            }
            checked++;
            pageId = freeSpace.findPage(needed);
        }
        byte[] packed = overflow ? null : template.toPage(recordBytes);
        BufferFrame newFrame = bufferPool.newPage();
        int newPageId = newFrame.getPageId();
        boolean dirty = false;
        try {
            int slotId;
            synchronized (newFrame) {
                SlottedPage newPage = SlottedPage.init(newFrame.getData(), template);
                if (onPageInit != null) {
                    onPageInit.accept(newPageId, template.bytes());
                }
                if (beforeSlotWrite != null) {
                    beforeSlotWrite.accept(newPageId, 0);
                }
                slotId = overflow
                        ? newPage.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                        : newPage.insertInline(packed);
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

    /** The caller has pinned the page. Rows are packed without its lock, for the template never changes. */
    private PageTemplate templateOf(BufferFrame frame) {
        int pageId = frame.getPageId();
        KnownTemplate known = lastTemplate;
        if (known != null && known.pageId() == pageId) {
            return known.template();
        }
        PageTemplate template;
        synchronized (frame) {
            template = new SlottedPage(frame.getData()).readTemplate();
        }
        if (pageId == metadata.lastPageId()) {
            lastTemplate = new KnownTemplate(pageId, template);
        }
        return template;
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
        HeapCursor cursor = newCursor(new RowReader());
        List<HeapRow> results = new ArrayList<>();
        for (int pageId : metadata.getPageIds()) {
            cursor.loadPage(pageId);
            for (int i = 0; i < cursor.size(); i++) {
                results.add(new HeapRow(cursor.rid(i), cursor.read(i).standalone()));
            }
        }
        return results;
    }

    /**
     * Learns the room of every page anew, as after opening or restored pages.
     * @param columns those that visit reads
     * @param visit gets the cursor each time it has loaded the next page
     */
    public void rescan(RowReader reader, int[] columns, Consumer<HeapCursor> visit) {
        freeSpace.clear();
        HeapCursor cursor = new HeapCursor(this, reader, columns);
        for (int pageId : metadata.getPageIds()) {
            cursor.loadPage(pageId, true, null);
            visit.accept(cursor);
        }
    }

    /** @param reader of the columns to read, or one without columns when only whole rows are wanted */
    public HeapCursor newCursor(RowReader reader) {
        return new HeapCursor(this, reader, null);
    }

    /** @return the ticket of the box that was opened for the page in measured, 0 without one */
    long copyPage(int pageId, byte[] copy, boolean isFreeSpaceRefreshed, PageBounds.Column measured) {
        BufferFrame frame = bufferPool.fetchPage(pageId);
        try {
            synchronized (frame) {
                System.arraycopy(frame.getData(), 0, copy, 0, DiskManager.PAGE_SIZE);
                if (isFreeSpaceRefreshed) {
                    trackFreeSpace(pageId, new SlottedPage(copy));
                }
                return measured == null ? 0 : measured.open(pageId);
            }
        } finally {
            bufferPool.unpinPage(pageId, false);
        }
    }

    /** Loads the cursor with one row, without a copy of its whole page. */
    void copyRow(RecordId rid, HeapCursor into) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            synchronized (frame) {
                into.loadLone(new SlottedPage(frame.getData()), rid.slotId());
            }
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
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

    /**
     * @param length of the part to read from the beginning: whole chunks or totalLength
     * @throws SeonSqlException HY000 when a page of the chain is not the next full chunk of the row
     */
    private byte[] readOverflowChain(int firstOverflowPageId, int totalLength, int length) {
        byte[] result = new byte[length];
        int written = 0;
        int currentPageId = firstOverflowPageId;
        while (written < length) {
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

    private record KnownTemplate(int pageId, PageTemplate template) {
    }
}
