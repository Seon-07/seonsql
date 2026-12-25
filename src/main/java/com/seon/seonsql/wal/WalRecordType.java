package com.seon.seonsql.wal;

public enum WalRecordType {
    BEGIN(1),
    PAGE_BEFORE(2),
    PAGE_AFTER(3),
    CATALOG_SNAPSHOT(4),
    COMMIT(5),
    ROLLBACK(6),
    CHECKPOINT(7),
    SEQUENCE_ADVANCE(8),
    PAGE_INIT(9),
    ROW_INSERT(10),
    ROW_DELETE(12),
    TABLE_ADD_PAGE(13),
    AUTO_INC_ADVANCE(14);

    private final byte code;

    WalRecordType(int code) {
        this.code = (byte) code;
    }

    public byte getCode() {
        return code;
    }

    /** @return true when the record is about one row and so names its slot */
    boolean hasSlot() {
        return this == ROW_INSERT || this == ROW_DELETE;
    }

    public static WalRecordType fromCode(byte code) {
        for (WalRecordType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return null;
    }
}
