package dev.pocket.agent;

import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.MotionEvent;
import android.widget.Button;
import java.lang.ref.WeakReference;
import java.util.function.Consumer;

/**
 * One native review opportunity per wake, never a voice- or intent-controlled grant.
 * All state belongs to the main looper. The wake may not bring an Activity forward.
 */
final class WakeReview {
    private static final long WINDOW_MS = 6000;
    private static WeakReference<MainActivity> foreground = new WeakReference<>(null);
    private final WeakReference<MainActivity> atWake = foreground;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Runnable expire = () -> finish(false);
    private String firstSession, thread;
    private boolean firstAccepted, closed;
    private long deadline;
    private AlertDialog dialog;
    private Consumer<String> pending;

    static void resumed(MainActivity activity) { foreground = new WeakReference<>(activity); }
    static void paused(MainActivity activity) {
        if (foreground.get() == activity) foreground = new WeakReference<>(null);
        if (activity.wakeReview != null) activity.wakeReview.finish(false);
    }

    private boolean eligible(MainActivity activity) {
        if (activity == null || foreground != atWake || foreground.get() != activity
                || activity.isFinishing() || activity.isDestroyed()
                || activity.getDisplay() == null || activity.getDisplay().getDisplayId() != Display.DEFAULT_DISPLAY)
            return false;
        KeyguardManager lock = activity.getSystemService(KeyguardManager.class);
        PowerManager power = activity.getSystemService(PowerManager.class);
        return power != null && power.isInteractive() && lock != null
            && !lock.isKeyguardLocked() && !lock.isDeviceLocked();
    }

    // A null thread means the original reply-only path. Later Codex turns never
    // inherit the initial user's review, even when the live call stays open.
    boolean reserve(WakeRoute route, String session) {
        if (closed) return false;
        if (firstSession != null)
            return firstAccepted && route == WakeRoute.CODEX && !firstSession.equals(session);
        firstSession = session;
        return true;
    }

    // The runtime's acceptance, not a tap, opens the live follow-up gate.
    boolean accepted(String session) {
        if (closed || firstAccepted || pending != null || !session.equals(firstSession)) return false;
        firstAccepted = true;
        return true;
    }

    void offer(String session, String text, Consumer<String> send) {
        if (closed) return;
        if (!session.equals(firstSession)) { send.accept(null); return; }
        MainActivity activity = atWake.get();
        if (!eligible(activity) || !activity.hasWindowFocus() || activity.wakeReview != null
                || text.isEmpty() || text.length() > 512 || text.matches("(?s).*[\\p{Cc}\\p{Cf}].*")) {
            send.accept(null);
            return;
        }
        thread = activity.wakeThread();
        if (!thread.matches("[a-f0-9-]{36}")) { send.accept(null); return; }
        pending = send;
        activity.wakeReview = this;
        deadline = SystemClock.elapsedRealtime() + WINDOW_MS;
        try {
            dialog = new AlertDialog.Builder(activity)
                .setTitle("Allow tools for this request?")
                .setMessage(text + "\n\nUse the same tools and workers as manual chat for this request only. "
                    + "Work can continue in chat after speech ends. Without a tap, reply only in 6 seconds.")
                .setNegativeButton("Reply only", (d, w) -> finish(false))
                .setPositiveButton("Use tools once", null)
                .setOnCancelListener(d -> finish(false))
                .create();
            dialog.show();
            Button approve = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
            // A tap already in flight when a wake arrives must not approve it.
            approve.setEnabled(false);
            timer.postDelayed(() -> { if (pending != null) approve.setEnabled(true); }, 400);
            approve.setFilterTouchesWhenObscured(true);
            approve.setOnTouchListener((v, event) ->
                (event.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
            approve.setOnClickListener(v -> finish(true));
            timer.postDelayed(expire, WINDOW_MS);
        } catch (RuntimeException unavailable) { finish(false); }
    }

    void close() { closed = true; pending = null; finish(false); }

    private void finish(boolean tapped) {
        Consumer<String> send = pending;
        pending = null;
        timer.removeCallbacks(expire);
        MainActivity activity = atWake.get();
        boolean approved = tapped && send != null && dialog != null && dialog.isShowing()
            && dialog.getWindow() != null && dialog.getWindow().getDecorView().hasWindowFocus()
            && SystemClock.elapsedRealtime() < deadline && eligible(activity)
            && activity.wakeReview == this && thread.equals(activity.wakeThread());
        if (activity != null && activity.wakeReview == this) activity.wakeReview = null;
        if (dialog != null) { dialog.dismiss(); dialog = null; }
        if (send != null) send.accept(approved ? thread : null);
    }
}
