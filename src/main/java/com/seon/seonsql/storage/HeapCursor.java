package com.seon.seonsql.storage;

import com.seon.seonsql.type.RowReader;

import java.util.Arrays;
import java.util.List;

/** Reads rows of a table from its own copy of one page at a time, which is locked only for that copy; for one thread. */
public final class HeapCursor {
    private final TableHeap heap;
    private final RowReader reader;
    /** Those to be read, or null for all. */
    private final int[] columns;
    /** Null until a whole page is loaded. */
    private byte[] copy;
    private SlottedPage page;
    /** The template of a page and behind it one payload, for a row that is loaded alone. */
    private byte[] lone = {};
    private int loneTemplate;
    private int loneLength;
    private boolean isLone;
    private boolean isLoneOverflow;
    private boolean isOverflowRead;
    private int pageId;
    private int[] slotIds = new int[4];
    private int size;

    HeapCursor(TableHeap heap, RowReader reader, int[] columns) {
        this.heap = heap;
        this.reader = reader;
        this.columns = columns;
    }

    /** Selects all rows of a page, in the order of their slots. */
    public void loadPage(int pageId) {
        loadPage(pageId, false, null);
    }

    /** @return the ticket to fill the box of this page in measured with, for the numbers of all rows selected */
    public long loadPage(int pageId, PageBounds.Column measured) {
        return loadPage(pageId, false, measured);
    }

    long loadPage(int pageId, boolean isFreeSpaceRefreshed, PageBounds.Column measured) {
        long ticket = load(pageId, isFreeSpaceRefreshed, measured);
        int slotCount = page.getSlotCount();
        for (int slotId = 0; slotId < slotCount; slotId++) {
            select(slotId);
        }
        return ticket;
    }

    /**
     * Selects the rows of the rid at from and of those after it on the same page, without those gone from their slot.
     * @return the position of the first rid after them, to be given as the next from
     */
    public int loadRows(List<RecordId> rids, int from) {
        RecordId first = rids.get(from);
        int next = from + 1;
        if (next == rids.size() || rids.get(next).pageId() != first.pageId()) {
            size = 0;
            pageId = first.pageId();
            isLone = true;
            isOverflowRead = false;
            heap.copyRow(first, this);
            return next;
        }
        load(first.pageId(), false, null);
        select(first.slotId());
        for (; next < rids.size() && rids.get(next).pageId() == pageId; next++) {
            select(rids.get(next).slotId());
        }
        return next;
    }

    private long load(int pageId, boolean isFreeSpaceRefreshed, PageBounds.Column measured) {
        size = 0;
        this.pageId = pageId;
        isLone = false;
        isOverflowRead = false;
        if (copy == null) {
            copy = new byte[DiskManager.PAGE_SIZE];
            page = new SlottedPage(copy);
        }
        long ticket = heap.copyPage(pageId, copy, isFreeSpaceRefreshed, measured);
        page.readTemplate(reader);
        return ticket;
    }

    /** Loads one row while the caller holds the lock of its page. */
    void loadLone(SlottedPage locked, int slotId) {
        if (!locked.isSlotAlive(slotId)) {
            return;
        }
        loneTemplate = locked.getTemplateLength();
        loneLength = locked.getPayloadLength(slotId);
        isLoneOverflow = locked.isOverflowSlot(slotId);
        if (lone.length < loneTemplate + loneLength) {
            lone = new byte[2 * lone.length + loneTemplate + loneLength];
        }
        locked.copyRow(slotId, lone);
        reader.template(lone, 0, loneTemplate);
        slotIds[size++] = slotId;
    }

    private void select(int slotId) {
        if (page.isSlotAlive(slotId)) {
            if (size == slotIds.length) {
                slotIds = Arrays.copyOf(slotIds, 4 * size);
            }
            slotIds[size++] = slotId;
        }
    }

    public int getPageId() {
        return pageId;
    }

    /** @return how many rows are selected */
    public int size() {
        return size;
    }

    public RecordId rid(int index) {
        return new RecordId(pageId, slotIds[index]);
    }

    /** @return true when read has to fetch the row from overflow pages, which is only safe for one the snapshot sees */
    public boolean isOverflow(int index) {
        return isLone ? isLoneOverflow : page.isOverflowSlot(slotIds[index]);
    }

    /** @return true once read has fetched a row from overflow pages since the page was loaded */
    public boolean isOverflowRead() {
        return isOverflowRead;
    }

    /** @return the reader of this cursor, at the selected row until another one is read or loaded */
    public RowReader read(int index) {
        int slotId = slotIds[index];
        if (isOverflow(index)) {
            int[] pointer = isLone ? SlottedPage.readOverflowPointer(lone, loneTemplate) : page.readOverflowPointer(slotId);
            heap.readLongRow(pointer, reader, columns);
            isOverflowRead = true;
        } else if (isLone) {
            reader.row(lone, loneTemplate, loneLength);
        } else {
            page.readRow(slotId, reader);
        }
        return reader;
    }
}
