package com.seon.seonsql.storage;

/**
 * Room in the pages of a table when last looked at, one byte for each; only a hint, an insert always asks the page itself.
 * @implNote a tree by page number whose nodes know the most room below them, so a search does not grow with the table
 */
final class FreeSpaceHints {
    private static final int BITS = 6;
    private static final int FAN_OUT = 1 << BITS;
    /** Up to this many bytes a step of a stored byte stands for 4 bytes, from there on for 29. */
    private static final int FINE_BYTES = 512;

    /** Null while no page is known. */
    private Node root;

    synchronized void record(int pageId, int freeBytes) {
        if (root == null) {
            root = new Node((31 - Integer.numberOfLeadingZeros(pageId | 1)) / BITS * BITS);
        }
        while (pageId >>> root.shift >= FAN_OUT) {
            Node upper = new Node(root.shift + BITS);
            upper.children[0] = root;
            upper.steps[0] = (byte) root.most();
            root = upper;
        }
        root.record(pageId, steps(Math.max(0, freeBytes)));
    }

    /** @return a page with little more room than needed, or -1 when no page has enough */
    synchronized int findPage(int neededBytes) {
        int needed = steps(neededBytes - 1) + 1;
        int pageId = 0;
        for (Node node = root; node != null; ) {
            int best = -1;
            int bestSteps = Integer.MAX_VALUE;
            for (int i = 0; i < FAN_OUT; i++) {
                int steps = node.steps[i] & 0xFF;
                if (steps >= needed && steps < bestSteps) {
                    best = i;
                    bestSteps = steps;
                }
            }
            if (best == -1) {
                return -1;
            }
            pageId |= best << node.shift;
            if (node.children == null) {
                return pageId;
            }
            node = node.children[best];
        }
        return -1;
    }

    synchronized void clear() {
        root = null;
    }

    /** @return 0 to 251, rounded down */
    private static int steps(int bytes) {
        return bytes < FINE_BYTES ? bytes / 4 : FINE_BYTES / 4 + (bytes - FINE_BYTES) / 29;
    }

    private static final class Node {
        /** Bits of the page number below the ones that choose an entry of this node. */
        private final int shift;
        private final byte[] steps = new byte[FAN_OUT];
        /** Null in a node whose entries are pages. */
        private final Node[] children;

        private Node(int shift) {
            this.shift = shift;
            this.children = shift == 0 ? null : new Node[FAN_OUT];
        }

        /** @return the most room below this node after it */
        private int record(int pageId, int pageSteps) {
            int i = pageId >>> shift & FAN_OUT - 1;
            int most = pageSteps;
            if (children != null) {
                if (children[i] == null) {
                    children[i] = new Node(shift - BITS);
                }
                most = children[i].record(pageId, pageSteps);
            }
            steps[i] = (byte) most;
            return most();
        }

        private int most() {
            int most = 0;
            for (byte step : steps) {
                most = Math.max(most, step & 0xFF);
            }
            return most;
        }
    }
}
