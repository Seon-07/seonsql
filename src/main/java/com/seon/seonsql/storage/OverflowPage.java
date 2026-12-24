package com.seon.seonsql.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;

public final class OverflowPage {
    public static final byte TYPE_OVERFLOW = 2;
    public static final int HEADER_SIZE = 12;
    public static final int MAX_CHUNK_SIZE = DiskManager.PAGE_SIZE - HEADER_SIZE;

    private final byte[] data;
    private final ByteBuffer buf;

    public OverflowPage(byte[] data) {
        this.data = data;
        this.buf = ByteBuffer.wrap(data);
    }

    public static OverflowPage init(byte[] data, int nextPageId, byte[] src, int offset, int length) {
        Arrays.fill(data, (byte) 0);
        OverflowPage page = new OverflowPage(data);
        page.data[0] = TYPE_OVERFLOW;
        page.buf.putInt(4, nextPageId);
        page.buf.putInt(8, length);
        System.arraycopy(src, offset, data, HEADER_SIZE, length);
        return page;
    }

    public boolean isOverflowPage() {
        return data[0] == TYPE_OVERFLOW;
    }

    public int getNextPageId() {
        return buf.getInt(4);
    }

    public int getChunkLength() {
        return buf.getInt(8);
    }

    public void copyPayloadTo(byte[] dest, int destOffset) {
        System.arraycopy(data, HEADER_SIZE, dest, destOffset, getChunkLength());
    }
}
