package com.seon.seonsql.net;

/** Lets one warning through per interval, so a failure that repeats cannot flood the log. */
final class WarningGate {
    private final long intervalNanos;
    private long opensAtNanos = System.nanoTime();
    private long heldBack;

    WarningGate(long intervalMs) {
        this.intervalNanos = intervalMs * 1_000_000;
    }

    /** @return text to append to the warning (how many were held back before it), null when it must not be logged */
    synchronized String pass() {
        long now = System.nanoTime();
        if (now - opensAtNanos < 0) {
            heldBack++;
            return null;
        }
        opensAtNanos = now + intervalNanos;
        String suffix = heldBack == 0 ? "" : " (" + heldBack + " more since the last warning)";
        heldBack = 0;
        return suffix;
    }
}
