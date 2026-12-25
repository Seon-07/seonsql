package com.seon.seonsql.storage;

import com.seon.seonsql.type.RowReader;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Header, template, slots, room, rows. A slot is 12 bits of position and 12 bits of length: 0 while it is free,
 * and with the length 0xFFF for a pointer to an overflow chain.
 */
public final class SlottedPage {
    public static final byte TYPE_DATA = 3;
    public static final int HEADER_SIZE = 10;
    public static final int SLOT_SIZE = 3;
    public static final int OVERFLOW_POINTER_SIZE = 8;
    public static final int MAX_INLINE_SIZE = 3800;
    /** A slot is added only while every other one holds a row of at least one byte. */
    public static final int MAX_SLOTS = (DiskManager.PAGE_SIZE - HEADER_SIZE) / (SLOT_SIZE + 1);

    private static final int SLOT_COUNT_AT = 2;
    private static final int FREE_END_AT = 4;
    private static final int TEMPLATE_LENGTH_AT = 6;
    private static final int FREE_SLOTS_AT = 8;
    private static final int OVERFLOW_LENGTH = 0xFFF;

    private final byte[] data;

    public SlottedPage(byte[] data) {
        this.data = data;
    }

    public static SlottedPage init(byte[] data, PageTemplate template) {
        byte[] bytes = template.bytes();
        Arrays.fill(data, (byte) 0);
        data[0] = TYPE_DATA;
        System.arraycopy(bytes, 0, data, HEADER_SIZE, bytes.length);
        SlottedPage page = new SlottedPage(data);
        page.setShort(FREE_END_AT, DiskManager.PAGE_SIZE);
        page.setShort(TEMPLATE_LENGTH_AT, bytes.length);
        return page;
    }

    private int getShort(int at) {
        return (data[at] & 0xFF) << 8 | data[at + 1] & 0xFF;
    }

    private void setShort(int at, int value) {
        data[at] = (byte) (value >> 8);
        data[at + 1] = (byte) value;
    }

    public byte getPageType() {
        return data[0];
    }

    /** Never changes after init, so whoever has read it once may keep it for as long as the page exists. */
    public PageTemplate readTemplate() {
        return PageTemplate.read(data, HEADER_SIZE, getShort(TEMPLATE_LENGTH_AT));
    }

    public int getSlotCount() {
        return getShort(SLOT_COUNT_AT);
    }

    public int getLiveRowCount() {
        return getSlotCount() - getShort(FREE_SLOTS_AT);
    }

    /** @return the position after the last slot */
    public int getFreeStart() {
        return slotAt(getSlotCount());
    }

    /** @return the position of the first row */
    public int getFreeEnd() {
        return getShort(FREE_END_AT);
    }

    private int slotAt(int slotId) {
        return HEADER_SIZE + getShort(TEMPLATE_LENGTH_AT) + slotId * SLOT_SIZE;
    }

    private int getSlot(int slotId) {
        int at = slotAt(slotId);
        return (data[at] & 0xFF) << 16 | (data[at + 1] & 0xFF) << 8 | data[at + 2] & 0xFF;
    }

    private void setSlot(int slotId, int slot) {
        int freed = (slot == 0 ? 1 : 0) - (getSlot(slotId) == 0 ? 1 : 0);
        setShort(FREE_SLOTS_AT, getShort(FREE_SLOTS_AT) + freed);
        int at = slotAt(slotId);
        data[at] = (byte) (slot >> 16);
        data[at + 1] = (byte) (slot >> 8);
        data[at + 2] = (byte) slot;
    }

    public int getSlotOffset(int slotId) {
        return getSlot(slotId) >> 12;
    }

    private static int payloadLength(int slot) {
        int length = slot & OVERFLOW_LENGTH;
        return length == OVERFLOW_LENGTH ? OVERFLOW_POINTER_SIZE : length;
    }

    public boolean isSlotAlive(int slotId) {
        return slotId >= 0 && slotId < getSlotCount() && getSlot(slotId) != 0;
    }

    public boolean isOverflowSlot(int slotId) {
        return (getSlot(slotId) & OVERFLOW_LENGTH) == OVERFLOW_LENGTH;
    }

    public int getContiguousFreeSpace() {
        return getFreeEnd() - getFreeStart();
    }

    public int getTotalLivePayloadBytes() {
        int slotCount = getSlotCount();
        int live = 0;
        for (int i = 0; i < slotCount; i++) {
            live += payloadLength(getSlot(i));
        }
        return live;
    }

    /** @return true when a payload of this length fits, after a compaction if needed; never changes the page */
    public boolean canInsert(int payloadLength) {
        int slotOverhead = getShort(FREE_SLOTS_AT) == 0 ? SLOT_SIZE : 0;
        return getContiguousFreeSpace() >= payloadLength + slotOverhead || getInsertableBytes() >= payloadLength;
    }

    /** @return length of the longest payload canInsert accepts; negative when not even a new slot fits */
    public int getInsertableBytes() {
        int slotOverhead = getShort(FREE_SLOTS_AT) == 0 ? SLOT_SIZE : 0;
        return DiskManager.PAGE_SIZE - getFreeStart() - slotOverhead - getTotalLivePayloadBytes();
    }

    /** @return the slot index that the next insert would assign on this page, without modifying the page */
    public int peekNextSlotId() {
        int slotCount = getSlotCount();
        if (getShort(FREE_SLOTS_AT) > 0) {
            for (int i = 0; i < slotCount; i++) {
                if (getSlot(i) == 0) {
                    return i;
                }
            }
        }
        return slotCount;
    }

