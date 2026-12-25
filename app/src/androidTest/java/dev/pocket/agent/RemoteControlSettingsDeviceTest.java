package dev.pocket.agent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Switch;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public final class RemoteControlSettingsDeviceTest {
    @Test public void savedNgrokTokenEncryptedAndReusableAcrossInstances() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        // Isolated emulator only; don't alter real-device credentials.
        Assume.assumeTrue(android.os.Build.FINGERPRINT.contains("generic")||android.os.Build.HARDWARE.contains("ranchu"));
        Context context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        SharedPreferences prefs=context.getSharedPreferences("development-bridge-secrets",Context.MODE_PRIVATE);
        String previous=prefs.getString("ngrok",null);
        Class<?> type=Class.forName("dev.pocket.agent.DevSecrets");
        Constructor<?> constructor=type.getDeclaredConstructor(Context.class);constructor.setAccessible(true);
        Method write=type.getDeclaredMethod("write",String.class,String.class);write.setAccessible(true);
        Method read=type.getDeclaredMethod("ngrok");read.setAccessible(true);
        String fixture="synthetic-token-not-valid";
        try {
            write.invoke(constructor.newInstance(context),"ngrok",fixture);
            assertNotEquals(fixture,prefs.getString("ngrok",""));
            assertEquals(fixture,read.invoke(constructor.newInstance(context)));
        } finally {
            SharedPreferences.Editor editor=prefs.edit();
            if(previous==null)editor.remove("ngrok");else editor.putString("ngrok",previous);
            editor.commit();
        }
    }

    @Test public void domainValidationRejectsNonHttpsOrCredentialBearingUrls() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        Method normalize=Class.forName("dev.pocket.agent.DevSecrets").getDeclaredMethod("normalizeDomain",String.class);
        normalize.setAccessible(true);
        assertEquals("example.ngrok-free.dev",normalize.invoke(null,"https://Example.ngrok-free.dev/"));
        assertEquals("",normalize.invoke(null,""));
        for(String invalid:new String[]{"http://example.com","https://user@example.com","https://example.com:123","https://example.com/path","https://example.com?q=1","https://127.0.0.1","*.example.com"}){
            try {normalize.invoke(null,invalid);fail("Accepted malformed domain: "+invalid);}
            catch(InvocationTargetException expected){assertTrue(expected.getCause() instanceof Exception);}
        }
    }

    private Switch findSwitch(View view,String label){
        if(view instanceof Switch && label.equals(((Switch)view).getText().toString()))return (Switch)view;
        if(view instanceof ViewGroup){ViewGroup group=(ViewGroup)view;for(int i=0;i<group.getChildCount();i++){
            Switch found=findSwitch(group.getChildAt(i),label);if(found!=null)return found;
        }}
        return null;
    }
    @Test public void settingsEntryDefaultsToOffAndViewOnly() throws Exception {
        Assume.assumeTrue(BuildConfig.DEVELOPMENT_TOOLS);
        android.app.Instrumentation instrumentation=InstrumentationRegistry.getInstrumentation();
        Context context=instrumentation.getTargetContext();
        Intent entry=new Intent().setClassName(context,"dev.pocket.agent.DevToolsActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Activity activity=instrumentation.startActivitySync(entry);
        try {
            instrumentation.runOnMainSync(()->{
                View root=activity.getWindow().getDecorView();
                Switch access=findSwitch(root,"Enable remote access");
                Switch control=findSwitch(root,"Allow remote app interaction (otherwise viewing only)");
                assertNotNull(access);assertNotNull(control);
                assertFalse(access.isChecked());assertFalse(control.isChecked());
            });
        } finally {instrumentation.runOnMainSync(activity::finish);}
    }
}
