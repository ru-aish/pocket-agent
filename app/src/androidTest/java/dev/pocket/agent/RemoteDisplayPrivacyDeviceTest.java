package dev.pocket.agent;

import android.content.ComponentName;
import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

/** Verifies the installed bootstrap component without opening a real remote connection. */
@RunWith(AndroidJUnit4.class)
public class RemoteDisplayPrivacyDeviceTest {
    @Test public void privateChatUiIsNotTheRemoteDisplayBootstrap() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String owner="remote-mcp:11111111-1111-1111-1111-111111111111";
        ComponentName remote=AgentDisplayCoordinator.bootstrapActivity(context,owner);
        assertEquals("dev.pocket.agent.RemoteDisplayActivity",remote.getClassName());
        assertTrue(context.getPackageManager().getActivityInfo(remote,0).exported);
        assertEquals(MainActivity.class.getName(),AgentDisplayCoordinator.bootstrapActivity(context,"main").getClassName());
        assertEquals(MainActivity.class.getName(),AgentDisplayCoordinator.bootstrapActivity(context,"dev-mcp").getClassName());
        assertFalse(AgentDisplayCoordinator.isRemoteDisplay(android.view.Display.DEFAULT_DISPLAY));
    }
}
