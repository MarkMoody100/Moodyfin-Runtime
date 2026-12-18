package org.moodyfin.tv;

import static org.junit.Assert.*;

import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
public class ScreenTest {
    @Test public void coldAndWarmStartArePrivateAndInvalidOriginNeverLogsIn() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            assertNotEquals(0, activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);
            EditText server = activity.findViewById(R.id.server);
            EditText password = activity.findViewById(R.id.password);
            assertFalse(password.isSaveEnabled());
            assertEquals(R.id.username, server.getNextFocusDownId());
            assertEquals(R.id.submit, password.getNextFocusDownId());
            server.setText("http://example.test");
            ((EditText) activity.findViewById(R.id.username)).setText("viewer");
            password.setText("synthetic password");
            activity.findViewById(R.id.submit).performClick();
            assertEquals("", ((EditText) activity.findViewById(R.id.password)).getText().toString());
            ((EditText) activity.findViewById(R.id.password)).setText("private");
            controller.pause().stop().restart().start().resume();
            assertEquals("", ((EditText) activity.findViewById(R.id.password)).getText().toString());
            assertEquals("", ((EditText) activity.findViewById(R.id.username)).getText().toString());
        }
    }

    @Test public void focusMovesBetweenCardsAndReturnsByStableKey() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            Library.Item a = new Library.Item("a", "A", "Movie", "", 2020, 0, 0);
            Library.Item b = new Library.Item("b", "B", "Movie", "", 2021, 0, 0);
            List<Library.Row> rows = List.of(new Library.Row("one", "Latest", List.of(a, b)),
                    new Library.Row("two", "Watching", List.of(a)));
            HomeView home = new HomeView(activity, null, null);
            home.show(rows, new Focus(0, 1), (i,j) -> {}, java.util.Map.of("Refresh", () -> {}));
            // Installing a new content view queues a frame, not just a main-looper task.
            View decor = activity.getWindow().getDecorView();
            decor.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
            decor.layout(0, 0, 1920, 1080);
            org.robolectric.shadows.ShadowLooper.idleMainLooper();
            View first = decor.findFocus();
            assertTrue(first instanceof Button && first.isFocused());
            assertTrue(((Button) first).getText().toString().startsWith("B\n"));
            assertTrue(first.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_DOWN)));
            View next = decor.findFocus();
            assertNotSame(first, next);
            assertTrue(next instanceof Button && next.isFocused());
            assertTrue(next.getContentDescription().toString().startsWith("Watching, A,"));
        }
    }
}
