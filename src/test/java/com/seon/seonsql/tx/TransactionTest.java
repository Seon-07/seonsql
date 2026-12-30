package com.seon.seonsql.tx;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TransactionTest {
    @Test
    @DisplayName("A failed statement gives back exactly the row locks it added, in the order it took them")
    void rowLocksOfStatements() {
        for (long seed = 0; seed < 300; seed++) {
            // given
            Random random = new Random(seed);
            Transaction tx = new Transaction(1);
            Set<Long> held = new LinkedHashSet<>();
            List<Long> added = new ArrayList<>();

            // when / then
            for (int i = 0; i < 400; i++) {
                long key = 1 + random.nextInt(60);
                int action = random.nextInt(20);
                if (action < 12) {
                    boolean isNew = held.add(key);
                    tx.registerRowLock(isNew ? key : -key);
                    if (isNew && tx.isInStatement()) {
                        added.add(key);
                    }
                } else if (action < 15) {
                    tx.unregisterRowLock(key);
                    held.remove(key);
                    added.remove(key);
                } else if (!tx.isInStatement()) {
                    tx.markStatementUndo();
                    tx.enterStatement();
                } else {
                    tx.exitStatement();
                    if (action < 18) {
                        tx.clearStatementAddedRowLocks();
                    } else {
                        assertEquals(added, keys(tx.takeStatementAddedRowLocks()), "seed " + seed);
                        added.forEach(held::remove);
                    }
                    added.clear();
                }
            }
            assertEquals(new ArrayList<>(held), keys(tx.takeAllRowLocks()), "seed " + seed);
            assertEquals(List.of(), keys(tx.takeAllRowLocks()));
        }
    }

    @Test
    @DisplayName("A transaction that did nothing answers like one with empty collections")
    void nothingDone() {
        // given
        Transaction tx = new Transaction(1);

        // when
        tx.truncateRowUndoLog(0);
        tx.unregisterRowLock(5);
        tx.forgetTxImage(3);

        // then
        assertTrue(tx.getDirtyPages().isEmpty() && tx.getRowUndoLog().isEmpty());
        assertFalse(tx.captureBeforeImage(3, new byte[1]));
        assertEquals(Set.of(3), tx.getDirtyPages());
        assertNull(tx.removeStatementReadLock("t"));
        assertEquals(Set.of(), tx.releaseStatementLocks());
        assertEquals(Set.of(), tx.releaseWriteLocks());
    }

    @Test
    @DisplayName("Released table locks are named once and released once, also when a statement follows")
    void tableLocks() {
        // given
        Transaction tx = new Transaction(1);
        List<String> released = new ArrayList<>();

        // when
        tx.registerStatementReadLock("A", () -> released.add("read a"));
        tx.registerStatementReadLock("b", () -> released.add("read b"));
        Set<String> first = tx.releaseStatementLocks();
        tx.registerStatementReadLock("b", () -> released.add("read b again"));
        tx.registerWriteLock("C", () -> released.add("write c"));
        boolean hasLocks = tx.hasStatementReadLock("B") && tx.hasWriteLock("c") && !tx.hasStatementReadLock("a");
        Set<String> second = tx.releaseStatementLocks();
        Set<String> written = tx.releaseWriteLocks();
        Set<String> again = tx.releaseWriteLocks();

        // then
        assertEquals(Set.of("a", "b"), first);
        assertTrue(hasLocks);
        assertEquals(Set.of("b"), second);
        assertEquals(Set.of("c"), written);
        assertEquals(Set.of(), again);
        assertEquals(List.of("read a", "read b", "read b again", "write c"), released);
        assertFalse(tx.hasStatementReadLock("b") || tx.hasWriteLock("c"));
    }

    @Test
    @DisplayName("A statement whose locks could not be released stays open, and releasing them again ends it")
    void failedReleaseIsRepeated() {
        // given
        Transaction tx = new Transaction(1);
        List<String> released = new ArrayList<>();
        boolean[] isOutOfStack = {true};
        tx.openStatement();
        tx.registerStatementReadLock("a", () -> {
            if (isOutOfStack[0]) {
                throw new StackOverflowError();
            }
            released.add("read a");
        });

        // when
        assertThrows(StackOverflowError.class, tx::releaseStatementLocks);
        boolean isOpenAfterFailure = tx.isStatementOpenHere();
        isOutOfStack[0] = false;
        Set<String> names = tx.releaseStatementLocks();

        // then
        assertTrue(isOpenAfterFailure);
        assertFalse(tx.isStatementOpenHere());
        assertEquals(Set.of("a"), names);
        assertEquals(List.of("read a"), released);
    }

    private static List<Long> keys(long[] keys) {
        return Arrays.stream(keys).takeWhile(key -> key != 0).boxed().toList();
    }
}
