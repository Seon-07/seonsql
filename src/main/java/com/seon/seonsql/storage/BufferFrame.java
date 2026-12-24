package com.seon.seonsql.storage;

public final class BufferFrame {
    private int pageId = -1;
    /** Null until the frame holds its first page, so an unused part of the pool costs almost nothing. */
    private byte[] data;
    private int pinCount = 0;
    private boolean dirty = false;
    private boolean referenced = false;

    public int getPageId() {
        return pageId;
    }

    public void setPageId(int pageId) {
        this.pageId = pageId;
    }

    public byte[] getData() {
        return data;
    }

    public void setData(byte[] data) {
        this.data = data;
    }

    public int getPinCount() {
        return pinCount;
    }

    public void pin() {
        pinCount++;
    }

    public void unpin() {
        if (pinCount > 0) {
            pinCount--;
        }
    }

    public boolean isDirty() {
        return dirty;
    }

    public void setDirty(boolean dirty) {
        this.dirty = dirty;
    }

    public boolean isReferenced() {
        return referenced;
    }

    public void setReferenced(boolean referenced) {
        this.referenced = referenced;
    }

    public void reset() {
        this.pageId = -1;
        this.pinCount = 0;
        this.dirty = false;
        this.referenced = false;
    }
}
