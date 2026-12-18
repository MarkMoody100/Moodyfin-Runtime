package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;

import android.view.KeyEvent;
import android.view.View;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** Exercise the Activity's actual remote input, serial writes and view transitions without a decoder. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
public class RemotePlaybackTest {
    private final Server server = new Server();
    private final Decoder player = new Decoder();
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private ExecutorService worker;

    private static class Decoder implements PlayerPort {
        boolean paused, released;
        int resumes;
        Events events;
        public void play(Playback.Selection selection, String token, Events events) {
            this.events = events;
            events.ready();
        }
        public void pause(boolean value) {
            if (!value) resumes++;
            paused = value;
            events.changed();
        }
        public void skip(int seconds) {}
        public boolean seekable() { return true; }
        public boolean paused() { return paused; }
        public long position() { return 95000; }
        public long duration() { return 360000; }
        public void release() { released = true; }
    }

    private Field field(String name) throws Exception {
        Field field = MainActivity.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    @Before public void start() throws Exception {
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        activity.playerFactory = (frame, transport) -> player;
        worker = (ExecutorService) field("worker").get(activity);
        field("library").set(activity, new Library(viewer(server)));
        field("itemId").set(activity, MOVIE);
        field("rowId").set(activity, "jellyfin.latest");
        field("lastColumn").set(activity, 1);
        Method start = MainActivity.class.getDeclaredMethod("play", Playback.Selection.class);
        start.setAccessible(true);
        start.invoke(activity, new Playback.Selection(MOVIE, "source", "session", 0));
        drain();
    }

    @After public void close() { controller.close(); }

    private void drain() throws Exception {
        worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
        ShadowLooper.idleMainLooper();
    }

    private void press(int code) {
        assertTrue(activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code)));
    }

    @Test public void revokedItemMustNotPlayBufferedFrames() throws Exception {
        press(KeyEvent.KEYCODE_MEDIA_PAUSE);
        drain();
        server.detail = ITEM.replace("Full", "None");
        press(KeyEvent.KEYCODE_MEDIA_PLAY);
        drain();
        assertEquals(0, player.resumes);
        assertTrue(player.released);
        assertNotNull(activity.findViewById(R.id.password));
    }

    @Test public void successfulResumeRechecksItemBeforePlaying() throws Exception {
        press(KeyEvent.KEYCODE_MEDIA_PAUSE);
        drain();
        server.paths.clear();
        press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        assertTrue(player.paused);
        drain();
        assertTrue(server.paths.contains("Items/" + MOVIE));
        assertEquals(1, player.resumes);
    }

    @Test public void homeExposesBrowseAndRemoteSearchAfterPlayback() throws Exception {
        press(KeyEvent.KEYCODE_MEDIA_STOP);
        drain();
        View decor = activity.getWindow().getDecorView();
        java.util.ArrayList<View> found = new java.util.ArrayList<>();
        decor.findViewsWithText(found, "Search", View.FIND_VIEWS_WITH_TEXT);
        assertFalse("No search entry after playback", found.isEmpty());
        found.get(0).performClick();
        found.clear();
        activity.getWindow().getDecorView().findViewsWithText(found, "Search your library", View.FIND_VIEWS_WITH_TEXT);
        assertFalse("Search input screen not reachable", found.isEmpty());
    }

    private View find(String label) {
        java.util.ArrayList<View> views = new java.util.ArrayList<>();
        activity.getWindow().getDecorView().findViewsWithText(views, label, View.FIND_VIEWS_WITH_TEXT);
        assertFalse("Missing " + label, views.isEmpty());
        return views.get(0);
    }

    @Test public void detailAllowsFavoriteAndRefreshesTheCurrentItem() throws Exception {
        press(KeyEvent.KEYCODE_MEDIA_STOP);
        drain();
        View latest = find("A film");
        java.util.ArrayList<View> cards = new java.util.ArrayList<>();
        latest.getRootView().findViewsWithText(cards, "A film", View.FIND_VIEWS_WITH_TEXT);
        for (View card : cards) if (card instanceof android.widget.Button && card.getContentDescription().toString().startsWith("Continue watching,")) card.performClick();
        drain();
        find("Add favorite").performClick();
        drain();
        assertTrue(server.paths.contains("UserFavoriteItems/" + MOVIE));
        assertNotNull(find("Remove favorite"));
    }

    @Test public void quickConnectIsAvailableWithoutEnteringPassword() {
        controller.pause().stop().restart().start().resume();
        assertNotNull(find("Quick Connect"));
        assertNotNull(activity.findViewById(R.id.password));
    }

    @Test public void stopReturnsToOriginAfterFinalReport() throws Exception {
        press(KeyEvent.KEYCODE_MEDIA_STOP);
        drain();
        assertTrue(player.released);
        assertEquals(1, Collections.frequency(server.paths, "Sessions/Playing/Stopped"));
        assertTrue(server.paths.indexOf("Sessions/Playing/Stopped") < server.paths.indexOf("Moodyfin/v1/bootstrap"));
        View decor = activity.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, 1920, 1080);
        ShadowLooper.idleMainLooper();
        assertTrue(decor.findFocus().getContentDescription().toString().startsWith("Latest Movies, A film,"));
    }
}
