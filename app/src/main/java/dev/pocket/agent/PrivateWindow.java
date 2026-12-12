package dev.pocket.agent;

import dev.pocket.control.ControlException;
import java.util.LinkedHashSet;

/** Main-process gate for Pocket's own automation only. Do not change system accessibility settings. */
final class PrivateWindow {
    private static int visible;
    private static long epoch;
    private static final LinkedHashSet<String> snapshots = new LinkedHashSet<>();

    static synchronized void enter() {
        visible++;
        epoch++;
        snapshots.clear();
    }

    static synchronized void leave() { visible--; }

    static synchronized long check() throws ControlException {
        if (visible > 0) throw new ControlException(ControlException.Code.ACTION_REJECTED,
            "A private Pocket screen is open");
        return epoch;
    }

    static synchronized void observed(long started, String id) throws ControlException {
        if (started != check()) throw stale();
        snapshots.add(id);
        if (snapshots.size() > 256) snapshots.remove(snapshots.iterator().next());
    }

    static synchronized void verify(String id) throws ControlException {
        check();
        if (!snapshots.contains(id)) throw stale();
    }

    private static ControlException stale() {
        return new ControlException(ControlException.Code.STALE_OBSERVATION, "Observe the screen again");
    }
}
