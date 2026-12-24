package com.seon.seonsql.storage;

import java.nio.ByteBuffer;
import java.util.Arrays;

public final class SlottedPage {
    public static final byte TYPE_DATA = 1;
    public static final int HEADER_SIZE = 20;
    public static final int SLOT_SIZE = 4;
    public static final int OVERFLOW_MARKER = -1;
    public static final int OVERFLOW_POINTER_SIZE = 8;
    public static final int MAX_INLINE_SIZE = 3800;

    private final byte[] data;
    private final ByteBuffer buf;

    public SlottedPage(byte[] data) {
        this.data = data;
        this.buf = ByteBuffer.wrap(data);
    }

    public static SlottedPage init(byte[] data) {
        Arrays.fill(data, (byte) 0);
        SlottedPage page = new SlottedPage(data);
        page.setPageType(TYPE_DATA);
        page.setSlotCount(0);
        page.setFreeStart(HEADER_SIZE);
        page.setFreeEnd(DiskManager.PAGE_SIZE);
        page.setNextPageId(-1);
        page.setLsn(0L);
        return page;
    }

    public byte getPageType() {
        return data[0];
    }

    public void setPageType(byte type) {
        data[0] = type;
    }

    public int getSlotCount() {
        return Short.toUnsignedInt(buf.getShort(2));
    }

    public void setSlotCount(int count) {
        buf.putShort(2, (short) count);
    }

    public int getFreeStart() {
        return Short.toUnsignedInt(buf.getShort(4));
    }

    public void setFreeStart(int freeStart) {
        buf.putShort(4, (short) freeStart);
    }

    public int getFreeEnd() {
        return Short.toUnsignedInt(buf.getShort(6));
    }

    public void setFreeEnd(int freeEnd) {
        buf.putShort(6, (short) freeEnd);
    }

    public int getNextPageId() {
        return buf.getInt(8);
    }

    public void setNextPageId(int nextPageId) {
        buf.putInt(8, nextPageId);
    }

    public long getLsn() {
        return buf.getLong(12);
    }

    public void setLsn(long lsn) {
        buf.putLong(12, lsn);
    }

    public int getSlotOffset(int slotId) {
        return Short.toUnsignedInt(buf.getShort(HEADER_SIZE + slotId * SLOT_SIZE));
    }

    public int getSlotLength(int slotId) {
        return buf.getShort(HEADER_SIZE + slotId * SLOT_SIZE + 2);
    }

    private void setSlot(int slotId, int offset, int length) {
        int pos = HEADER_SIZE + slotId * SLOT_SIZE;
        buf.putShort(pos, (short) offset);
        buf.putShort(pos + 2, (short) length);
    }

    public boolean isSlotAlive(int slotId) {
        if (slotId < 0 || slotId >= getSlotCount()) {
            return false;
        }
        return getSlotLength(slotId) != 0;
    }

    public boolean isOverflowSlot(int slotId) {
        return getSlotLength(slotId) == OVERFLOW_MARKER;
    }

    public int getContiguousFreeSpace() {
        return getFreeEnd() - getFreeStart();
    }

    public int getTotalLivePayloadBytes() {
        int slotCount = getSlotCount();
        int live = 0;
        for (int i = 0; i < slotCount; i++) {
            int len = getSlotLength(i);
            if (len > 0) {
                live += len;
            } else if (len == OVERFLOW_MARKER) {
                live += OVERFLOW_POINTER_SIZE;
            }
        }
        return live;
    }

    public int insertInline(byte[] record) {
        return insertPayload(record, record.length);
    }

    public int insertOverflowPointer(int firstOverflowPageId, int totalLength) {
        byte[] ptr = new byte[OVERFLOW_POINTER_SIZE];
        ByteBuffer pbuf = ByteBuffer.wrap(ptr);
        pbuf.putInt(firstOverflowPageId);
        pbuf.putInt(totalLength);
        return insertPayload(ptr, OVERFLOW_MARKER);
    }

    /** @return true when a payload of this length fits, after a compaction if needed; never changes the page */
    public boolean canInsert(int payloadLength) {
        int slotOverhead = findReusableSlot() == -1 ? SLOT_SIZE : 0;
        if (getContiguousFreeSpace() >= payloadLength + slotOverhead) {
            return true;
        }
        return getInsertableBytes() >= payloadLength;
    }

    /** @return length of the longest payload canInsert accepts; negative when not even a new slot fits */
    public int getInsertableBytes() {
        int slotOverhead = findReusableSlot() == -1 ? SLOT_SIZE : 0;
        return DiskManager.PAGE_SIZE - (HEADER_SIZE + getSlotCount() * SLOT_SIZE + slotOverhead) - getTotalLivePayloadBytes();
    }

