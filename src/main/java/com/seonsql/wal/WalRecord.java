package com.seonsql.wal;

public record WalRecord(long lsn, long txId, WalRecordType type, int pageId, byte[] payload) {
}
