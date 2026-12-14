package com.seonsql.tx;

import com.seonsql.catalog.TableMetadata;
import com.seonsql.storage.RecordId;
import com.seonsql.type.Value;

public sealed interface UndoEntry permits
        UndoEntry.InsertUndo,
        UndoEntry.UpdateUndo,
        UndoEntry.DeleteUndo,
        UndoEntry.CreateTableUndo,
        UndoEntry.DropTableUndo {

    record InsertUndo(String tableName, RecordId insertedRid, Value[] insertedValues) implements UndoEntry {
    }

    record UpdateUndo(String tableName, RecordId currentRid, byte[] oldRowBytes, Value[] oldValues, Value[] newValues) implements UndoEntry {
    }

    record DeleteUndo(String tableName, byte[] deletedRowBytes, Value[] deletedValues) implements UndoEntry {
    }

    record CreateTableUndo(String tableName) implements UndoEntry {
    }

    record DropTableUndo(TableMetadata metadata) implements UndoEntry {
    }
}
