package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;

import java.util.Arrays;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.function.LongPredicate;

/** Who inserted and who deleted those rows of a page that not every reader sees alike. Guarded by itself. */
public final class PageVersions {
    /** Stands for the delete of a row that nobody sees and whose slot is about to be freed; a rollback adds its id. */
    static final long FREEING = Long.MIN_VALUE;
    private static final int WIDTH = 3;
    private static final int NEXT_BITS = RowChanges.RID_BITS + 1;

    /**
     * For each row, ordered by slot: who inserted it (0: all see it), who deleted it (0: nobody), and the slot
     * followed by the row that replaced it. A negative deleter -n: the slot was freed when n was the next id.
     */
    private long[] cells = new long[WIDTH];
    private int size;

    int size() {
        return size;
    }

    synchronized PageVersions copy() {
        PageVersions copy = new PageVersions();
        copy.cells = Arrays.copyOf(cells, Math.max(1, size) * WIDTH);
        copy.size = size;
        return copy;
    }

    /** @return a copy with this one row, or empty when it has no version */
    synchronized PageVersions copyRow(int slotId) {
        PageVersions copy = new PageVersions();
        int index = find(slotId);
        if (index >= 0) {
            System.arraycopy(cells, index * WIDTH, copy.cells, 0, WIDTH);
            copy.size = 1;
        }
        return copy;
    }

    /** @return the index of a slot, or -1 - the index it would have */
    int find(int slotId) {
        int low = 0;
        int high = size - 1;
        if (high >= 0 && slotId > slotId(high)) {
            return -1 - size;
        }
        while (low <= high) {
            int middle = low + high >>> 1;
            int found = slotId(middle);
            if (found == slotId) {
                return middle;
            }
            if (found < slotId) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return -1 - low;
    }

    int slotId(int index) {
        return (int) (cells[index * WIDTH + 2] >>> NEXT_BITS);
    }

    long insertedBy(int index) {
        return cells[index * WIDTH];
    }

    long deletedBy(int index) {
        return cells[index * WIDTH + 1];
    }

    /** @return the row an UPDATE put in the place of this one, or null */
    RecordId next(int index) {
        long next = cells[index * WIDTH + 2] & (1L << NEXT_BITS) - 1;
        return next == 0L ? null : RowChanges.unpack(next - 1);
    }

    void put(int slotId, long insertedBy, long deletedBy, RecordId next) {
        int index = find(slotId);
        if (index < 0) {
            index = -1 - index;
            if (size * WIDTH == cells.length) {
                cells = Arrays.copyOf(cells, (size + size / 2 + 1) * WIDTH);
            }
            System.arraycopy(cells, index * WIDTH, cells, (index + 1) * WIDTH, (size - index) * WIDTH);
            size++;
        }
        cells[index * WIDTH] = insertedBy;
        cells[index * WIDTH + 1] = deletedBy;
        cells[index * WIDTH + 2] = (long) slotId << NEXT_BITS | (next == null ? 0L : RowChanges.pack(next) + 1);
    }

    void setDeletedBy(int index, long deletedBy) {
        cells[index * WIDTH + 1] = deletedBy;
    }

    void removeIf(IntPredicate isRemoved) {
        int kept = 0;
        for (int i = 0; i < size; i++) {
            if (!isRemoved.test(i)) {
                if (kept != i) {
                    System.arraycopy(cells, i * WIDTH, cells, kept * WIDTH, WIDTH);
                }
                kept++;
            }
        }
        size = kept;
    }

    boolean isHidden(int slotId, LongPredicate isVisible) {
        int index = find(slotId);
        if (index < 0) {
            return false;
        }
        long deletedBy = deletedBy(index);
        return deletedBy < 0 || deletedBy > 0 && isVisible.test(deletedBy)
                || insertedBy(index) != 0L && !isVisible.test(insertedBy(index));
    }

    /**
     * Forgets the changes that every reader sees. A deleted row is only marked with FREEING: it still has its slot.
     * @param dead receives the slots of these rows, also of those marked before
     */
    void settle(LongPredicate isVisibleToAll, List<Integer> dead) {
        removeIf(i -> {
            boolean isDead = deletedBy(i) == FREEING || deletedBy(i) > 0 && isVisibleToAll.test(deletedBy(i));
            if (isDead) {
                setDeletedBy(i, FREEING);
                dead.add(slotId(i));
            }
            if (isDead || insertedBy(i) > 0 && isVisibleToAll.test(insertedBy(i))) {
                cells[i * WIDTH] = 0L;
            }
            return insertedBy(i) == 0L && deletedBy(i) == 0L;
        });
    }
}
