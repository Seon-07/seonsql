package com.seon.seonsql.index;

import com.seon.seonsql.storage.RecordId;

/** Reads the key of a row from the table, because an index keeps only the place of the row. */
public interface KeyReader {
    /** @throws com.seon.seonsql.exception.SeonSqlException INTERNAL_ERROR when there is no row at rid */
    IndexKey read(RecordId rid);

    /** @return the key, or null when the page of the row is not in memory */
    IndexKey readCached(RecordId rid);

    /** Compares the key of the row with other by the leading values both have. */
    default int compare(RecordId rid, IndexKey other) {
        return read(rid).comparePrefix(other);
    }
}
