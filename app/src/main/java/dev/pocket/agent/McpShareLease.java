package dev.pocket.agent;

import java.util.function.LongSupplier;

/** Monotonic deadlines, with expiration and extension serialized against revocation. */
final class McpShareLease {
    static final long HARD_MS = 15 * 60_000L;
    static final long IDLE_MS = 5 * 60_000L;
    private final LongSupplier clock;
    private final long hardDeadline;
    private final boolean hasIdleTimeout;
    private long idleDeadline;
    private boolean revoked;

    McpShareLease(LongSupplier clock, boolean hasIdleTimeout) {
        this.clock = clock;
        this.hasIdleTimeout = hasIdleTimeout;
        long start = clock.getAsLong();
        hardDeadline = start + HARD_MS;
        idleDeadline = start + IDLE_MS;
    }
    synchronized long remainingMs() { return remainingAt(clock.getAsLong()); }
    private long remainingAt(long now) {
        if (revoked) return 0;
        long end = hasIdleTimeout ? Math.min(hardDeadline, idleDeadline) : hardDeadline;
        long remaining = end - now;
        if (remaining <= 0) revoked = true;
        return Math.max(0, remaining);
    }
    synchronized boolean active() { return remainingMs() > 0; }
    synchronized boolean used() {
        long now = clock.getAsLong();
        if (remainingAt(now) == 0) return false;
        idleDeadline = now + IDLE_MS;
        return true;
    }
    synchronized void revoke() { revoked = true; }
}
