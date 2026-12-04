package dev.pocket.agent;

import java.util.function.LongSupplier;

/** Serializes idle bookkeeping against manual revocation using a monotonic clock. */
final class McpShareLease {
    static final int DEFAULT_IDLE_MINUTES = 5;
    static final long NO_EXPIRY = Long.MAX_VALUE;
    private final LongSupplier clock;
    private final long idleMs;
    private long idleDeadline;
    private boolean revoked;

    static boolean validIdleMinutes(int minutes) {
        return minutes == 0 || minutes == 5 || minutes == 15 || minutes == 30 || minutes == 60;
    }
    McpShareLease(LongSupplier clock, int idleMinutes) {
        if (!validIdleMinutes(idleMinutes)) throw new IllegalArgumentException("Invalid idle timeout");
        this.clock = clock;
        idleMs = idleMinutes * 60_000L;
        if (idleMs != 0) idleDeadline = clock.getAsLong() + idleMs;
    }
    synchronized long remainingMs() { return remainingAt(clock.getAsLong()); }
    private long remainingAt(long now) {
        if (revoked) return 0;
        if (idleMs == 0) return NO_EXPIRY;
        long remaining = idleDeadline - now;
        if (remaining <= 0) revoked = true;
        return Math.max(0, remaining);
    }
    synchronized boolean active() { return remainingMs() > 0; }
    synchronized boolean used() {
        long now = clock.getAsLong();
        if (remainingAt(now) == 0) return false;
        if (idleMs != 0) idleDeadline = now + idleMs;
        return true;
    }
    synchronized void revoke() { revoked = true; }
}