    private int findReusableSlot() {
        int slotCount = getSlotCount();
        for (int i = 0; i < slotCount; i++) {
            if (getSlotLength(i) == 0) {
                return i;
            }
        }
        return -1;
    }

    /** @return the slot index that the next insert would assign on this page, without modifying the page */
    public int peekNextSlotId() {
        int reusable = findReusableSlot();
        return reusable != -1 ? reusable : getSlotCount();
    }

    /** Places an inline record at an exact slot index (used by logical WAL recovery and undo). */
    public boolean putInlineAtSlot(int slotId, byte[] record) {
        return putPayloadAtSlot(slotId, record, record.length);
    }

    /** Places an overflow pointer at an exact slot index (used by logical WAL recovery and undo). */
    public boolean putOverflowPointerAtSlot(int slotId, int firstOverflowPageId, int totalLength) {
        byte[] ptr = new byte[OVERFLOW_POINTER_SIZE];
        ByteBuffer pbuf = ByteBuffer.wrap(ptr);
        pbuf.putInt(firstOverflowPageId);
        pbuf.putInt(totalLength);
        return putPayloadAtSlot(slotId, ptr, OVERFLOW_MARKER);
    }

    private boolean putPayloadAtSlot(int slotId, byte[] payload, int storedLengthField) {
        if (slotId < 0) {
            return false;
        }
        int oldSlotCount = getSlotCount();
        int newSlotCount = Math.max(oldSlotCount, slotId + 1);
        int extraSlotBytes = (newSlotCount - oldSlotCount) * SLOT_SIZE;
        int oldLen = slotId < oldSlotCount ? getSlotLength(slotId) : 0;
        int actualOldLen = oldLen == OVERFLOW_MARKER ? OVERFLOW_POINTER_SIZE : Math.max(0, oldLen);

        int liveWithoutThis = getTotalLivePayloadBytes() - actualOldLen;
        int available = DiskManager.PAGE_SIZE - (HEADER_SIZE + newSlotCount * SLOT_SIZE) - liveWithoutThis;
        if (available < payload.length) {
            return false;
        }
        if (slotId < oldSlotCount && oldLen != 0) {
            setSlot(slotId, 0, 0);
        }
        if (getContiguousFreeSpace() < payload.length + extraSlotBytes) {
            compact();
        }
        if (newSlotCount > oldSlotCount) {
            for (int i = oldSlotCount; i < newSlotCount; i++) {
                setSlot(i, 0, 0);
            }
            setSlotCount(newSlotCount);
            setFreeStart(HEADER_SIZE + newSlotCount * SLOT_SIZE);
        }
        int freeEnd = getFreeEnd() - payload.length;
        System.arraycopy(payload, 0, data, freeEnd, payload.length);
        setFreeEnd(freeEnd);
        setSlot(slotId, freeEnd, storedLengthField);
        return true;
    }

    private int insertPayload(byte[] payload, int storedLengthField) {
        if (!canInsert(payload.length)) {
            return -1;
        }
        int slotCount = getSlotCount();
        int reusableSlot = findReusableSlot();
        if (getContiguousFreeSpace() < payload.length + (reusableSlot == -1 ? SLOT_SIZE : 0)) {
            compact();
        }
        int freeEnd = getFreeEnd() - payload.length;
        System.arraycopy(payload, 0, data, freeEnd, payload.length);
        setFreeEnd(freeEnd);
        int targetSlot;
        if (reusableSlot != -1) {
            targetSlot = reusableSlot;
        } else {
            targetSlot = slotCount;
            setSlotCount(slotCount + 1);
            setFreeStart(HEADER_SIZE + (slotCount + 1) * SLOT_SIZE);
        }
        setSlot(targetSlot, freeEnd, storedLengthField);
        return targetSlot;
    }

    public byte[] readInline(int slotId) {
        int len = getSlotLength(slotId);
        if (len <= 0) {
            return null;
        }
        int offset = getSlotOffset(slotId);
        byte[] result = new byte[len];
        System.arraycopy(data, offset, result, 0, len);
        return result;
    }

    public int[] readOverflowPointer(int slotId) {
        int offset = getSlotOffset(slotId);
        return new int[]{buf.getInt(offset), buf.getInt(offset + 4)};
    }

