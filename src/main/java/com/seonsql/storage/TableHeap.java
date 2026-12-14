package com.seonsql.storage;

import com.seonsql.catalog.TableMetadata;

import java.util.ArrayList;
import java.util.List;

public final class TableHeap {
    private final BufferPoolManager bufferPool;
    private final TableMetadata metadata;

    public TableHeap(BufferPoolManager bufferPool, TableMetadata metadata) {
        this.bufferPool = bufferPool;
        this.metadata = metadata;
    }

    public TableMetadata getMetadata() {
        return metadata;
    }

    public RecordId insert(byte[] recordBytes) {
        boolean overflow = recordBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(recordBytes) : -1;

        List<Integer> pageIds = metadata.getPageIds();
        for (int i = pageIds.size() - 1; i >= 0; i--) {
            int pageId = pageIds.get(i);
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                SlottedPage page = new SlottedPage(frame.getData());
                int slotId = overflow
                        ? page.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                        : page.insertInline(recordBytes);
                if (slotId != -1) {
                    bufferPool.unpinPage(pageId, true);
                    return new RecordId(pageId, slotId);
                }
                bufferPool.unpinPage(pageId, false);
            } catch (RuntimeException e) {
                bufferPool.unpinPage(pageId, false);
                throw e;
            }
        }

        BufferFrame newFrame = bufferPool.newPage();
        int newPageId = newFrame.getPageId();
        try {
            SlottedPage newPage = SlottedPage.init(newFrame.getData());
            int slotId = overflow
                    ? newPage.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                    : newPage.insertInline(recordBytes);
            metadata.addPageId(newPageId);
            bufferPool.unpinPage(newPageId, true);
            return new RecordId(newPageId, slotId);
        } catch (RuntimeException e) {
            bufferPool.unpinPage(newPageId, false);
            throw e;
        }
    }

    public byte[] read(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            SlottedPage page = new SlottedPage(frame.getData());
            if (!page.isSlotAlive(rid.slotId())) {
                return null;
            }
            if (page.isOverflowSlot(rid.slotId())) {
                int[] ptr = page.readOverflowPointer(rid.slotId());
                return readOverflowChain(ptr[0], ptr[1]);
            }
            return page.readInline(rid.slotId());
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
        }
    }

    public RecordId update(RecordId rid, byte[] newBytes) {
        boolean overflow = newBytes.length > SlottedPage.MAX_INLINE_SIZE;
        int firstOverflowPageId = overflow ? writeOverflowChain(newBytes) : -1;

        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        boolean updatedInPlace;
        try {
            SlottedPage page = new SlottedPage(frame.getData());
            if (!page.isSlotAlive(rid.slotId())) {
                bufferPool.unpinPage(rid.pageId(), false);
                return null;
            }
            updatedInPlace = overflow
                    ? page.updateOverflowPointer(rid.slotId(), firstOverflowPageId, newBytes.length)
                    : page.updateInline(rid.slotId(), newBytes);
            if (updatedInPlace) {
                bufferPool.unpinPage(rid.pageId(), true);
                return rid;
            }
            page.deleteSlot(rid.slotId());
            bufferPool.unpinPage(rid.pageId(), true);
        } catch (RuntimeException e) {
            bufferPool.unpinPage(rid.pageId(), false);
            throw e;
        }
        return insertPreAllocated(newBytes, overflow, firstOverflowPageId);
    }

    private RecordId insertPreAllocated(byte[] recordBytes, boolean overflow, int firstOverflowPageId) {
        List<Integer> pageIds = metadata.getPageIds();
        for (int i = pageIds.size() - 1; i >= 0; i--) {
            int pageId = pageIds.get(i);
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                SlottedPage page = new SlottedPage(frame.getData());
                int slotId = overflow
                        ? page.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                        : page.insertInline(recordBytes);
                if (slotId != -1) {
                    bufferPool.unpinPage(pageId, true);
                    return new RecordId(pageId, slotId);
                }
                bufferPool.unpinPage(pageId, false);
            } catch (RuntimeException e) {
                bufferPool.unpinPage(pageId, false);
                throw e;
            }
        }
        BufferFrame newFrame = bufferPool.newPage();
        int newPageId = newFrame.getPageId();
        try {
            SlottedPage newPage = SlottedPage.init(newFrame.getData());
            int slotId = overflow
                    ? newPage.insertOverflowPointer(firstOverflowPageId, recordBytes.length)
                    : newPage.insertInline(recordBytes);
            metadata.addPageId(newPageId);
            bufferPool.unpinPage(newPageId, true);
            return new RecordId(newPageId, slotId);
        } catch (RuntimeException e) {
            bufferPool.unpinPage(newPageId, false);
            throw e;
        }
    }

    public boolean delete(RecordId rid) {
        BufferFrame frame = bufferPool.fetchPage(rid.pageId());
        try {
            SlottedPage page = new SlottedPage(frame.getData());
            boolean deleted = page.deleteSlot(rid.slotId());
            bufferPool.unpinPage(rid.pageId(), deleted);
            return deleted;
        } catch (RuntimeException e) {
            bufferPool.unpinPage(rid.pageId(), false);
            throw e;
        }
    }

    public List<HeapRow> scanAll() {
        List<HeapRow> results = new ArrayList<>();
        for (int pageId : new ArrayList<>(metadata.getPageIds())) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                SlottedPage page = new SlottedPage(frame.getData());
                int slotCount = page.getSlotCount();
                for (int slotId = 0; slotId < slotCount; slotId++) {
                    if (!page.isSlotAlive(slotId)) {
                        continue;
                    }
                    byte[] rowBytes;
                    if (page.isOverflowSlot(slotId)) {
                        int[] ptr = page.readOverflowPointer(slotId);
                        rowBytes = readOverflowChain(ptr[0], ptr[1]);
                    } else {
                        rowBytes = page.readInline(slotId);
                    }
                    results.add(new HeapRow(new RecordId(pageId, slotId), rowBytes));
                }
            } finally {
                bufferPool.unpinPage(pageId, false);
            }
        }
        return results;
    }

    public void compactAllPages() {
        for (int pageId : new ArrayList<>(metadata.getPageIds())) {
            BufferFrame frame = bufferPool.fetchPage(pageId);
            try {
                SlottedPage page = new SlottedPage(frame.getData());
                page.compact();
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
                OverflowPage.init(frame.getData(), nextPageId, recordBytes, offset, len);
                bufferPool.unpinPage(pid, true);
                nextPageId = pid;
            } catch (RuntimeException e) {
                bufferPool.unpinPage(pid, false);
                throw e;
            }
        }
        return nextPageId;
    }

    private byte[] readOverflowChain(int firstOverflowPageId, int totalLength) {
        byte[] result = new byte[totalLength];
        int written = 0;
        int currentPageId = firstOverflowPageId;
        while (currentPageId != -1 && written < totalLength) {
            BufferFrame frame = bufferPool.fetchPage(currentPageId);
            try {
                OverflowPage op = new OverflowPage(frame.getData());
                int chunkLen = op.getChunkLength();
                op.copyPayloadTo(result, written);
                written += chunkLen;
                currentPageId = op.getNextPageId();
            } finally {
                bufferPool.unpinPage(frame.getPageId(), false);
            }
        }
        return result;
    }

    public record HeapRow(RecordId rid, byte[] data) {
    }
}
