package com.seon.seonsql.wal;

/** @param slotId slot of the row in the page, or -1 for a type that is not about one row */
public record WalRecord(long txId, WalRecordType type, int pageId, int slotId, byte[] payload) {
}
