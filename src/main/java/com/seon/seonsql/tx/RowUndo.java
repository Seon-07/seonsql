package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;

/**
 * Logical undo record for one DML row mutation, enabling concurrent writers on the same 4KB page
 * and exact statement-level or transaction-level rollback without overwriting other transactions.
 * An UPDATE is the Insert of the new version followed by the Delete of the old one.
 */
public sealed interface RowUndo {
    String tableName();

    record Insert(String tableName, RecordId rid, byte[] rowBytes) implements RowUndo {
    }

    record Delete(String tableName, RecordId rid, byte[] oldBytes) implements RowUndo {
    }
}
