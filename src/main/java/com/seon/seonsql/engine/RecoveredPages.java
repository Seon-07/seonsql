package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.storage.DiskManager;
import com.seon.seonsql.storage.OverflowPage;
import com.seon.seonsql.storage.SlottedPage;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntPredicate;

/**
 * Page states rebuilt in memory while the WAL is replayed; the data file stays untouched until writeAll.
 * @implNote a page may be ahead of the log on disk, so replayed rows need not fit together until the last record
 */
final class RecoveredPages {
    private final DiskManager disk;
    private final TreeMap<Integer, PageState> pages = new TreeMap<>();
    private final List<OverflowRow> overflowRows = new ArrayList<>();

    RecoveredPages(DiskManager disk) {
        this.disk = disk;
    }

    boolean exists(int pageId) {
        return pageId >= 0 && pageId < pageCount();
    }

    /** Replaces the whole page, rows replayed so far included; the image may be of any page type. */
    void replacePage(int pageId, byte[] image) {
        pages.put(pageId, new PageState(image));
    }

    /** Keeps the rows of an existing data page; any other content becomes an empty data page. */
    void ensureDataPage(int pageId) {
        PageState state = load(pageId);
        if (!state.isDataPage()) {
            byte[] fresh = new byte[DiskManager.PAGE_SIZE];
            SlottedPage.init(fresh);
            state = new PageState(fresh);
        }
        pages.put(pageId, state);
    }

    void putRow(int pageId, int slotId, byte[] rowBytes) {
        ensureDataPage(pageId);
        pages.get(pageId).rows.put(slotId, rowBytes);
    }

    /** Does nothing on a page that holds no rows, such as an overflow page. */
    void deleteRow(int pageId, int slotId) {
        PageState state = load(pageId);
        if (state.isDataPage()) {
            state.rows.put(slotId, null);
            pages.put(pageId, state);
        }
    }

    /**
     * Turns every page into its final bytes without writing anything; leaves out a page of no table that does not fit.
     * @param isTablePage whether a table of the recovered catalog has the page
     * @throws SeonSqlException when the final rows of a table page do not fit into it
     */
    void buildAll(IntPredicate isTablePage) {
        int nextOverflowPageId = pageCount();
        Iterator<Map.Entry<Integer, PageState>> remaining = pages.entrySet().iterator();
        while (remaining.hasNext()) {
            Map.Entry<Integer, PageState> entry = remaining.next();
            PageState state = entry.getValue();
            if (state.rows.isEmpty()) {
                continue;
            }
            String misfit = null;
            List<OverflowRow> pageOverflowRows = new ArrayList<>();
            int overflowEnd = nextOverflowPageId;
            SlottedPage old = new SlottedPage(state.image);
            byte[] image = new byte[DiskManager.PAGE_SIZE];
            SlottedPage page = SlottedPage.init(image);
            page.setNextPageId(old.getNextPageId());
            page.setLsn(old.getLsn());
            int slotCount = Math.max(old.getSlotCount(), state.rows.lastKey() + 1);
            for (int slotId = 0; slotId < slotCount && misfit == null; slotId++) {
                byte[] inline = null;
                int[] pointer = null;
                if (state.rows.containsKey(slotId)) {
                    inline = state.rows.get(slotId);
                    if (inline != null && inline.length > SlottedPage.MAX_INLINE_SIZE) {
                        OverflowRow row = new OverflowRow(overflowEnd, inline);
                        pageOverflowRows.add(row);
                        overflowEnd += row.chunkCount();
                        pointer = new int[] {row.firstPageId(), inline.length};
                    }
                } else if (old.isSlotAlive(slotId)) {
                    if (old.isOverflowSlot(slotId)) {
                        pointer = old.readOverflowPointer(slotId);
                    } else {
                        inline = old.readInline(slotId);
                    }
                }
                if (inline == null && pointer == null) {
                    continue;
                }
                boolean isPlaced = pointer != null
                        ? page.putOverflowPointerAtSlot(slotId, pointer[0], pointer[1])
                        : page.putInlineAtSlot(slotId, inline);
                if (!isPlaced) {
                    int needed = pointer != null ? SlottedPage.OVERFLOW_POINTER_SIZE : inline.length;
                    int left = DiskManager.PAGE_SIZE - SlottedPage.HEADER_SIZE - (slotId + 1) * SlottedPage.SLOT_SIZE
                            - page.getTotalLivePayloadBytes();
                    misfit = "Cannot recover page " + entry.getKey() + " from the WAL: slot " + slotId + " needs " + needed
                            + " bytes but only " + Math.max(0, left) + " are left; the database files were not changed";
                }
            }
            if (misfit == null) {
                entry.setValue(new PageState(image));
                overflowRows.addAll(pageOverflowRows);
                nextOverflowPageId = overflowEnd;
            } else if (isTablePage.test(entry.getKey())) {
                throw new SeonSqlException(SqlState.INTERNAL_ERROR, misfit);
            } else {
                // nobody reads it, and its log can be incomplete: ALTER TABLE logs the pages it adds only when it commits
                remaining.remove();
            }
        }
    }

    /** Writes each page once, overflow chains first; repeatable after a crash because the WAL is still complete. */
    void writeAll() {
        for (OverflowRow row : overflowRows) {
            for (int chunk = 0; chunk < row.chunkCount(); chunk++) {
                int offset = chunk * OverflowPage.MAX_CHUNK_SIZE;
                int length = Math.min(OverflowPage.MAX_CHUNK_SIZE, row.bytes().length - offset);
                int pageId = row.firstPageId() + chunk;
                byte[] image = new byte[DiskManager.PAGE_SIZE];
                OverflowPage.init(image, chunk + 1 < row.chunkCount() ? pageId + 1 : -1, row.bytes(), offset, length);
                write(pageId, image);
            }
        }
        for (Map.Entry<Integer, PageState> entry : pages.entrySet()) {
            write(entry.getKey(), entry.getValue().image);
        }
    }

    private void write(int pageId, byte[] image) {
        disk.writePage(pageId, image);
        SeonDatabase.fireCrashHook("recovery.afterPageWrite");
    }

    private int pageCount() {
        int onDisk = disk.getTotalPageCount();
        return pages.isEmpty() ? onDisk : Math.max(onDisk, pages.lastKey() + 1);
    }

    private PageState load(int pageId) {
        PageState state = pages.get(pageId);
        if (state != null) {
            return state;
        }
        return new PageState(pageId < disk.getTotalPageCount() ? disk.readPage(pageId) : new byte[DiskManager.PAGE_SIZE]);
    }

    /** A page image plus the rows replayed on top of it, by slot; a null row is a deleted slot. */
    private static final class PageState {
        private final byte[] image;
        private final TreeMap<Integer, byte[]> rows = new TreeMap<>();

        private PageState(byte[] image) {
            this.image = image;
        }

        private boolean isDataPage() {
            return image[0] == SlottedPage.TYPE_DATA;
        }
    }

    private record OverflowRow(int firstPageId, byte[] bytes) {
        private int chunkCount() {
            return (bytes.length + OverflowPage.MAX_CHUNK_SIZE - 1) / OverflowPage.MAX_CHUNK_SIZE;
        }
    }
}
