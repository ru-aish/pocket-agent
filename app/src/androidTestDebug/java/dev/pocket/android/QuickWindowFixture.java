package dev.pocket.android;

import android.util.SparseArray;
import dev.pocket.control.ControlException;
import java.util.List;
import static org.junit.Assert.*;

/** Exercise the provider's real inventory policy without binding any accessibility service. */
public final class QuickWindowFixture {
    public static void verify() throws Exception {
        SparseArray<List<String>> all = new SparseArray<>();
        all.put(8, List.of("Virtual app"));
        denied(all, ControlException.Code.NOT_READY);
        all.put(0, List.of("Phone app"));
        AndroidScreenBackend.requirePublicWindows(all, title -> title);
        all.put(0, List.of("Phone app", AndroidScreenBackend.PRIVATE_TITLE));
        denied(all, ControlException.Code.ACTION_REJECTED);
        all.put(0, List.of("Phone app"));
        all.put(8, List.of(AndroidScreenBackend.PRIVATE_TITLE));
        denied(all, ControlException.Code.ACTION_REJECTED);
        all.put(8, null);
        denied(all, ControlException.Code.NOT_READY);
    }

    private static void denied(SparseArray<List<String>> all, ControlException.Code code) {
        try {
            AndroidScreenBackend.requirePublicWindows(all, title -> title);
            fail("Accepted a private or incomplete window inventory");
        } catch (ControlException denied) { assertEquals(code, denied.code); }
    }
}
