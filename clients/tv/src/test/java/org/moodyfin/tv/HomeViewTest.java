package org.moodyfin.tv;

import static org.junit.Assert.*;

import android.graphics.Bitmap;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.Request;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-television-xhdpi")
public class HomeViewTest {
    private static final Library.Item FIRST = new Library.Item(LibraryTest.MOVIE, "First", "Movie", "The first story", 2020, 600000, 45000);
    private static final Library.Item NEXT = new Library.Item(LibraryTest.OTHER, "Second", "Movie", "A second story", 2021, 720000, 0);
    private static final List<Library.Row> ROWS = List.of(new Library.Row("one", "Latest", List.of(FIRST, NEXT)),
            new Library.Row("two", "Continue", List.of(FIRST)));

    private static View layout(MainActivity activity) {
        View decor = activity.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, 1920, 1080);
        ShadowLooper.idleMainLooper();
        return decor;
    }

    private static Button move(View decor, int code) {
        assertTrue(decor.findFocus().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code)));
        return (Button) decor.findFocus();
    }

    private static boolean hasLabel(View view, String title) {
        if (view instanceof TextView text && title.contentEquals(text.getText())) return true;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) if (hasLabel(group.getChildAt(i), title)) return true;
        }
        return false;
    }

    @Test public void focusDrivesHeroAndNearestRowWithoutArtworkOrFocusTheft() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            HomeView home = new HomeView(activity, null, null);
            AtomicReference<Focus> selection = new AtomicReference<>();
            home.show(ROWS, new Focus(0, 1), (r,c) -> selection.set(new Focus(r,c)), Map.of("Refresh", () -> {}));
            View decor = layout(activity);
            Button restored = (Button) decor.findFocus();
            assertTrue(restored.getText().toString().startsWith("Second\n"));
            assertTrue(hasLabel(decor, "Second"));
            Button nearest = move(decor, KeyEvent.KEYCODE_DPAD_DOWN);
            assertTrue(nearest.getContentDescription().toString().startsWith("Continue, First,"));
            assertTrue(hasLabel(decor, "First"));
            assertFalse(hasLabel(decor, "Second"));
            layout(activity);
            assertSame(nearest, decor.findFocus());
            nearest.performClick();
            assertEquals(new Focus(1, 0), selection.get());
            home.close();
            home.close();
            assertFalse(hasLabel(decor, "First"));
        }
    }

    @Test public void sixActionsAreReachableAndDownRestoresCard() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity activity = controller.get();
            HomeView home = new HomeView(activity, null, null);
            Map<String, Runnable> actions = new LinkedHashMap<>();
            AtomicReference<String> clicked = new AtomicReference<>();
            for (String label : List.of("Search", "Browse", "Next Up", "Discover", "Refresh", "Sign out")) {
                actions.put(label, () -> clicked.set(label));
            }
            home.show(ROWS, new Focus(0, 1), (r,c) -> {}, actions);
            View decor = layout(activity);
            View card = decor.findFocus();
            Button action = move(decor, KeyEvent.KEYCODE_DPAD_UP);
            for (String label : actions.keySet()) {
                assertEquals(label, action.getText().toString());
                action.performClick();
                assertEquals(label, clicked.get());
                action = move(decor, KeyEvent.KEYCODE_DPAD_RIGHT);
            }
            assertSame(card, move(decor, KeyEvent.KEYCODE_DPAD_DOWN));
            home.close();
            HomeView empty = new HomeView(activity, null, null);
            empty.show(List.of(), null, (r,c) -> fail(), actions);
            assertEquals("Search", ((Button) layout(activity).findFocus()).getText().toString());
            empty.close();
        }
    }

    @Test public void artworkRequestsAreAuthenticatedBoundedAndOriginRelative() throws Exception {
        Transport transport = new Transport("https://example.test:8920/jf/");
        Viewer viewer = LibraryTest.viewer(new LibraryTest.Server());
        for (boolean hero : new boolean[]{true, false}) {
            Request request = Artwork.request(transport, viewer, FIRST.id(), hero);
            assertEquals("https://example.test:8920/jf/Items/" + FIRST.id() + "/Images/"
                    + (hero ? "Backdrop" : "Primary") + "/0", request.url().toString().split("\\?")[0]);
            assertEquals(transport.authorization(viewer.token), request.header("Authorization"));
            assertFalse(request.url().toString().contains(viewer.token));
            assertNotNull(request.url().queryParameter("maxWidth"));
            assertNotNull(request.url().queryParameter("maxHeight"));
            assertTrue(request.cacheControl().noStore());
        }
        assertThrows(Transport.Status.class, () -> Artwork.request(transport, viewer, "https://other.invalid", true));
        assertThrows(Transport.Status.class, () -> Artwork.request(transport, viewer, "../a", false));
    }

    @Test public void artworkDropsOversizedPayloadsAndDownsamplesBeforeDisplay() throws Exception {
        assertThrows(IOException.class, () -> Artwork.decode(new ByteArrayInputStream(new byte[2 * 1024 * 1024 + 1]), true));
        Bitmap bitmap = Bitmap.createBitmap(1024, 1024, Bitmap.Config.ARGB_8888);
        ByteArrayOutputStream jpg = new ByteArrayOutputStream();
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, jpg));
        Bitmap poster = Artwork.decode(new ByteArrayInputStream(jpg.toByteArray()), false);
        assertNotNull(poster);
        assertTrue(poster.getWidth() <= 320 && poster.getHeight() <= 480);
    }
}
