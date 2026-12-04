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
import android.view.View;
import android.text.InputType;
import android.widget.EditText;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.LinkedHashMap;

public final class ProductionMcpActivity extends Activity {
    private TextView status;
    private Button startButton;
    private Button wirelessButton;
    private Button tokenButton;
    private Button idleButton;
    private int idleMinutes = McpShareLease.DEFAULT_IDLE_MINUTES;
    private static final int[] TIMEOUTS = {5, 15, 30, 60, 0};
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            status.setText(ProductionMcpService.status());
            boolean inactive = !ProductionMcpService.isSharing();
            startButton.setEnabled(inactive);
            idleButton.setEnabled(inactive);
            boolean wireless = inactive && ProductionMcpService.supportsWireless(ProductionMcpActivity.this);
            wirelessButton.setEnabled(wireless);
            tokenButton.setEnabled(wireless);
            status.postDelayed(this, 1000);
        }
    };
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) {
            int restored = state.getInt(ProductionMcpService.IDLE_MINUTES, McpShareLease.DEFAULT_IDLE_MINUTES);
            if (McpShareLease.validIdleMinutes(restored)) idleMinutes = restored;
        }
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
        blurb.setText("Choose one app to share on a separate virtual display. The client can read text and tap or scroll inside that app. Use only a trusted computer. No Pocket Agent chat history, shell, or physical-screen access. USB stays local. Wireless uses ngrok. The idle timeout is optional for either connection. Each session gets a new access token.");
        panel.addView(blurb);
        status = new TextView(this);
        panel.addView(status);
        idleButton = button(panel, idleLabel(), this::selectIdle);
        startButton = button(panel, "Select app for USB sharing", () -> selectApp(false));
        wirelessButton = button(panel, "Select app for wireless sharing (ngrok)", () -> {
            if (new McpTunnelCredential(this).hasToken()) selectApp(true);
            else editTunnelToken(true);
        });
        tokenButton = button(panel, "Manage ngrok authtoken", () -> editTunnelToken(false));
        if (!ProductionMcpService.supportsWireless(this)) {
            TextView unsupported = new TextView(this);
            unsupported.setText("Wireless sharing is available on ARM64 builds only.");
            panel.addView(unsupported);
        }
        button(panel, "Copy connection details", this::copy);
        button(panel, "Stop sharing now", () -> startService(new Intent(this, ProductionMcpService.class).setAction(ProductionMcpService.STOP)));
        setContentView(scroll);
    }
    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putInt(ProductionMcpService.IDLE_MINUTES, idleMinutes);
    }
    private String idleLabel() {
        return "Idle timeout: " + (idleMinutes == 0 ? "Never" : idleMinutes + " minutes");
    }
    private void selectIdle() {
        if (ProductionMcpService.isSharing()) return;
        String[] labels = {"5 minutes", "15 minutes", "30 minutes", "60 minutes", "Never (manual stop)"};
        int current = 0;
        for (int index = 0; index < TIMEOUTS.length; index++) if (TIMEOUTS[index] == idleMinutes) current = index;
        new AlertDialog.Builder(this).setTitle("Stop sharing after inactivity")
            .setSingleChoiceItems(labels, current, (dialog, which) -> {
                idleMinutes = TIMEOUTS[which];
                idleButton.setText(idleLabel());
                dialog.dismiss();
            }).setNegativeButton("Cancel", null).show();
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
    private void editTunnelToken(boolean resume) {
        if (ProductionMcpService.isSharing()) return;
        EditText input = new EditText(this);
        input.setHint("ngrok authtoken");
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        input.setSaveEnabled(false);
        McpTunnelCredential credential = new McpTunnelCredential(this);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("ngrok authtoken")
            .setMessage("Stored encrypted on this phone. This is not the temporary access token you share with the client.")
            .setView(input).setNegativeButton("Cancel", null).setPositiveButton("Save", null)
            .setNeutralButton("Forget saved token", (d, w) -> {
                if (!ProductionMcpService.isSharing()) {
                    toast(credential.forget() ? "Saved ngrok token removed." : "Could not remove saved token.");
                }
            }).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (ProductionMcpService.isSharing()) return;
            try {
                credential.save(input.getText().toString().trim());
                dialog.dismiss();
                if (resume) selectApp(true);
                else toast("Saved ngrok token.");
            } catch (Exception failure) {
                input.setError("Check the token and try again.");
            }
        }));
        dialog.setOnDismissListener(ignored -> input.getText().clear());
        dialog.show();
    }
    private void selectApp(boolean wireless) {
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
                int chosenIdle = idleMinutes;
                new AlertDialog.Builder(this).setTitle("Share " + apps.get(pkg) + "?")
                    .setMessage("The temporary token holder can see and interact with this app on a virtual display. "
                        + (wireless ? "ngrok relays this traffic. Keep Full Capture off in your ngrok account. "
                            : "")
                        + (chosenIdle == 0 ? "Automatic idle shutdown is off. Use Stop sharing when finished. "
                            : "Sharing ends after " + chosenIdle + " minutes without a successful app operation. ")
                        + "Use only a trusted client. Android may finish an action it accepted before you stop.")
                    .setNegativeButton("Cancel", null).setPositiveButton(wireless ? "Start wireless sharing" : "Start USB sharing", (d, button) -> {
                        try {
                            if (ProductionMcpService.isSharing()) {
                                toast("Stop the current share first.");
                                return;
                            }
                            startForegroundService(new Intent(this, ProductionMcpService.class)
                                .setAction(ProductionMcpService.START).putExtra("app", pkg).putExtra("wireless", wireless)
                                .putExtra(ProductionMcpService.IDLE_MINUTES, chosenIdle));
                            if (chosenIdle == 0) {
                                // Never is an explicit per-session choice, not a persistent default.
                                idleMinutes = McpShareLease.DEFAULT_IDLE_MINUTES;
                                idleButton.setText(idleLabel());
                            }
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
