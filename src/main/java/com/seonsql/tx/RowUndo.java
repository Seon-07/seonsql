package com.seonsql.tx;

import com.seonsql.storage.RecordId;

/**
 * Logical undo record for one DML row mutation, enabling concurrent writers on the same 4KB page
 * and exact statement-level or transaction-level rollback without overwriting other transactions.
 */
public sealed interface RowUndo {
    String tableName();

    record Insert(String tableName, RecordId rid, byte[] rowBytes) implements RowUndo {
    }

    record Delete(String tableName, RecordId rid, byte[] oldBytes) implements RowUndo {
    }

    record Update(String tableName, RecordId oldRid, RecordId newRid, byte[] oldBytes, byte[] newBytes) implements RowUndo {
    }
}
