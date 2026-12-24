package com.seon.seonsql.storage;

public interface DiskManager extends AutoCloseable {
    int PAGE_SIZE = 4096;

    byte[] readPage(int pageId);

    void writePage(int pageId, byte[] data);

    int allocatePage();

    int getTotalPageCount();

    void sync();

    @Override
    void close();
}
