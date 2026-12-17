package com.seonsql.tx;

import com.seonsql.exception.SeonSqlException;
import com.seonsql.exception.SqlState;
import com.seonsql.tx.LockManager.LockHandle;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LockManagerTest {
    @Test
    @DisplayName("The semaphore of a table name nobody holds is discarded")
    void discardRemovesUnusedEntry() {
        // given
        LockManager locks = new LockManager(200);
        for (int i = 0; i < 100; i++) {
            locks.acquireRead("ghost_" + i).release();
        }

        // when
        for (int i = 0; i < 100; i++) {
            locks.discardIfUnused("ghost_" + i);
        }

        // then
        assertEquals(0, locks.trackedTableCount());
    }

    @Test
    @DisplayName("A held table lock is never discarded, and a writer taken after a discard still excludes readers")
    void discardKeepsHeldLockAndExclusion() {
        // given
        LockManager locks = new LockManager(200);
        LockHandle reader = locks.acquireRead("t");

        // when
        locks.discardIfUnused("t");
        int trackedWhileHeld = locks.trackedTableCount();
        reader.release();
        locks.discardIfUnused("t");
        LockHandle writer = locks.acquireWrite("t");
        SeonSqlException blocked = assertThrows(SeonSqlException.class, () -> locks.acquireRead("t"));
        writer.release();

        // then
        assertEquals(1, trackedWhileHeld);
        assertEquals(SqlState.LOCK_TIMEOUT, blocked.getSqlState());
    }
}
