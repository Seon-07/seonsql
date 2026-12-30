package com.seon.seonsql.storage;

import java.util.concurrent.atomic.AtomicLongFieldUpdater;

public final class BufferFrame {
    private static final AtomicLongFieldUpdater<BufferFrame> STATE =
            AtomicLongFieldUpdater.newUpdater(BufferFrame.class, "state");
    /** The number of pins is in the bits below the flags, the page id in those above. */
    private static final long PINS = (1L << 28) - 1;
    /** Pinned since the clock hand passed. */
    private static final long REFERENCED = 1L << 28;
    private static final long DIRTY = 1L << 29;
    /** The page was dirty when its last write began, which has not succeeded yet; it counts as dirty until then. */
    private static final long WRITING = 1L << 30;
    /** Chosen for another page, so no thread can pin it. */
    private static final long CLAIMED = 1L << 31;
    private static final long FREE = -1L << 32;

    /** All in one word, so that a pin succeeds only while the frame holds the page that is asked for. */
    private volatile long state = FREE;
    /** Null until the frame holds its first page; written only before state gives the frame to a page. */
    private byte[] data;
    /** Next frame in the hash chain of the pool. */
    volatile BufferFrame next;

    public int getPageId() {
        return (int) (state >> 32);
    }

    public byte[] getData() {
        return data;
    }

    public boolean isDirty() {
        return (state & (DIRTY | WRITING)) != 0;
    }

    /** @return false when the frame does not hold the page or is about to lose it */
    boolean tryPin(int pageId) {
        while (true) {
            long now = state;
            if (now >> 32 != pageId || (now & CLAIMED) != 0) {
                return false;
            }
            if (STATE.compareAndSet(this, now, now + 1 | REFERENCED)) {
                return true;
            }
        }
    }

    /** @return false when the frame does not hold the page */
    boolean unpin(int pageId, boolean isDirty) {
        while (true) {
            long now = state;
            if (now >> 32 != pageId) {
                return false;
            }
            long next = (now & PINS) == 0 ? now : now - 1;
            if (STATE.compareAndSet(this, now, isDirty ? next | DIRTY : next)) {
                return true;
            }
        }
    }

    /** Takes the frame from its page unless it is pinned, or was since the last call. */
    boolean tryClaim() {
        long now = state;
        if ((now & PINS) != 0) {
            return false;
        }
        if ((now & REFERENCED) != 0) {
            STATE.compareAndSet(this, now, now & ~REFERENCED);
            return false;
        }
        return STATE.compareAndSet(this, now, now | CLAIMED);
    }

    void unclaim() {
        STATE.addAndGet(this, -CLAIMED);
    }

    /** Gives a claimed frame, pinned once, to a page. */
    void hold(int pageId, byte[] data, boolean isDirty) {
        this.data = data;
        state = (long) pageId << 32 | REFERENCED | (isDirty ? DIRTY : 0) | 1;
    }

    /** Must run before the content is copied: a change that the copy may lack makes the frame dirty again. */
    void beginWrite() {
        STATE.updateAndGet(this, now -> now & ~DIRTY | WRITING);
    }

    void endWrite() {
        STATE.updateAndGet(this, now -> now & ~WRITING);
    }

    void clear() {
        state = FREE;
        data = null;
        next = null;
    }
}
