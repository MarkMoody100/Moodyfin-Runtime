package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Handler;
import android.os.Looper;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class QuickConnectTest {
    private static final String CHALLENGE = "{\"Code\":\"012345\",\"Secret\":\"test+value&x=1\",\"Authenticated\":false}";
    private final List<String> paths = new ArrayList<>();
    private final List<String> codes = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private final List<Viewer> viewers = new ArrayList<>();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final QuickConnect controller = new QuickConnect(this::send, tasks::add, main);
    private boolean enabled = true;
    private boolean approved;
    private boolean mismatched;
    private boolean expired;

    private String send(String path, String token, JSONObject body) throws IOException {
        paths.add(path);
        if (path.equals("Sessions/Logout")) {
            assertEquals("synthetic-token", token);
            return "";
        }
        assertNull(token);
        return switch (path) {
            case "QuickConnect/Enabled" -> {
                assertNull(body);
                yield Boolean.toString(enabled);
            }
            case "QuickConnect/Initiate" -> {
                assertNotNull(body);
                yield CHALLENGE;
            }
            case "QuickConnect/Connect?secret=test%2Bvalue%26x%3D1" -> {
                assertNull(body);
                if (expired) throw new Transport.Status(404);
                if (mismatched) yield CHALLENGE.replace("012345", "987654").replace("false", "true");
                yield approved ? CHALLENGE.replace("false", "true") : CHALLENGE;
            }
            case "Users/AuthenticateWithQuickConnect" -> {
                assertTrue(approved);
                assertEquals("test+value&x=1", body.optString("Secret"));
                assertEquals(1, body.length());
                yield new LibraryTest.Server().login;
            }
            default -> throw new AssertionError("unexpected route");
        };
    }

    private void begin() {
        controller.start(codes::add, viewers::add, errors::add);
        assertTrue(paths.isEmpty());
        runTasks();
    }

    private void runTasks() {
        while (!tasks.isEmpty()) {
            tasks.remove().run();
            shadowOf(Looper.getMainLooper()).idle();
        }
    }

    private void advance(int seconds) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds));
    }

    @Test public void waitsForApprovalAndExchangesOnlyOnce() {
        begin();
        assertEquals(List.of("012345"), codes);
        assertEquals(2, paths.size());
        advance(5);
        runTasks();
        assertEquals(3, paths.size());
        assertTrue(viewers.isEmpty());
        approved = true;
        advance(5);
        runTasks();
        assertEquals(1, viewers.size());
        assertEquals("synthetic-token", viewers.get(0).token);
        advance(180);
        runTasks();
        assertEquals(5, paths.size());
        assertTrue(errors.isEmpty());
    }

    @Test public void disabledDoesNotCreateAChallenge() {
        enabled = false;
        begin();
        assertEquals(List.of("QuickConnect/Enabled"), paths);
        assertEquals(1, errors.size());
        assertTrue(codes.isEmpty());
    }

    @Test public void backCancelsQueuedPoll() {
        begin();
        advance(5);
        controller.cancel();
        runTasks();
        advance(180);
        assertEquals(2, paths.size());
        assertTrue(tasks.isEmpty());
        assertTrue(errors.isEmpty());
    }

    @Test public void staleExchangeRevokesTokenWithoutReplacingNewChallenge() {
        begin();
        approved = true;
        advance(5);
        tasks.remove().run();
        assertEquals("Users/AuthenticateWithQuickConnect", paths.get(3));
        controller.start(codes::add, viewers::add, errors::add);
        shadowOf(Looper.getMainLooper()).idle();
        runTasks();
        assertEquals(2, codes.size());
        assertTrue(viewers.isEmpty());
        assertTrue(paths.contains("Sessions/Logout"));
        assertTrue(errors.isEmpty());
        controller.cancel();
    }

    @Test public void localDeadlineExpiresEvenWithQueuedWork() {
        begin();
        advance(180);
        runTasks();
        assertEquals(2, paths.size());
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("expired"));
    }

    @Test public void serverExpiryReturnsToManualSetupWithoutLeakingTheSecret() {
        expired = true;
        begin();
        advance(5);
        runTasks();
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("expired"));
        assertFalse(errors.get(0).contains("test"));
        assertTrue(viewers.isEmpty());
    }

    @Test public void refusesAnApprovalForADifferentCode() {
        mismatched = true;
        begin();
        advance(5);
        runTasks();
        assertTrue(viewers.isEmpty());
        assertEquals(1, errors.size());
        assertFalse(errors.get(0).contains("test"));
        assertEquals(3, paths.size());
    }
}
