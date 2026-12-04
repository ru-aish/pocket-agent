package dev.pocket.agent;

/** Standalone test; no Android SDK, network, or real elapsed waits. */
final class McpShareLeaseTest {
    public static void main(String[] args) {
        long[] time = {0};
        final long minute = 60_000L;
        McpShareLease idle = new McpShareLease(() -> time[0], McpShareLease.DEFAULT_IDLE_MINUTES);
        time[0] = 5 * minute - 1;
        check(idle.active(), "active before idle deadline");
        time[0]++;
        check(!idle.active() && !idle.used(), "expired lease cannot be revived");

        time[0] = 0;
        McpShareLease busy = new McpShareLease(() -> time[0], 15);
        for (int m = 14; m <= 70; m += 14) {
            time[0] = m * minute;
            check(busy.used(), "successful use extends the idle deadline without a total cap");
        }
        time[0] = 84 * minute + minute - 1;
        check(busy.remainingMs() == 1, "configured deadline measured from last operation");
        time[0]++;
        check(!busy.active(), "session eventually expires without activity");

        time[0] = 0;
        McpShareLease never = new McpShareLease(() -> time[0], 0);
        time[0] = 7 * 24 * 60 * minute;
        check(never.active() && never.remainingMs() == McpShareLease.NO_EXPIRY, "Never has no idle deadline");
        never.revoke();
        check(!never.active() && !never.used(), "Stop revokes a Never session immediately");
        check(McpShareLease.validIdleMinutes(30) && McpShareLease.validIdleMinutes(60)
            && !McpShareLease.validIdleMinutes(-1) && !McpShareLease.validIdleMinutes(1), "only listed options accepted");
        System.out.println("MCP lease checks passed");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
