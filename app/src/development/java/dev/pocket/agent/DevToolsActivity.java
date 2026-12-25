package dev.pocket.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Switch;

public final class DevToolsActivity extends Activity {
    private TextView status;
    private EditText ngrok, domain;
    private DevSecrets secrets;
    private Switch remote,control;
    private Button saveToken,forgetToken,saveDomain,startLocal,rotateBearer,copyUrl;
    private boolean updating;
    private final Runnable updateStatus=new Runnable(){
        @Override public void run(){refresh();status.postDelayed(this,500);}
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if(getDisplay()!=null&&AgentDisplayCoordinator.isRemoteDisplay(getDisplay().getDisplayId())){finish();return;}
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        secrets=new DevSecrets(this);
        ScrollView scroll=new ScrollView(this);
        LinearLayout panel=new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(24,24,24,24);scroll.addView(panel);
        TextView title=new TextView(this);title.setText("Remote Phone Control");title.setTextSize(24);panel.addView(title);
        TextView warning=new TextView(this);
        warning.setText("Start Shizuku and authorize Pocket Agent, and enable its Accessibility service for app interaction. Remote access is OFF by default. While enabled, an authenticated remote agent can view its private virtual display and, if allowed, launch and interact with apps. Viewing alone lists apps and captures the assigned display but cannot open another app. A private display may still show personal data. Remote access cannot bypass your phone lock; unrestricted shell and chat history are not exposed remotely. Stop access at any time here or from the persistent notification.");
        warning.setPadding(0,16,0,16);panel.addView(warning);
        status=new TextView(this);status.setTextIsSelectable(true);panel.addView(status);
        ngrok=new EditText(this);ngrok.setHint("ngrok authtoken (stored encrypted)");
        ngrok.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        ngrok.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        ngrok.setSaveEnabled(false);panel.addView(ngrok);
        saveToken=add(panel,"Save ngrok token",()->{
            if(!requireStopped())return;
            String token=ngrok.getText().toString().trim();
            if(token.isEmpty()){message("Enter a token first");return;}
            try {secrets.write("ngrok",token);ngrok.setText("");message("Token encrypted on device");}
            catch(Exception error){message("Unable to save token");}
        });
        forgetToken=add(panel,"Forget saved ngrok token",()->{
            if(!requireStopped())return;
            new AlertDialog.Builder(this).setTitle("Forget saved token?")
                .setMessage("This removes the local ngrok token and saved domain. You can enter them again later.")
                .setNegativeButton("Cancel",null).setPositiveButton("Forget",(d,w)->{
                    if(!requireStopped())return;
                    try{secrets.forgetNgrok();ngrok.setText("");domain.setText("");refresh();}
                    catch(Exception error){message("Unable to remove token");}
                }).show();
        });
        domain=new EditText(this);domain.setHint("ngrok domain (blank = assigned automatically)");
        domain.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);
        domain.setText(secrets.domain());panel.addView(domain);
        saveDomain=add(panel,"Save / reset ngrok domain",()->{
            if(!requireStopped())return;
            try{secrets.saveDomain(domain.getText().toString());domain.setText(secrets.domain());message("Domain saved");}
            catch(Exception error){message("Enter only an HTTPS hostname, or leave blank");}
        });
        control=new Switch(this);control.setText("Allow remote app interaction (otherwise viewing only)");panel.addView(control);
        remote=new Switch(this);remote.setText("Enable remote access");panel.addView(remote);
        remote.setOnCheckedChangeListener((view,checked)->{
            if(updating)return;
            if(!checked){stop();return;}
            if(!requireStopped()){refresh();return;}
            try{if(secrets.ngrok().trim().isEmpty()){message("Save your ngrok token first");refresh();return;}}
            catch(Exception e){message("Token unavailable");refresh();return;}
            if(!getSystemService(android.app.NotificationManager.class).areNotificationsEnabled()){
                message("Allow notifications, then enable remote access again.");
                if(android.os.Build.VERSION.SDK_INT>=33)requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},101);
                refresh();return;
            }
            // Switch has not yet armed the bridge: require an explicit acknowledgement
            // so a stray touch cannot create the network endpoint.
            refresh();
            final boolean allowControl=control.isChecked();
            new AlertDialog.Builder(this).setTitle("Enable remote access?")
                .setMessage(allowControl?"Allow the paired remote agent to view and interact with phone apps until disconnected?":"Allow the paired remote agent to view its virtual display until disconnected?")
                .setNegativeButton("Cancel",(dialog,which)->refresh())
                .setPositiveButton("Enable",(dialog,which)->{
                    if(requireStopped())start(DevBridgeService.START_PUBLIC,allowControl);
                }).show();
        });
        copyUrl=add(panel,"Copy remote MCP URL",()->{
            String url=DevBridgeService.status().optString("publicUrl");
            if(!url.startsWith("https://")||!url.endsWith("/mcp")){message("Remote access is not online yet");return;}
            getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("Pocket Agent MCP URL",url));
            message("MCP URL copied");
        });
        add(panel,"Copy remote MCP bearer",()->{
            try {
                String token=secrets.bearer();
                ClipData clip=ClipData.newPlainText("Pocket Agent MCP bearer",token);
                android.os.PersistableBundle sensitivity=new android.os.PersistableBundle();
                sensitivity.putBoolean("android.content.extra.IS_SENSITIVE",true);
                clip.getDescription().setExtras(sensitivity);
                getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                message("MCP bearer copied; use only in the trusted connection setup");
            }catch(Exception error){message("Unable to copy bearer");}
        });
        rotateBearer=add(panel,"Rotate MCP bearer (re-pair required)",()->{
            if(!requireStopped())return;
            try {secrets.rotateBearer();message("Previous bearer revoked. Chat history preserved.");}
            catch(Exception error){message("Unable to rotate bearer");}
        });
        add(panel,"Emergency disconnect",this::stop);
        TextView local=new TextView(this);
        local.setText("Local diagnostics (USB only)\nThis development-only bridge exposes all phone tools and stored diagnostics, without an MCP bearer. Use only with a trusted computer. It cannot run together with remote access.");
        local.setPadding(0,20,0,0);panel.addView(local);
        startLocal=add(panel,"Start USB / localhost server",()->{
            if(requireStopped())new AlertDialog.Builder(this).setTitle("Start privileged local diagnostics?")
                .setMessage("Any process that can reach the local forwarded port can access privileged tools and stored diagnostics.")
                .setNegativeButton("Cancel",null).setPositiveButton("Start",(d,w)->start(DevBridgeService.START_LOCAL,false)).show();
        });
        TextView instructions=new TextView(this);
        instructions.setText("USB setup on PC: adb -s <serial> forward tcp:8767 tcp:8767\nMCP URL: http://127.0.0.1:8767/mcp\nFor remote access, use the displayed HTTPS URL and the separate MCP bearer. Never share the ngrok authtoken or bearer in chat. The URL is reused if the saved domain remains assigned and available.");
        instructions.setTextIsSelectable(true);instructions.setPadding(0,20,0,0);panel.addView(instructions);
        setContentView(scroll);refresh();
    }
    @Override public void onResume(){
        super.onResume();
        if(getDisplay()!=null&&AgentDisplayCoordinator.isRemoteDisplay(getDisplay().getDisplayId())){finish();return;}
        if(status!=null){status.removeCallbacks(updateStatus);status.post(updateStatus);}
    }
    @Override public void onPause(){if(status!=null)status.removeCallbacks(updateStatus);super.onPause();}
    private Button add(LinearLayout panel,String caption,Runnable task){
        Button button=new Button(this);button.setText(caption);button.setOnClickListener(v->task.run());panel.addView(button);return button;
    }
    private void message(String message){android.widget.Toast.makeText(this,message,android.widget.Toast.LENGTH_LONG).show();}
    private boolean requireStopped(){
        if(DevBridgeService.isStopped())return true;
        message("Disconnect before making changes");return false;
    }
    private void start(String action,boolean allowControl) {
        startForegroundService(new Intent(this,DevBridgeService.class).setAction(action).putExtra(DevBridgeService.EXTRA_CONTROL,allowControl));
        status.postDelayed(this::refresh,200);
    }
    private void stop(){
        if(!DevBridgeService.isStopped())startService(new Intent(this,DevBridgeService.class).setAction(DevBridgeService.STOP));
        refresh();
    }
    private void refresh() {
        org.json.JSONObject info=DevBridgeService.status();
        String stage=info.optString("stage"),mode=info.optString("mode");
        boolean idle=stage.equals("stopped"),isRemote=mode.equals("control")||mode.equals("view-only");
        updating=true;
        remote.setChecked(isRemote&&!stage.equals("stopping"));
        remote.setEnabled(idle||(isRemote&&!stage.equals("stopping")));
        if(isRemote)control.setChecked(mode.equals("control"));
        control.setEnabled(idle);
        ngrok.setEnabled(idle);domain.setEnabled(idle);
        saveToken.setEnabled(idle);forgetToken.setEnabled(idle);saveDomain.setEnabled(idle);startLocal.setEnabled(idle);rotateBearer.setEnabled(idle);
        copyUrl.setEnabled(stage.equals("online")&&!info.optString("publicUrl").isEmpty());
        updating=false;
        String configured=secrets.domain();
        try {status.setText("Status: "+stage+" · "+mode+"\nRemote client: "+(info.optBoolean("connected")?"connected":"not connected")+" · "+info.optInt("callsInFlight")+" active request(s)"+
            "\nNgrok token: "+(secrets.hasNgrok()?"saved":"not saved")+
            "\nAssigned domain: "+(configured.isEmpty()?"not configured":configured)+
            "\nLocal: "+info.optString("localUrl")+"\nRemote: "+info.optString("publicUrl")+"\n"+info.optString("diagnostic"));}
        catch(Exception e){status.setText("Stored credentials unavailable. "+stage);}
    }
}
