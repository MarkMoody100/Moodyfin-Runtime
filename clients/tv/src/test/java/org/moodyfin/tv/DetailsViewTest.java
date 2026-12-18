package org.moodyfin.tv;

import static org.junit.Assert.*;

import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
public class DetailsViewTest {
    private static final String STORY = "A full synopsis for the living room.\n".repeat(30) + "Final line.";
    private final List<String> actions = new ArrayList<>();
    private DetailsView details;

    private View display(MainActivity activity, boolean resume, boolean favorite) {
        Library.Item item = new Library.Item(LibraryTest.MOVIE, "The film", "Movie", STORY, 2024,
                5_400_000L, resume ? 90_000L : 0L);
        details = new DetailsView(activity, null, null, () -> fail("Unexpected denial"));
        details.show(new Library.Details(item, favorite, "Movie  ·  2024  ·  Community 8/10"),
                () -> actions.add("play"), () -> actions.add("restart"), () -> actions.add("transcode"),
                () -> actions.add("favorite"), () -> actions.add("back"));
        View decor = activity.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, 1920, 1080);
        ShadowLooper.idleMainLooper();
        return decor;
    }

    private static TextView text(View view, String value) {
        if (view instanceof TextView label && label.getText().toString().contains(value)) return label;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView label = text(group.getChildAt(i), value);
                if (label != null) return label;
            }
        }
        return null;
    }

    private static void key(View decor, int code) {
        assertTrue(decor.findFocus().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code)));
    }

    @Test public void remoteReachesResumeRestartExplicitTranscodeFavoriteAndBack() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            View decor = display(controller.get(), true, false);
            assertNotNull(text(decor, "Community 8/10"));
            assertSame(text(decor, "Resume at 0:01:30"), decor.findFocus());
            decor.findFocus().performClick();
            key(decor, KeyEvent.KEYCODE_DPAD_RIGHT);
            assertSame(text(decor, "Start over"), decor.findFocus());
            decor.findFocus().performClick();
            key(decor, KeyEvent.KEYCODE_DPAD_DOWN);
            assertSame(text(decor, "Start at 4 Mbps · no seeking"), decor.findFocus());
            decor.findFocus().performClick();
            key(decor, KeyEvent.KEYCODE_DPAD_RIGHT);
            assertSame(text(decor, "Add favorite"), decor.findFocus());
            decor.findFocus().performClick();
            key(decor, KeyEvent.KEYCODE_DPAD_RIGHT);
            assertSame(text(decor, "Back"), decor.findFocus());
            decor.findFocus().performClick();
            assertEquals(List.of("play", "restart", "transcode", "favorite", "back"), actions);
            details.close();
        }
    }

    @Test public void longSynopsisScrollsByRemoteAndClosedActionsAreInert() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            View decor = display(controller.get(), false, true);
            Button play = (Button) decor.findFocus();
            assertEquals("Play", play.getText().toString());
            assertNull(text(decor, "Start over"));
            assertNotNull(text(decor, "Remove favorite"));
            assertNotNull(text(decor, STORY));
            key(decor, KeyEvent.KEYCODE_DPAD_UP);
            assertTrue(decor.findFocus() instanceof ScrollView);
            ScrollView synopsis = (ScrollView) decor.findFocus();
            key(decor, KeyEvent.KEYCODE_DPAD_DOWN);
            assertTrue(synopsis.getScrollY() > 0);
            for (int i = 0; i < 80 && synopsis.isFocused(); i++) key(decor, KeyEvent.KEYCODE_DPAD_DOWN);
            assertSame(play, decor.findFocus());
            details.close();
            details.close();
            assertNull(text(decor, STORY));
            play.performClick();
            assertTrue(actions.isEmpty());
        }
    }
}
