package com.seon.seonsql.tx;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionManagerTest {
    @Test
    @DisplayName("Pruning drops only the ids below the horizon, in whatever order they committed, and changes no answer")
    void pruneKeepsAnswers() {
        // given
        TransactionManager transactions = new TransactionManager();
        for (int i = 0; i < 6; i++) {
            transactions.begin();
        }
        for (long txId : new long[] {5, 1, 6, 3}) {
            transactions.markCommitted(txId);
        }
        transactions.markAborted(2);

        // when
        transactions.pruneCommittedBefore(transactions.safeGcHorizon());

        // then
        assertEquals(2, transactions.trackedCommitCount());
        assertTrue(transactions.isCommitted(1) && transactions.isCommitted(3));
        assertFalse(transactions.isCommitted(4));
        assertTrue(transactions.isCommitted(5) && transactions.isCommitted(6));
        assertFalse(transactions.isCommitted(7));
    }
}