    /** @return the slot of the payload, or -1 when it does not fit */
    public int insertInline(byte[] payload) {
        int slotId = peekNextSlotId();
        return put(slotId, payload, payload.length) ? slotId : -1;
    }

    /** @return the slot of the pointer, or -1 when it does not fit */
    public int insertOverflowPointer(int firstOverflowPageId, int totalLength) {
        int slotId = peekNextSlotId();
        return putOverflowPointerAtSlot(slotId, firstOverflowPageId, totalLength) ? slotId : -1;
    }

    /** Fills an exact slot, adding those before it that are missing; used by recovery. */
    public boolean putInlineAtSlot(int slotId, byte[] payload) {
        return put(slotId, payload, payload.length);
    }

    /** Fills an exact slot, adding those before it that are missing; used by recovery. */
    public boolean putOverflowPointerAtSlot(int slotId, int firstOverflowPageId, int totalLength) {
        byte[] pointer = ByteBuffer.allocate(OVERFLOW_POINTER_SIZE).putInt(firstOverflowPageId).putInt(totalLength).array();
        return put(slotId, pointer, OVERFLOW_LENGTH);
    }

    public boolean updateInline(int slotId, byte[] payload) {
        return isSlotAlive(slotId) && put(slotId, payload, payload.length);
    }

    public boolean updateOverflowPointer(int slotId, int firstOverflowPageId, int totalLength) {
        return isSlotAlive(slotId) && putOverflowPointerAtSlot(slotId, firstOverflowPageId, totalLength);
    }

    /** @return false, with the page unchanged, when the payload does not fit instead of what the slot holds */
    private boolean put(int slotId, byte[] payload, int storedLength) {
        int slotCount = getSlotCount();
        int slot = slotId < slotCount ? getSlot(slotId) : 0;
        int offset = slot >> 12;
        if (slot == 0 || payload.length > payloadLength(slot)) {
            int newSlots = Math.max(0, slotId + 1 - slotCount);
            int needed = payload.length + newSlots * SLOT_SIZE;
            if (getContiguousFreeSpace() < needed) {
                int live = getTotalLivePayloadBytes() - payloadLength(slot);
                if (DiskManager.PAGE_SIZE - getFreeStart() - live < needed) {
                    return false;
                }
                if (slot != 0) {
                    setSlot(slotId, 0);
                }
                compact();
            }
            Arrays.fill(data, slotAt(slotCount), slotAt(slotCount + newSlots), (byte) 0);
            setShort(SLOT_COUNT_AT, slotCount + newSlots);
            setShort(FREE_SLOTS_AT, getShort(FREE_SLOTS_AT) + newSlots);
            offset = getFreeEnd() - payload.length;
            setShort(FREE_END_AT, offset);
        }
        System.arraycopy(payload, 0, data, offset, payload.length);
        setSlot(slotId, offset << 12 | storedLength);
        return true;
    }

    /** @return the bytes as stored, to be read with the template of the page; null for a free or an overflow slot */
    public byte[] readInline(int slotId) {
        int slot = getSlot(slotId);
        int length = slot & OVERFLOW_LENGTH;
        if (slot == 0 || length == OVERFLOW_LENGTH) {
            return null;
        }
        byte[] payload = new byte[length];
        System.arraycopy(data, slot >> 12, payload, 0, length);
        return payload;
    }

    /** Prepares a reader for the rows of this page, whose bytes must not change while it reads them. */
    public void readTemplate(RowReader reader) {
        reader.template(data, HEADER_SIZE, getShort(TEMPLATE_LENGTH_AT));
    }

    /** Sends a reader with the template of this page to the row of an inline slot. */
    public void readRow(int slotId, RowReader reader) {
        int slot = getSlot(slotId);
        reader.row(data, slot >> 12, slot & OVERFLOW_LENGTH);
    }

    public int[] readOverflowPointer(int slotId) {
        return readOverflowPointer(data, getSlotOffset(slotId));
    }

    static int[] readOverflowPointer(byte[] bytes, int at) {
        ByteBuffer pointer = ByteBuffer.wrap(bytes, at, OVERFLOW_POINTER_SIZE);
        return new int[]{pointer.getInt(), pointer.getInt()};
    }

    int getTemplateLength() {
        return getShort(TEMPLATE_LENGTH_AT);
    }

    int getPayloadLength(int slotId) {
        return payloadLength(getSlot(slotId));
    }

    /** Copies the template and behind it the payload of a slot to the start of an array that has room for both. */
    void copyRow(int slotId, byte[] into) {
        System.arraycopy(data, HEADER_SIZE, into, 0, getTemplateLength());
        System.arraycopy(data, getSlotOffset(slotId), into, getTemplateLength(), getPayloadLength(slotId));
    }

    public boolean deleteSlot(int slotId) {
        if (!isSlotAlive(slotId)) {
            return false;
        }
        setSlot(slotId, 0);
        return true;
    }

    /** Moves the rows together at the end of the page without changing a byte of them. */
    public void compact() {
        int slotCount = getSlotCount();
        byte[] old = data.clone();
        int end = DiskManager.PAGE_SIZE;
        for (int i = 0; i < slotCount; i++) {
            int slot = getSlot(i);
            if (slot != 0) {
                int length = payloadLength(slot);
                end -= length;
                System.arraycopy(old, slot >> 12, data, end, length);
                setSlot(i, end << 12 | slot & OVERFLOW_LENGTH);
            }
        }
        Arrays.fill(data, getFreeStart(), end, (byte) 0);
        setShort(FREE_END_AT, end);
    }
}