    public boolean updateInline(int slotId, byte[] newRecord) {
        if (!isSlotAlive(slotId)) {
            return false;
        }
        int oldLen = getSlotLength(slotId);
        int actualOldLen = oldLen == OVERFLOW_MARKER ? OVERFLOW_POINTER_SIZE : oldLen;
        if (newRecord.length <= actualOldLen) {
            int offset = getSlotOffset(slotId);
            System.arraycopy(newRecord, 0, data, offset, newRecord.length);
            setSlot(slotId, offset, newRecord.length);
            return true;
        }
        if (getContiguousFreeSpace() >= newRecord.length) {
            int newOffset = getFreeEnd() - newRecord.length;
            System.arraycopy(newRecord, 0, data, newOffset, newRecord.length);
            setFreeEnd(newOffset);
            setSlot(slotId, newOffset, newRecord.length);
            return true;
        }
        int liveWithoutThis = getTotalLivePayloadBytes() - actualOldLen;
        int available = DiskManager.PAGE_SIZE - getFreeStart() - liveWithoutThis;
        if (available < newRecord.length) {
            return false;
        }
        setSlot(slotId, 0, 0);
        compact();
        int newOffset = getFreeEnd() - newRecord.length;
        System.arraycopy(newRecord, 0, data, newOffset, newRecord.length);
        setFreeEnd(newOffset);
        setSlot(slotId, newOffset, newRecord.length);
        return true;
    }

    public boolean updateOverflowPointer(int slotId, int firstOverflowPageId, int totalLength) {
        byte[] ptr = new byte[OVERFLOW_POINTER_SIZE];
        ByteBuffer pbuf = ByteBuffer.wrap(ptr);
        pbuf.putInt(firstOverflowPageId);
        pbuf.putInt(totalLength);
        if (!isSlotAlive(slotId)) {
            return false;
        }
        int oldLen = getSlotLength(slotId);
        int actualOldLen = oldLen == OVERFLOW_MARKER ? OVERFLOW_POINTER_SIZE : oldLen;
        if (OVERFLOW_POINTER_SIZE <= actualOldLen) {
            int offset = getSlotOffset(slotId);
            System.arraycopy(ptr, 0, data, offset, OVERFLOW_POINTER_SIZE);
            setSlot(slotId, offset, OVERFLOW_MARKER);
            return true;
        }
        if (getContiguousFreeSpace() >= OVERFLOW_POINTER_SIZE) {
            int newOffset = getFreeEnd() - OVERFLOW_POINTER_SIZE;
            System.arraycopy(ptr, 0, data, newOffset, OVERFLOW_POINTER_SIZE);
            setFreeEnd(newOffset);
            setSlot(slotId, newOffset, OVERFLOW_MARKER);
            return true;
        }
        int liveWithoutThis = getTotalLivePayloadBytes() - actualOldLen;
        int available = DiskManager.PAGE_SIZE - getFreeStart() - liveWithoutThis;
        if (available < OVERFLOW_POINTER_SIZE) {
            return false;
        }
        setSlot(slotId, 0, 0);
        compact();
        int newOffset = getFreeEnd() - OVERFLOW_POINTER_SIZE;
        System.arraycopy(ptr, 0, data, newOffset, OVERFLOW_POINTER_SIZE);
        setFreeEnd(newOffset);
        setSlot(slotId, newOffset, OVERFLOW_MARKER);
        return true;
    }

    public boolean deleteSlot(int slotId) {
        if (!isSlotAlive(slotId)) {
            return false;
        }
        setSlot(slotId, 0, 0);
        return true;
    }

    public void compact() {
        int slotCount = getSlotCount();
        byte[] temp = new byte[DiskManager.PAGE_SIZE];
        int writePos = DiskManager.PAGE_SIZE;
        for (int i = 0; i < slotCount; i++) {
            int len = getSlotLength(i);
            if (len == 0) {
                continue;
            }
            int byteLen = len == OVERFLOW_MARKER ? OVERFLOW_POINTER_SIZE : len;
            int oldOffset = getSlotOffset(i);
            writePos -= byteLen;
            System.arraycopy(data, oldOffset, temp, writePos, byteLen);
            setSlot(i, writePos, len);
        }
        int freeStart = getFreeStart();
        Arrays.fill(data, freeStart, writePos, (byte) 0);
        System.arraycopy(temp, writePos, data, writePos, DiskManager.PAGE_SIZE - writePos);
        setFreeEnd(writePos);
    }

    public int getLiveRowCount() {
        int count = 0;
        int slotCount = getSlotCount();
        for (int i = 0; i < slotCount; i++) {
            if (getSlotLength(i) != 0) {
                count++;
            }
        }
        return count;
    }
}
