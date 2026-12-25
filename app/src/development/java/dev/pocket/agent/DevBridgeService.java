package dev.pocket.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import com.ngrok.Forwarder;
import com.ngrok.Session;
import com.ngrok.HttpBuilder;
import java.net.URL;
import org.json.JSONObject;

public final class DevBridgeService extends Service {
    static final String START_LOCAL="dev.pocket.agent.DEV_LOCAL";
    static final String START_PUBLIC="dev.pocket.agent.DEV_PUBLIC";
    static final String EXTRA_CONTROL="remote_control";
    static final String STOP="dev.pocket.agent.DEV_STOP";
    static final String STOP_REMOTE="dev.pocket.agent.DEV_STOP_REMOTE";
    private static volatile String stage="stopped", publicUrl="", diagnostic="", mode="";
    private volatile DevMcpServer server;
    private static volatile DevMcpServer activeServer;
    private volatile Session tunnel;
    private volatile Forwarder.Endpoint endpoint;
    private volatile boolean stopped;
    private Thread starter;
    private final android.os.Handler mainHandler=new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable monitorVisibility=new Runnable(){
        @Override public void run(){
            if(stopped||!(mode.equals("control")||mode.equals("view-only")))return;
            NotificationManager nm=getSystemService(NotificationManager.class);
            NotificationChannel channel=nm.getNotificationChannel("dev-bridge");
            if(!nm.areNotificationsEnabled()||channel==null||channel.getImportance()==NotificationManager.IMPORTANCE_NONE){
                diagnostic="Remote access stopped because its notification is unavailable.";
                requestStop();return;
            }
            mainHandler.postDelayed(this,3000);
        }
    };

    static JSONObject status() {
        try { DevMcpServer active=activeServer;return new JSONObject().put("stage",stage).put("mode",mode).put("publicUrl",publicUrl).put("diagnostic",diagnostic)
            .put("connected",active!=null&&active.hasRemoteSession())
            .put("callsInFlight",active==null?0:active.remoteCallsInFlight())
            .put("localUrl",stage.equals("local")?"http://127.0.0.1:8767/mcp":""); }
        catch(Exception error) { return new JSONObject(); }
    }
    static boolean isStopped() { return "stopped".equals(stage); }

