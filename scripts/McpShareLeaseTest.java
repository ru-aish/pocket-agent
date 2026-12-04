package dev.pocket.agent;

/** Standalone test; no Android SDK, network, or real elapsed waits. */
final class McpShareLeaseTest {
    public static void main(String[] args) {
        long[] time = {0};
        McpShareLease idle = new McpShareLease(() -> time[0], true);
        time[0] = McpShareLease.IDLE_MS - 1;
        check(idle.active(), "active before idle deadline");
        time[0]++;
        check(!idle.active() && !idle.used(), "expired lease cannot be revived");

        time[0] = 0;
        McpShareLease busy = new McpShareLease(() -> time[0], true);
        for (int minute = 4; minute <= 12; minute += 4) {
            time[0] = minute * 60_000L;
            check(busy.used(), "successful use extends the idle deadline");
        }
        time[0] = McpShareLease.HARD_MS - 1;
        check(busy.used() && busy.remainingMs() == 1, "use cannot extend the hard cap");
        time[0]++;
        check(!busy.active() && !busy.used(), "hard cap applies despite regular use");

        time[0] = 0;
        McpShareLease usb = new McpShareLease(() -> time[0], false);
        time[0] = McpShareLease.IDLE_MS;
        check(usb.active(), "USB retains the existing hard-cap-only policy");
        usb.revoke();
        check(!usb.active() && !usb.used(), "manual stop immediately revokes access");
        System.out.println("MCP lease checks passed");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
