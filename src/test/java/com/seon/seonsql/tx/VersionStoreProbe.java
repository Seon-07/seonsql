package com.seon.seonsql.tx;

import com.seon.seonsql.storage.RecordId;
import com.seon.seonsql.tx.MvccVersionStore.VersionNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Looks at all versions and at what waits for the collection, for tests of other packages. */
public final class VersionStoreProbe {
    private VersionStoreProbe() {
    }

    /** @return how many changes wait for the collection */
    public static int countPending(MvccVersionStore store) {
        return store.findPending().stream().mapToInt(RowChanges::size).sum();
    }

    /**
     * Asserts that every version belongs to a running transaction or waits for the collection; no statement may be running.
     * @return the number of versions
     */
    public static int assertNoneForgotten(MvccVersionStore store, TransactionManager transactions, List<String> tables) {
        Set<String> pending = new HashSet<>();
        for (RowChanges changes : store.findPending()) {
            for (int i = 0; i < changes.size(); i++) {
                pending.add(changes.tableKey(i) + changes.rid(i));
            }
        }
        int versions = 0;
        for (String table : tables) {
            for (RecordId rid : store.findVersionedRows(table)) {
                versions++;
                VersionNode head = store.getHead(table, rid);
                for (VersionNode version = head; version != null; version = version.prev()) {
                    boolean isSeenByAll = version.txId() == 0 && !version.deleted();
                    boolean isRunning = version.txId() > 0 && transactions.isActive(version.txId());
                    assertTrue(isSeenByAll || isRunning || pending.contains(table + rid), table + " " + rid + " " + head);
                }
            }
        }
        return versions;
    }
}