    @Override public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel("dev-bridge","Pocket Agent remote access",NotificationManager.IMPORTANCE_LOW));
    }
    private Notification notification(String description) {
        PendingIntent open=PendingIntent.getActivity(this,51,new Intent(this,DevToolsActivity.class),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop=PendingIntent.getService(this,52,new Intent(this,DevBridgeService.class).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this,"dev-bridge").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Pocket Agent access").setContentText(description).setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PRIVATE).setOngoing(true)
            .addAction(new Notification.Action.Builder(null,"Emergency disconnect",stop).build()).build();
    }
    private void notifyState(String message) {
        getSystemService(NotificationManager.class).notify(52,notification(message));
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        String action=intent==null?"":intent.getAction();
        if(STOP.equals(action)) { requestStop(); return START_NOT_STICKY; }
        if(STOP_REMOTE.equals(action)) {
            if(mode.equals("control")||mode.equals("view-only"))requestStop();
            else if(starter==null)stopSelf();
            return START_NOT_STICKY;
        }
        if(!START_LOCAL.equals(action)&&!START_PUBLIC.equals(action))return START_NOT_STICKY;
        if(starter!=null || !isStopped()) return START_NOT_STICKY;
        boolean remote=START_PUBLIC.equals(action);
        boolean control=remote && intent.getBooleanExtra(EXTRA_CONTROL,false);
        // Remote access is intentionally unavailable when the persistent notification
        // cannot be displayed. A local debugging session retains its prior behavior.
        NotificationManager nm=getSystemService(NotificationManager.class);
        boolean notificationsBlocked=remote&&(!nm.areNotificationsEnabled() || nm.getNotificationChannel("dev-bridge").getImportance()==NotificationManager.IMPORTANCE_NONE);
        String startMessage=remote?"Starting authenticated wireless access":"Starting local USB server";
        if(android.os.Build.VERSION.SDK_INT>=34)startForeground(52,notification(startMessage),ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(52,notification(startMessage));
        if(notificationsBlocked) {
            diagnostic="Enable Pocket Agent notifications before starting remote access.";
            stopSelf();return START_NOT_STICKY;
        }
        stopped=false;stage="starting";mode=remote?(control?"control":"view-only"):"local";diagnostic="";publicUrl="";
        if(!AgentService.isRunning())
            startForegroundService(new Intent(this,AgentService.class).setAction(AgentService.ACTION_START));
        starter=new Thread(()->start(remote,control),"pocket-dev-bridge");
        starter.start();
        if(remote)mainHandler.postDelayed(monitorVisibility,3000);
        return START_NOT_STICKY;
    }
    private void start(boolean remote,boolean control) {
        boolean failed=false;
        try {
            DevSecrets secrets=remote?new DevSecrets(this):null;
            String bearer=remote?secrets.bearer():"";
            String authtoken=remote?secrets.ngrok():"";
            String domain=remote?secrets.domain():"";
            if(remote&&bearer.trim().isEmpty())throw new IllegalStateException("Remote credential unavailable");
            if(remote&&authtoken.trim().isEmpty())throw new IllegalArgumentException("ngrok token missing");
            if(remote&&!new java.io.File(getApplicationInfo().nativeLibraryDir,"libngrok_java.so").exists())
                throw new IllegalStateException("Wireless tunnel is supported only on ARM64 in this build");
            int remotePort;
            synchronized(this){
                if(stopped)return;
                // Local diagnostics and wireless access must never share a port:
                // a late/stale tunnel could otherwise forward to an unauthenticated
                // USB diagnostic listener during a rapid mode transition.
                server=new DevMcpServer(this,bearer,control,remote?0:8767);
                server.start(8000,false);activeServer=server;
                remotePort=server.getListeningPort();
                if(remote && (remotePort<=0 || remotePort==8767))throw new IllegalStateException("Unsafe wireless listening port");
                stage=remote?"connecting":"local";
                notifyState(remote?"Connecting authenticated remote access":"Local USB bridge ready");
            }
            if(!remote)return;
            System.loadLibrary("ngrok_java");
            Session session=Session.withAuthtoken(authtoken).addClientInfo("pocket-agent-dev",BuildConfig.VERSION_NAME).connect();
            synchronized(this){if(stopped){session.close();return;}tunnel=session;}
            HttpBuilder builder=session.httpEndpoint().scheme(com.ngrok.Http.Scheme.HTTPS);
            if(!domain.isEmpty())builder.domain(domain);
            Forwarder.Endpoint forward=builder.forward(new URL("http://127.0.0.1:"+remotePort));
            synchronized(this) {
                if(stopped){forward.close();return;}
                endpoint=forward;
                URL address=new URL(forward.getUrl());
                if(!"https".equals(address.getProtocol()) || (!domain.isEmpty()&&!domain.equalsIgnoreCase(address.getHost())))
                    throw new IllegalStateException("Unexpected tunnel endpoint");
                // Reuse the actual assigned ngrok hostname on subsequent starts. Failure to
                // persist a hostname fails closed, rather than silently changing a paired URL.
                if(domain.isEmpty())secrets.saveDomain(address.getHost());
                publicUrl=forward.getUrl().replaceAll("/$","")+"/mcp";
                stage="online";
                notifyState("Remote access ON ("+mode+")");
            }
        } catch(Throwable error) {
            synchronized(this){
                if(!stopped){
                    diagnostic="Bridge setup failed. Check saved token, ngrok domain, account permissions, connectivity and native ABI.";
                    failed=true;
                }
            }
        } finally {
            if(failed)new android.os.Handler(getMainLooper()).post(this::requestStop);
        }
    }
    // Close admission synchronously first, before asynchronous network cleanup. Do
    // not publish stopped until a late-starting tunnel has also been closed.
    private void requestStop() {
        synchronized(this){
            if(stopped)return;
            if(starter==null){stopSelf();return;}
            stopped=true;stage="stopping";publicUrl="";
            mainHandler.removeCallbacks(monitorVisibility);
            if(server!=null){server.stop();server=null;}activeServer=null;
            notifyState("Disconnecting — new remote actions blocked");
        }
        Thread initial=starter;
        new Thread(()->{
            closeNetwork();
            if(initial!=null)try{initial.join();}catch(InterruptedException ignored){Thread.currentThread().interrupt();}
            closeNetwork();
            new android.os.Handler(getMainLooper()).post(()->{stopSelf();});
        },"pocket-dev-bridge-cleanup").start();
    }
    private void closeNetwork() {
        Forwarder.Endpoint forward;Session session;
        synchronized(this){forward=endpoint;session=tunnel;endpoint=null;tunnel=null;}
        try {if(forward!=null)forward.close();}catch(Exception ignored){}
        try {if(session!=null)session.close();}catch(Exception ignored){}
    }
    @Override public void onDestroy() {
        mainHandler.removeCallbacks(monitorVisibility);
        synchronized(this) {
            stopped=true;publicUrl="";mode="";
            if(server!=null){server.stop();server=null;}activeServer=null;
            stage="stopped";
        }
        new Thread(this::closeNetwork,"pocket-dev-bridge-final-cleanup").start();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) {return null;}
}
