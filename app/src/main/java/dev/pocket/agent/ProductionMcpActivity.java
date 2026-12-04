package dev.pocket.agent;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.LinkedHashMap;

public final class ProductionMcpActivity extends Activity {
    private TextView status;
    private Button startButton;
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            status.setText(ProductionMcpService.status());
            startButton.setEnabled(!ProductionMcpService.isSharing());
            status.postDelayed(this, 1000);
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        ScrollView scroll = new ScrollView(this);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        panel.setPadding(pad, pad, pad, pad);
        scroll.addView(panel);
        TextView title = new TextView(this);
        title.setText("Share one app over MCP");
        title.setTextSize(24);
        panel.addView(title);
        TextView blurb = new TextView(this);
        blurb.setText("Choose one app to share on a separate virtual display for up to 15 minutes. The client can read text and tap or scroll inside that app. Use only a trusted computer. No chat history, shell, physical-screen access, or public tunnel. A new connection token is generated each time.");
        panel.addView(blurb);
        status = new TextView(this);
        panel.addView(status);
        startButton = button(panel, "Select app and start", this::selectApp);
        button(panel, "Copy connection details", this::copy);
        button(panel, "Stop sharing now", () -> startService(new Intent(this, ProductionMcpService.class).setAction(ProductionMcpService.STOP)));
        setContentView(scroll);
    }
    @Override protected void onStart() {
        super.onStart();
        refresh.run();
    }
    @Override protected void onStop() {
        status.removeCallbacks(refresh);
        super.onStop();
    }
    private Button button(LinearLayout panel, String label, Runnable click) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(v -> click.run());
        panel.addView(button);
        return button;
    }
    private void selectApp() {
        if (ProductionMcpService.isSharing()) {
            toast("Stop the current share before selecting a different app.");
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 921);
            return;
        }
        if (manager == null || !manager.areNotificationsEnabled()) {
            toast("Enable Pocket Agent notifications before sharing an app.");
            return;
        }
        LinkedHashMap<String, String> apps = new LinkedHashMap<>();
        Intent launchers = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo info : getPackageManager().queryIntentActivities(launchers, 0)) {
            if (info.activityInfo == null) continue;
            String id = info.activityInfo.packageName;
            if (getPackageName().equals(id) || id.startsWith("dev.pocket.") || id.equals("com.android.settings")) continue;
            apps.putIfAbsent(id, info.loadLabel(getPackageManager()) + " (" + id + ")");
        }
        String[] packages = apps.keySet().toArray(new String[0]);
        new AlertDialog.Builder(this).setTitle("Choose one app")
            .setItems(apps.values().toArray(new String[0]), (dialog, index) -> {
                String pkg = packages[index];
                new AlertDialog.Builder(this).setTitle("Share " + apps.get(pkg) + "?")
                    .setMessage("Until you stop sharing, the token holder can see and interact with this app on a virtual display. Don't share an app containing sensitive information. Android may finish an action it already accepted before you stop.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Start USB sharing", (d, button) -> {
                        try {
                            if (ProductionMcpService.isSharing()) {
                                toast("Stop the current share first.");
                                return;
                            }
                            startForegroundService(new Intent(this, ProductionMcpService.class)
                                .setAction(ProductionMcpService.START).putExtra("app", pkg));
                        } catch (RuntimeException failure) {
                            toast("Could not start sharing while Android is restricting the app.");
                        }
                    }).show();
            }).setNegativeButton("Cancel", null).show();
    }
    private void copy() {
        String details = ProductionMcpService.connectionDetails();
        if (details == null) {
            toast("No active session.");
            return;
        }
        ClipData clip = ClipData.newPlainText("Pocket Agent MCP connection", details);
        PersistableBundle sensitivity = new PersistableBundle();
        sensitivity.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(sensitivity);
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        toast("Connection details copied for the current session.");
    }
    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
