package dev.pocket.android;

import android.util.SparseArray;
import android.view.Display;
import dev.pocket.control.ControlException;
import java.util.List;
import static org.junit.Assert.*;

/** Exercise the provider's real inventory policy without binding any accessibility service. */
public final class QuickWindowFixture {
    public static void verify() throws Exception {
        SparseArray<List<String>> all = new SparseArray<>();
        all.put(8, List.of("Virtual app"));
        for (boolean omitted : List.of(true, false)) {
            if (!omitted) all.put(0, List.of());
            for (int state : List.of(Display.STATE_UNKNOWN, Display.STATE_ON, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND))
                denied(all, 8, state, ControlException.Code.NOT_READY);
            denied(all, 0, Display.STATE_OFF, ControlException.Code.NOT_READY);
            AndroidScreenBackend.requirePublicWindows(all, 8, Display.STATE_OFF, title -> title);
        }
        all.put(0, null);
        denied(all, 8, Display.STATE_OFF, ControlException.Code.NOT_READY);
        all.put(0, java.util.Collections.singletonList(null));
        denied(all, 8, Display.STATE_OFF, ControlException.Code.NOT_READY);
        all.put(0, List.of("Phone app"));
        AndroidScreenBackend.requirePublicWindows(all, 8, Display.STATE_ON, title -> title);
        all.put(0, List.of("Phone app", AndroidScreenBackend.PRIVATE_TITLE));
        denied(all, 8, Display.STATE_ON, ControlException.Code.ACTION_REJECTED);
        denied(all, 8, Display.STATE_OFF, ControlException.Code.ACTION_REJECTED);
        all.put(0, List.of("Phone app"));
        all.put(8, List.of(AndroidScreenBackend.PRIVATE_TITLE));
        denied(all, 0, Display.STATE_ON, ControlException.Code.ACTION_REJECTED);
        all.remove(0);
        denied(all, 8, Display.STATE_OFF, ControlException.Code.ACTION_REJECTED);
        all.put(8, null);
        denied(all, 8, Display.STATE_OFF, ControlException.Code.NOT_READY);

        try {
            AndroidScreenBackend.launchChecked(() -> { throw new SecurityException(); });
            fail("Lost launch denial");
        } catch (ControlException denied) { assertEquals(ControlException.Code.PERMISSION_REQUIRED, denied.code); }
        try {
            AndroidScreenBackend.launchChecked(() -> { throw new IllegalArgumentException(); });
            fail("Lost launch rejection");
        } catch (ControlException denied) { assertEquals(ControlException.Code.ACTION_REJECTED, denied.code); }
    }

    private static void denied(SparseArray<List<String>> all, int target, int state, ControlException.Code code) {
        try {
            AndroidScreenBackend.requirePublicWindows(all, target, state, title -> title);
            fail("Accepted a private or incomplete window inventory");
        } catch (ControlException denied) { assertEquals(code, denied.code); }
    }
}
