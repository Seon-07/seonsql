package com.seon.seonsql.engine;

import com.seon.seonsql.exception.SeonSqlException;
import com.seon.seonsql.exception.SqlState;
import com.seon.seonsql.index.IndexKey;
import com.seon.seonsql.index.KeyReader;
import com.seon.seonsql.storage.BufferPoolManager;
import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.storage.TableHeap;
import com.seon.seonsql.type.RowReader;
import com.seon.seonsql.type.Value;

import java.util.function.Function;

/** Reads index keys from the pages of the table, only the columns of the key. */
record RowKeyReader(TableHeap heap, BufferPoolManager bufferPool, int[] positions) implements KeyReader {
    @Override
    public IndexKey read(RecordId rid) {
        return read(rid, this::keyOf);
    }

    @Override
    public IndexKey readCached(RecordId rid) {
        if (bufferPool.fetchIfCached(rid.pageId()) == null) {
            return null;
        }
        try {
            return read(rid);
        } finally {
            bufferPool.unpinPage(rid.pageId(), false);
        }
    }

    @Override
    public int compare(RecordId rid, IndexKey other) {
        return read(rid, row -> compare(row, other));
    }

    private <T> T read(RecordId rid, Function<RowReader, T> read) {
        T result = heap.readColumns(rid, positions, read);
        if (result == null) {
            throw new SeonSqlException(SqlState.INTERNAL_ERROR,
                    "Index entry without a row at " + rid + " of table " + heap.getMetadata().getTableName());
        }
        return result;
    }

    IndexKey keyOf(RowReader row) {
        Value[] key = new Value[positions.length];
        for (int i = 0; i < key.length; i++) {
            key[i] = row.value(positions[i]);
        }
        return new IndexKey(key);
    }

    private int compare(RowReader row, IndexKey other) {
        Value[] values = other.getValues();
        for (int i = 0; i < positions.length && i < values.length; i++) {
            int cmp = row.compare(positions[i], values[i]);
            if (cmp != 0) {
                return Integer.signum(cmp);
            }
        }
        return 0;
    }
}
