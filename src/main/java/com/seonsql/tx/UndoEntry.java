package com.seonsql.tx;

import com.seonsql.index.IndexKey;
import com.seonsql.storage.RecordId;

/** One in-memory index mutation, replayed in reverse to undo a statement or transaction. */
public sealed interface UndoEntry permits UndoEntry.IndexInsert, UndoEntry.IndexDelete {
    String tableName();

    String indexName();

    IndexKey key();

    RecordId rid();

    record IndexInsert(String tableName, String indexName, IndexKey key, RecordId rid) implements UndoEntry {
    }

    record IndexDelete(String tableName, String indexName, IndexKey key, RecordId rid) implements UndoEntry {
    }
}
