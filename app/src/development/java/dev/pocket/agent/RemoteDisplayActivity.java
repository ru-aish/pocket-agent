package dev.pocket.agent;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.TextView;

/** Inert initial window for a remote lease; no chat, settings, account state or controls. */
public final class RemoteDisplayActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if(getDisplay()==null||!AgentDisplayCoordinator.isRemoteDisplay(getDisplay().getDisplayId())) {
            finish();return;
        }
        TextView status=new TextView(this);
        status.setText("Remote display ready");
        status.setGravity(Gravity.CENTER);
        setContentView(status);
    }
}
