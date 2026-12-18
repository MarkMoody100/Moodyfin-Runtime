package org.moodyfin.tv;

import android.os.Handler;
import android.os.SystemClock;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import org.json.JSONException;
import org.json.JSONObject;

/** Explicit sign-in only. Call start and cancel on the UI thread; the caller owns the worker. */
final class QuickConnect {
    private static final long LIFETIME_MS = 120_000;
    private static final long POLL_MS = 3_000;
    private static final String EXPIRED = "Quick Connect expired. Request a new code or sign in with a password.";
    private static final String UNAVAILABLE = "Quick Connect is unavailable. Check the server or sign in with a password.";
    private final Api api;
    private final Executor worker;
    private final Handler ui;
    private volatile Attempt current;

    QuickConnect(Api api, Executor worker, Handler ui) {
        this.api = api;
        this.worker = worker;
        this.ui = ui;
    }

    void start(Consumer<String> display, Consumer<Viewer> success, Consumer<String> failure) {
        cancel();
        Attempt attempt = new Attempt(display, success, failure);
        current = attempt;
        ui.postDelayed(attempt.expire, LIFETIME_MS);
        worker.execute(attempt::initiate);
    }

    void cancel() {
        Attempt old = current;
        current = null;
        if (old == null) return;
        ui.removeCallbacks(old.next);
        ui.removeCallbacks(old.expire);
        old.secret = null;
    }

    private final class Attempt {
        final Consumer<String> display;
        final Consumer<Viewer> success;
        final Consumer<String> failure;
        final long deadline = SystemClock.elapsedRealtime() + LIFETIME_MS;
        final Runnable expire = () -> fail(EXPIRED);
        final Runnable next = () -> { if (active()) worker.execute(this::poll); };
        volatile String secret;
        String code;

        Attempt(Consumer<String> display, Consumer<Viewer> success, Consumer<String> failure) {
            this.display = display;
            this.success = success;
            this.failure = failure;
        }

        boolean active() { return current == this && SystemClock.elapsedRealtime() < deadline; }

        void initiate() {
            if (!active()) return;
            try {
                if (!"true".equals(api.send("QuickConnect/Enabled", null, null).trim())) {
                    ui.post(() -> fail(UNAVAILABLE));
                    return;
                }
                if (!active()) return;
                JSONObject result = new JSONObject(api.send("QuickConnect/Initiate", null, new JSONObject()));
                String shown = result.getString("Code");
                String challenge = result.getString("Secret");
                if (!shown.matches("[0-9]{6}") || result.isNull("Secret") || challenge.isEmpty()
                        || challenge.length() > 512 || !Boolean.FALSE.equals(result.opt("Authenticated"))) {
                    throw new IOException();
                }
                ui.post(() -> {
                    if (!active()) return;
                    secret = challenge;
                    code = shown;
                    ui.postDelayed(next, POLL_MS);
                    display.accept(shown);
                });
            } catch (IOException | JSONException error) {
                ui.post(() -> fail(UNAVAILABLE));
            }
        }

        void poll() {
            String challenge = secret;
            if (challenge == null || !active()) return;
            try {
                String path = "QuickConnect/Connect?secret=" + URLEncoder.encode(challenge, "UTF-8");
                JSONObject result = new JSONObject(api.send(path, null, null));
                if (!active()) return;
                if (!challenge.equals(result.opt("Secret")) || !code.equals(result.opt("Code"))
                        || !(result.opt("Authenticated") instanceof Boolean)) throw new IOException();
                if (!result.getBoolean("Authenticated")) {
                    ui.post(() -> { if (active()) ui.postDelayed(next, POLL_MS); });
                    return;
                }
                JSONObject body = new JSONObject().put("Secret", challenge);
                if (!active()) return;
                Viewer viewer = Viewer.authenticated(api, api.send("Users/AuthenticateWithQuickConnect", null, body));
                if (!active()) {
                    viewer.logout();
                } else if (!ui.post(() -> deliver(viewer))) {
                    viewer.logout();
                }
            } catch (IOException | JSONException error) {
                boolean expired = error instanceof Transport.Status status && status.code == 404;
                ui.post(() -> fail(expired ? EXPIRED : UNAVAILABLE));
            }
        }

        void deliver(Viewer viewer) {
            if (!active()) {
                worker.execute(viewer::logout);
                return;
            }
            cancel();
            success.accept(viewer);
        }

        void fail(String message) {
            if (current != this) return;
            cancel();
            failure.accept(message);
        }
    }
}
