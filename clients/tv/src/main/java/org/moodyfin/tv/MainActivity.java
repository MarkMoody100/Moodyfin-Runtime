package org.moodyfin.tv;

import android.app.Activity;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.window.OnBackInvokedDispatcher;
import androidx.media3.common.util.UnstableApi;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;
import javax.net.ssl.SSLException;

/** The activity owns one memory-only viewer and serializes writes before refresh or logout. */
@UnstableApi
public final class MainActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private Screens screens;
    private String base = "";
    private Transport transport;
    private QuickConnect quick;
    private Runnable abandonTune;
    private Library library;
    private Runnable back;
    private Future<?> read;
    private long generation;
    private boolean hidden;
    private String rowId;
    private String itemId;
    private int lastRow;
    private int lastColumn;
    private Watching watching;
    private HomeView homeView;
    private DetailsView titleView;
    private CatalogBrowser browser;
    private Runnable origin = this::home;
    java.util.function.BiFunction<android.widget.FrameLayout, Transport, PlayerPort> playerFactory = Media3Player::new;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        androidx.media3.common.util.Log.setLogLevel(androidx.media3.common.util.Log.LOG_LEVEL_OFF);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);
        }
        screens = new Screens(this);
        login("");
    }

    @Override protected void onPause() {
        hidden = true;
        clear();
        View cover = new View(this);
        cover.setBackgroundColor(0xff0b1220);
        setContentView(cover);
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (hidden) {
            hidden = false;
            login("");
        }
    }

    @Override protected void onDestroy() {
        // Drain a pending sign-in callback before shutdown so even an abandoned token gets logout.
        worker.execute(() -> ui.post(worker::shutdown));
        super.onDestroy();
    }

    @SuppressWarnings("deprecation") // Android 8-12 TV remotes; 13+ use OnBackInvokedDispatcher above.
    @Override public void onBackPressed() { goBack(); }
    private void goBack() { if (!hidden && back != null) back.run(); }

    private void cancelRead() {
        generation++;
        if (abandonTune != null) {
            worker.execute(abandonTune);
            abandonTune = null;
        }
        if (read != null) {
            read.cancel(true);
            read = null;
            if (transport != null) transport.cancelRead();
        }
    }

    private void closePresentation() {
        if (homeView != null) homeView.close();
        homeView = null;
        if (titleView != null) titleView.close();
        titleView = null;
    }

    private void clear() {
        closePresentation();
        if (quick != null) quick.cancel();
        quick = null;
        browser = null;
        origin = this::home;
        cancelRead();
        stopPlayer(false);
        if (transport != null) transport.closeAccount();
        if (library != null) worker.execute(library.viewer::logout);
        library = null;
        transport = null;
        rowId = null;
        itemId = null;
        lastRow = lastColumn = 0;
        back = null;
    }

    private void login(String message) {
        clear();
        back = this::finish;
        screens.login(base, message, this::signIn, this::quickConnect);
    }

    private void quickConnect(String server) {
        try {
            transport = new Transport(server);
        } catch (IllegalArgumentException error) {
            login("Enter your trusted HTTPS server address first.");
            return;
        }
        base = server;
        back = () -> login("");
        screens.notice("Requesting a code…", null, back);
        quick = new QuickConnect(transport, worker, ui);
        quick.start(code -> screens.notice("Quick Connect: " + code + "\nApprove on a signed-in Jellyfin device.", null, back),
                viewer -> {
                    quick = null;
                    library = new Library(viewer);
                    home();
                }, this::login);
    }

    private void signIn(String server, String name, String password) {
        try {
            transport = new Transport(server);
        } catch (IllegalArgumentException error) {
            base = "";
            login("Enter a valid HTTPS address without credentials, query or fragment.");
            return;
        }
        base = server;
        if (name.isEmpty()) {
            login("Enter a username.");
            return;
        }
        back = () -> login("");
        screens.notice("Signing in…", null, back);
        long ticket = ++generation;
        Transport origin = transport;
        worker.execute(() -> {
            try {
                Viewer viewer = Viewer.login(origin, name, password);
                ui.post(() -> {
                    if (ticket != generation) {
                        worker.execute(viewer::logout);
                        return;
                    }
                    library = new Library(viewer);
                    home();
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (ticket == generation) login(error instanceof SSLException
                            ? "TLS verification failed. Check the address and certificate."
                            : "Sign-in failed. Check your address, connection and credentials.");
                });
            }
        });
    }

    private void home() {
        browser = null;
        origin = this::home;
        load("Loading your library…", library::home, this::showHome, this::home, () -> login(""));
    }

    private void showHome(List<Library.Row> rows) {
        back = () -> login("");
        Focus focus = Focus.restore(rows, rowId, itemId, lastRow, lastColumn);
        homeView = new HomeView(this, transport, library.viewer);
        java.util.Map<String, Runnable> actions = new java.util.LinkedHashMap<>();
        actions.put("Browse", () -> openBrowser(CatalogBrowser.Start.BROWSE));
        actions.put("Search", () -> openBrowser(CatalogBrowser.Start.SEARCH));
        actions.put("Next Up", () -> openBrowser(CatalogBrowser.Start.NEXT));
        actions.put("Discover", () -> openBrowser(CatalogBrowser.Start.DISCOVER));
        if (library.layout().revision != null) actions.put("Home settings", this::homeSettings);
        actions.put("Refresh", this::home);
        actions.put("Sign out", back);
        homeView.show(rows, focus, (r, c) -> {
            lastRow = r;
            lastColumn = c;
            rowId = rows.get(r).id();
            itemId = rows.get(r).items().get(c).id();
            detail();
        }, actions);
    }

    private void homeSettings() {
        closePresentation();
        back = this::home;
        Library account = library;
        Companion layout = account.layout();
        screens.homeSettings(layout.first, first -> {
            String key = java.util.UUID.randomUUID().toString();
            load("Saving Home order…", () -> account.viewer.saveFirst(layout.revision, key, first),
                    ignored -> home(), this::home, this::home);
        }, back);
    }

    private void openBrowser(CatalogBrowser.Start start) {
        closePresentation();
        browser = new CatalogBrowser(screens, library, new CatalogBrowser.Host() {
            public void home() { MainActivity.this.home(); }
            public void back(Runnable action) { back = action; }
            public void read(Callable<Catalog.Page> query, Consumer<Catalog.Page> display, Runnable retry, Runnable leave) {
                load("Loading titles…", query, display, retry, leave);
            }
            public void tune(String id, Runnable returnHere) {
                origin = returnHere;
                openChannel(id);
            }
            public void open(String id, Runnable returnHere) {
                origin = returnHere;
                itemId = id;
                detail();
            }
        });
        browser.start(start);
    }

    private void openChannel(String id) {
        closePresentation();
        cancelRead();
        Viewer viewer = library.viewer;
        long ticket = generation;
        Runnable leave = origin;
        back = () -> { cancelRead(); leave.run(); };
        screens.notice("Tuning live channel…", null, back);
        // Never interrupt a tuner allocation midway. The serial worker always drains the
        // result and releases a late handle before the queued logout, even on Home.
        var pending = new java.util.concurrent.atomic.AtomicReference<Playback.Selection>();
        abandonTune = () -> {
            Playback.Selection abandoned = pending.getAndSet(null);
            if (abandoned == null) return;
            try { LiveTune.close(viewer, abandoned.liveId()); }
            catch (java.io.IOException ignored) { /* Best effort after navigation. */ }
        };
        worker.execute(() -> {
            try {
                pending.set(LiveTune.open(viewer, id));
                ui.post(() -> {
                    if (ticket != generation) return;
                    abandonTune = null;
                    play(pending.getAndSet(null));
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (ticket != generation) return;
                    abandonTune = null;
                    if (denied(error) || error instanceof SSLException) login("Access changed. Sign in again.");
                    else screens.notice("Live channel unavailable. Check the tuner or format.", () -> openChannel(id), back);
                });
            }
        });
    }

    private void detail() {
        Library current = library;
        String id = itemId;
        load("Opening details…", () -> current.details(id), this::showDetail, this::detail, origin);
    }

    private void showDetail(Library.Details details) {
        back = origin;
        Library current = library;
        titleView = new DetailsView(this, transport, current.viewer, () -> login("Access changed. Sign in again."));
        titleView.show(details, () -> resolve(false), () -> resolve(true),
                () -> resolve(true, ProgressiveNegotiation.BITRATE),
                () -> load("Updating favorites…", () -> current.favorite(details.item().id(), !details.favorite()),
                        this::showDetail, this::detail, origin), origin);
    }

    private void resolve(boolean restart) { resolve(restart, 0); }

    private void resolve(boolean restart, int bitrate) {
        Library current = library;
        String id = itemId;
        load(bitrate == 0 ? "Checking direct play…" : "Starting 4 Mbps transcode…",
                () -> Playback.resolve(current, id, restart, Media3Player::supports, bitrate),
                this::play, () -> resolve(restart, bitrate), this::detail);
    }

    private <T> void load(String message, Callable<T> query, Consumer<T> display, Runnable retry, Runnable leave) {
        closePresentation();
        cancelRead();
        long ticket = generation;
        Library account = library;
        back = () -> { cancelRead(); leave.run(); };
        screens.notice(message, null, back);
        read = worker.submit(() -> {
            try {
                T result = query.call();
                ui.post(() -> {
                    if (ticket != generation) return;
                    read = null;
                    display.accept(result);
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (library == account && denied(error)) {
                        login("Access changed. Sign in again.");
                    } else if (ticket == generation) {
                        read = null;
                        if (error instanceof Playback.Unsupported) {
                            screens.notice("Playback unavailable for this source and quality. Try another option.", null, leave);
                        } else if (error instanceof SSLException) {
                            login("TLS verification failed. Check the address and certificate.");
                        } else {
                            screens.notice("Could not load this from Jellyfin. Check your connection or return.", retry, leave);
                        }
                    }
                });
            }
        });
    }

    private static boolean denied(Exception error) {
        return error instanceof Transport.Status status && status.denied();
    }

    private void play(Playback.Selection selection) {
        try {
            watching = new Watching(selection);
            back = watching::back;
            watching.player.play(selection, library.viewer.token, watching);
        } catch (RuntimeException unsupported) {
            if (watching == null && selection.live()) {
                Viewer viewer = library.viewer;
                worker.execute(() -> {
                    try { LiveTune.close(viewer, selection.liveId()); }
                    catch (java.io.IOException ignored) { /* The stream was never attached. */ }
                });
                back = origin;
                screens.notice("Cannot start live playback on this device.", null, back);
            } else playbackFailed();
        }
    }

    private void stopPlayer(boolean failed) {
        if (watching == null) return;
        Watching old = watching;
        watching = null;
        old.stop(failed);
    }

    private void playbackFailed() {
        Watching previous = watching;
        stopPlayer(true);
        if (previous != null && previous.live) {
            back = origin;
            screens.notice("Channel interrupted.", () -> openChannel(previous.playingId), back);
            return;
        }
        back = this::detail;
        screens.notice("Playback stopped. Check the connection or choose a compatible title.", () -> resolve(false), back);
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (watching != null && watching.handle(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    private final class Watching implements PlayerPort.Events {
        final Viewer account = library.viewer;
        final PlayerPort player;
        final Screens.Controls controls;
        final Reports reports;
        private final String playingId;
        private final boolean live;
        private boolean ready;
        private Future<?> pendingResume;
        private int intent;
        private int elapsed;
        private final Runnable hide = this::hideIfPlaying;
        private final Runnable tick = this::tick;

        Watching(Playback.Selection selection) {
            playingId = selection.item();
            live = selection.live();
            reports = new Reports(account, selection);
            controls = screens.new Controls(this::toggle, () -> skip(-10), () -> skip(10), this::ended);
            player = playerFactory.apply(controls.frame, transport);
            controls.bind(player, selection);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }

        private void tick() {
            if (watching != this) return;
            controls.update(player);
            if (++elapsed == 12) {
                elapsed = 0;
                report(false, false, false);
            }
            ui.postDelayed(tick, 1000);
        }

        private void report(boolean start, boolean stop, boolean failed) {
            if (!ready && !stop) return;
            long position = player.position();
            boolean paused = player.paused();
            boolean seekable = player.seekable();
            worker.execute(() -> {
                try {
                    if (stop) reports.stop(position, failed);
                    else if (start) reports.start(position, paused, seekable);
                    else reports.progress(position, paused, seekable);
                } catch (Exception error) {
                    ui.post(() -> {
                        if (library == null || library.viewer != account) return;
                        if (denied(error)) login("Access changed. Sign in again.");
                        else if (watching == this) playbackFailed();
                        else if (stop && watching == null) {
                            cancelRead();
                            back = MainActivity.this::home;
                            screens.notice("Jellyfin could not confirm your last position.", null, back);
                        }
                    });
                }
            });
        }

        @Override public void ready() {
            if (watching != this || ready) return;
            ready = true;
            report(true, false, false);
            tick();
            resetHide();
        }

        @Override public void changed() {
            if (watching != this || !ready) return;
            report(false, false, false);
            controls.update(player);
            if (player.paused()) controls.show();
            resetHide();
        }

        @Override public void error(boolean denied) {
            if (watching != this) return;
            if (denied) login("Access changed. Sign in again.");
            else playbackFailed();
        }

        @Override public void ended() {
            if (watching != this) return;
            stopPlayer(false);
            origin.run();
        }

        void stop(boolean failed) {
            cancelResume();
            ui.removeCallbacks(hide);
            ui.removeCallbacks(tick);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            report(false, true, failed);
            player.release();
        }

        void back() {
            if (controls.visible()) controls.hide(); else ended();
        }
        void toggle() {
            if (pendingResume != null || !player.paused()) pause(); else resume();
        }

        void cancelResume() {
            intent++;
            if (pendingResume != null) {
                pendingResume.cancel(true);
                pendingResume = null;
            }
        }

        void pause() {
            cancelResume();
            player.pause(true);
        }

        void resume() {
            if (watching != this || !player.paused() || pendingResume != null) return;
            Library current = library;
            int ticket = ++intent;
            // A buffered frame needs no network access. Check the current account and item first.
            pendingResume = worker.submit(() -> {
                try {
                    if (live) LiveTune.verify(account, playingId); else current.detail(playingId);
                    ui.post(() -> {
                        if (watching != this || ticket != intent || library != current) return;
                        pendingResume = null;
                        player.pause(false);
                    });
                } catch (Exception failure) {
                    ui.post(() -> {
                        if (watching != this || ticket != intent || library != current) return;
                        pendingResume = null;
                        error(denied(failure));
                    });
                }
            });
        }
        void skip(int seconds) { if (player.seekable()) player.skip(seconds); }
        void resetHide() {
            ui.removeCallbacks(hide);
            ui.postDelayed(hide, 6000);
        }
        void hideIfPlaying() {
            if (watching == this && !player.paused()) controls.hide();
        }

        boolean handle(KeyEvent event) {
            int code = event.getKeyCode();
            boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
            if (down) resetHide();
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (controls.visible()) return false;
                    if (down) controls.show();
                    return true;
                }
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_STOP -> {
                    if (!down || event.getRepeatCount() != 0) return true;
                    controls.show();
                    switch (code) {
                        case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> toggle();
                        case KeyEvent.KEYCODE_MEDIA_PLAY -> resume();
                        case KeyEvent.KEYCODE_MEDIA_PAUSE -> pause();
                        case KeyEvent.KEYCODE_MEDIA_REWIND -> skip(-10);
                        case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> skip(10);
                        case KeyEvent.KEYCODE_MEDIA_STOP -> ended();
                    }
                    return true;
                }
                default -> { return false; }
            }
        }
    }
}
