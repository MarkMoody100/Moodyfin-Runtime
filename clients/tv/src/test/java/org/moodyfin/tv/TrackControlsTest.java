package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.MOVIE;

import android.app.Activity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Consumer;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
public class TrackControlsTest {
    private static final class Decoder implements PlayerPort {
        long position = 100;
        long target = -1;
        boolean seekable = true;
        boolean captions;
        int audio;
        Consumer<String> output;
        public void play(Playback.Selection selection, String token, Events events) {}
        public void pause(boolean value) {}
        public void skip(int seconds) { fail("Segment seeks must be absolute"); }
        public void seekTo(long value) { target = value; }
        public boolean seekable() { return seekable; }
        public boolean paused() { return false; }
        public long position() { return position; }
        public long duration() { return 30000; }
        public void release() {}
        public void captions(Consumer<String> sink) { output = sink; }
        public String trackLabel(Track type) {
            return type == Track.AUDIO ? "Audio: " + audio : "Captions: " + (captions ? "English" : "Off");
        }
        public void cycle(Track type) {
            if (type == Track.AUDIO) audio++;
            else {
                captions = !captions;
                output.accept(captions ? "A caption" : "");
            }
        }
    }

    private static TextView find(FrameLayout frame, String label) {
        ArrayList<View> matches = new ArrayList<>();
        frame.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT);
        for (View match : matches) {
            if (match.isShown() && match instanceof TextView text && label.contentEquals(text.getText())) return text;
        }
        return null;
    }

    @Test public void remoteCyclesTracksWithoutLosingFocusAndRechecksTheWindowAtClick() {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            FrameLayout frame = new FrameLayout(activity);
            LinearLayout panel = new LinearLayout(activity);
            panel.setOrientation(LinearLayout.VERTICAL);
            Button toggle = new Screens(activity).button("Pause", () -> {});
            panel.addView(toggle);
            frame.addView(panel);
            activity.setContentView(frame);
            toggle.requestFocus();
            Decoder decoder = new Decoder();
            Playback.Selection selection = new Playback.Selection(MOVIE, MOVIE, "session", 0,
                    Collections.singletonList(new Segment("Skip intro", 1000, 15501)));
            TrackControls controls = new TrackControls(frame, panel, toggle, decoder, selection);
            controls.update();
            assertTrue(toggle.hasFocus());
            assertNull(find(frame, "Skip intro"));
            TextView audio = find(frame, "Audio: 0");
            assertTrue(audio.requestFocus());
            audio.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER));
            audio.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER));
            assertSame(audio, find(frame, "Audio: 1"));
            assertTrue(audio.hasFocus());
            find(frame, "Captions: Off").performClick();
            panel.setVisibility(View.GONE);
            assertNotNull(find(frame, "A caption"));
            panel.setVisibility(View.VISIBLE);
            find(frame, "Captions: English").performClick();
            assertNull(find(frame, "A caption"));
            decoder.position = 1000;
            controls.update();
            TextView skip = find(frame, "Skip intro");
            assertTrue(skip.requestFocus());
            assertEquals(-1, decoder.target);
            decoder.position = 16000;
            skip.performClick();
            assertEquals(-1, decoder.target);
            assertTrue(toggle.hasFocus());
            decoder.position = 1200;
            decoder.seekable = false;
            controls.update();
            assertNull(find(frame, "Skip intro"));
            decoder.seekable = true;
            controls.update();
            find(frame, "Skip intro").performClick();
            assertEquals(15501, decoder.target);
        }
    }
}
