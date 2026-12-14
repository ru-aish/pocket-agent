package dev.pocket.agent;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import java.util.UUID;

/**
 * One main-looper-owned turn under the microphone + playback foreground service
 * started by the visible consent Activity. No audio crosses this boundary.
 * Child services are in-process workers, never new background microphone FGSes.
 */
final class WakeTurn {
    static final String EXTRA = "dev.pocket.agent.WAKE_TURN";
    final WakeRoute route;
    final WakeReview review = new WakeReview();
    private final String nonce = UUID.randomUUID().toString();
    interface Host {
        boolean permits(WakeTurn candidate);
        WakeDictation newDictation(WakeTurn candidate);
        boolean startLive(WakeRoute route, String nonce);
        void turnStatus(WakeTurn candidate, String message);
        void systemReady(WakeTurn candidate);
        void settled(WakeTurn candidate, String reason);
    }
    private final Host host;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Runnable expire = () -> end("Voice timed out");
    private boolean released, closed;
    private Runnable cancel;
    private Service owner;

    WakeTurn(Host host, WakeRoute route) {
        this.host = host;
        this.route = route;
        timeout(5000);
    }

    String identifier() { return nonce; }

    boolean active() { return !closed && host.permits(this); }

    void released() {
        if (closed || released) return;
        released = true;
        if (!active() || !AgentService.isRunning() || AgentService.isStopping()) {
            end("Voice unavailable. Check Pocket and microphone access.");
            return;
        }
        try {
            if (route.dictation()) {
                WakeDictation command = host.newDictation(this);
                cancel = command::close;
                timeout(35_000);
                command.start();
            } else {
                if (!host.startLive(route, nonce)) end("Could not start voice");
            }
        } catch (RuntimeException denied) {
            end("Android could not start voice");
        }
    }

    boolean claim(Service service, Intent intent, Runnable stop) {
        if (!released || !active() || cancel != null || route.dictation()
                || !nonce.equals(intent.getStringExtra(EXTRA))
                || !(route == WakeRoute.CODEX ? service instanceof SubscriptionVoiceService
                    : service instanceof VoiceListeningService)) return false;
        owner = service;
        cancel = stop;
        timeout(route == WakeRoute.CODEX ? 120_000 : 20_000);
        return true;
    }

    void timeout(long ms) {
        timer.removeCallbacks(expire);
        if (!closed) timer.postDelayed(expire, ms);
    }

    void systemReady() {
        if (route == WakeRoute.SYSTEM && active()) host.systemReady(this);
    }

    void status(String message) {
        if (!closed) host.turnStatus(this, message);
    }

    void destroyed(Service service) {
        if (service == owner) {
            cancel = null;
            end(null);
        }
    }

    void end(String message) {
        if (closed) return;
        closed = true;
        review.close();
        timer.removeCallbacks(expire);
        try {
            if (cancel != null) cancel.run();
        } finally {
            cancel = null;
            host.settled(this, message);
        }
    }
}
