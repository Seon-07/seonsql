package com.seon.seonsql.storage;

/**
 * Hook through which the buffer pool reports page writes to the transaction layer.
 * @implNote beforePageModify is always invoked outside the buffer pool monitor while the page is pinned.
 */
public interface PageWriteListener {
    boolean needsBeforeImage(int pageId);

    void beforePageModify(int pageId, byte[] beforeImage);

    void onPageAllocated(int pageId);

    /** Called before a dirty page is written to disk; must make the undo record of that page durable. */
    void beforePageFlush(int pageId);

    void beforeFlushAll();
}
