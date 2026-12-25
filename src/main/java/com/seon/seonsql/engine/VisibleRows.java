package com.seon.seonsql.engine;

import com.seon.seonsql.catalog.TableMetadata;
import com.seon.seonsql.storage.HeapCursor;
import com.seon.seonsql.storage.PageBounds;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.tx.MvccVersionStore;
import com.seon.seonsql.tx.Snapshot;
import com.seon.seonsql.type.RowReader;

import java.util.List;

/**
 * Rows of a table that a snapshot sees, without an object for each; for one thread.
 * @implNote which rows of a page are seen is settled when it is loaded, so the caller may change them while it reads
 */
public final class VisibleRows {
    private final TableMetadata meta;
    private final TableHeap heap;
    private final MvccVersionStore versionStore;
    private final Snapshot snapshot;
    /** Both null until rows are loaded, since a lookup in an index may find none. */
    private RowReader reader;
    private HeapCursor cursor;
    /** By position in the cursor, null when the snapshot sees all of its rows. */
    private boolean[] isHidden;
    private int index;
    private int inPageIndex;
    private boolean isLongRowPassed;

    VisibleRows(TableMetadata meta, TableHeap heap, MvccVersionStore versionStore, Snapshot snapshot) {
        this.meta = meta;
        this.heap = heap;
        this.versionStore = versionStore;
        this.snapshot = snapshot;
    }

    private void open() {
        if (cursor == null) {
            reader = new RowReader(meta.getColumns());
            cursor = heap.newCursor(reader);
        }
    }

    /** Goes before the first row of a page. */
    public void loadPage(int pageId) {
        loadPage(pageId, null);
    }

    /** @return the ticket to fill the box of this page in measured with, for the rows of next and nextInPage together */
    long loadPage(int pageId, PageBounds.Column measured) {
        open();
        long ticket = cursor.loadPage(pageId, measured);
        resolve();
        return ticket;
    }

    PageBounds bounds() {
        return heap.getBounds();
    }

    /**
     * Goes before the first of the rows of the rid at from and of those after it on the same page.
     * @return the position of the first rid after them, to be given as the next from
     */
    public int loadRows(List<RecordId> rids, int from) {
        open();
        int next = cursor.loadRows(rids, from);
        resolve();
        return next;
    }

    private void resolve() {
        isHidden = versionStore.findHidden(meta.getTableName(), cursor, snapshot);
        index = -1;
        inPageIndex = -1;
        isLongRowPassed = false;
    }

    /** @return false after the last row of what was loaded */
    public boolean next() {
        while (++index < cursor.size()) {
            if (isHidden == null || !isHidden[index]) {
                cursor.read(index);
                return true;
            }
        }
        return false;
    }

    /** Goes through the rows of the page that next has not read from it, which another snapshot may see; not the long ones. */
    boolean nextInPage() {
        while (isHidden != null && ++inPageIndex < cursor.size()) {
            if (!isHidden[inPageIndex]) {
                continue;
            }
            if (!cursor.isOverflow(inPageIndex)) {
                cursor.read(inPageIndex);
                return true;
            }
            isLongRowPassed = true;
        }
        return false;
    }

    /** @return true when next or nextInPage came by a row that continues on overflow pages */
    boolean hasLongRow() {
        return isLongRowPassed || cursor.isOverflowRead();
    }

    /** @return the same reader for every row; it is at the current one */
    public RowReader row() {
        return reader;
    }

    public RecordId rid() {
        return cursor.rid(index);
    }
}
