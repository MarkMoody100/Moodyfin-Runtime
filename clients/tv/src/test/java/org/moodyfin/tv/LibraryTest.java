package org.moodyfin.tv;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.List;
import org.json.JSONObject;
import org.junit.Test;

public class LibraryTest {
    static final String USER = "11111111111111111111111111111111";
    static final String MOVIE = "22222222222222222222222222222222";
    static final String OTHER = "33333333333333333333333333333333";
    static final String ME = "{\"Id\":\"" + USER + "\",\"Policy\":{\"IsDisabled\":false,\"EnableMediaPlayback\":true}}";
    static final String ITEM = "{\"Id\":\"" + MOVIE + "\",\"Name\":\"A film\",\"Type\":\"Movie\",\"PlayAccess\":\"Full\",\"UserData\":{\"PlaybackPositionTicks\":345678901}}";
    static final String BOOT = """
            {"serverId":"example","contractMin":"1.0","contractMax":"1.0","policyRevision":"p1",
             "capabilities":[],"preferences":{"revision":"r1","values":{},"lockedKeys":[],"editableKeys":[]},
             "navigation":["home"],"rows":[
              {"rowId":"jellyfin.continue","kind":"continueWatching","title":"Continue Watching","source":"jellyfin","order":1,"pageSize":20},
              {"rowId":"unknown","kind":"continueWatching","title":"Ignore","source":"jellyfin","order":0,"pageSize":20},
              {"rowId":"jellyfin.latest","kind":"horizontalCards","title":"Latest","source":"jellyfin","order":0,"pageSize":20}]}
            """;

    static final class Server implements Api {
        final List<String> paths = new CopyOnWriteArrayList<>();
        String bootstrap = BOOT;
        String me = ME;
        String detail = ITEM;
        String playback = "{}";
        String login = "{\"User\":" + ME + ",\"ServerId\":\"example\",\"AccessToken\":\"synthetic-token\"}";
        JSONObject lastPost;
        IOException pluginError;
        String deniedPath = "never";
        int denial = 403;

        @Override public String send(String path, String token, JSONObject body) throws IOException {
            paths.add(path);
            assertFalse(path.contains("userId"));
            if (body != null) lastPost = body;
            if (path.equals("Users/AuthenticateByName")) {
                assertNull(token);
                return login;
            }
            assertEquals("synthetic-token", token);
            if (path.equals(deniedPath)) throw new Transport.Status(denial);
            if (path.equals("Users/Me")) return me;
            if (path.startsWith("UserItems/Resume?")) return "{\"Items\":[" + ITEM + "]}";
            if (path.startsWith("Items/Latest?")) return "[" + ITEM + "," + ITEM.replace(MOVIE, OTHER) + "]";
            if (path.equals("Items/" + MOVIE)) return detail;
            if (path.equals("UserFavoriteItems/" + MOVIE)) {
                detail = ITEM.replace("\"UserData\":{", "\"UserData\":{\"IsFavorite\":true,");
                return "{\"IsFavorite\":true}";
            }
            if (path.endsWith("/PlaybackInfo")) return playback;
            if (path.startsWith("MediaSegments/")) return "{\"Items\":[]}";
            if (path.startsWith("Sessions/")) return "";
            if (pluginError != null) throw pluginError;
            if (path.equals("Moodyfin/v1/bootstrap")) return bootstrap;
            if (path.equals("Moodyfin/v1/preferences")) return "{\"revision\":\"r5\",\"values\":{\"homeFirst\":\"jellyfin.continue\"},\"editableKeys\":[\"homeFirst\"]}";
            String id = path.substring("Moodyfin/v1/rows/".length());
            assertTrue(id.equals("jellyfin.continue") || id.equals("jellyfin.latest"));
            return """
                    {"rowId":"%s","revision":"r1","partial":false,"asOf":"2026-01-01T00:00:00Z","items":[
                     {"ref":{"kind":"external","itemKey":"x","title":"Forbidden","mediaType":"movie","jellyfinId":"%s"},"availability":{"state":"playable"},"allowedActions":[]},
                     {"ref":{"kind":"library","itemKey":"z","title":"Stale","mediaType":"movie","jellyfinId":"44444444444444444444444444444444"},"availability":{"state":"playable"},"allowedActions":[]},
                     {"ref":{"kind":"library","itemKey":"a","title":"Untrusted","mediaType":"movie","jellyfinId":"%s"},"availability":{"state":"playable"},"allowedActions":[]}]}
                    """.formatted(id, MOVIE, OTHER);
        }
    }

    static Viewer viewer(Server api) throws Exception {
        return Viewer.login(api, "viewer", "synthetic password");
    }

    @Test public void proxyPathAndHttpsOnly() {
        for (String base : List.of("https://example.test:8920/jf", "https://example.test:8920/jf/")) {
            Transport transport = new Transport(base);
            assertEquals("https://example.test:8920/jf/Moodyfin/v1/bootstrap", transport.url("Moodyfin/v1/bootstrap"));
            assertFalse(transport.media.followRedirects());
            assertFalse(transport.media.followSslRedirects());
            assertThrows(IllegalArgumentException.class, () -> transport.url("/root"));
            assertThrows(IllegalArgumentException.class, () -> transport.url("../escape"));
        }
        for (String bad : List.of("http://example.test", "https://a@b", "file:///a", "https://a/?b", "https://a#b", "https://a/../b", "https://a/%2f", "https://a:0", "https://a:65536", "https://a/\\b")) {
            assertThrows(IllegalArgumentException.class, () -> new Transport(bad));
        }
    }

    @Test public void cancelledAccountCannotScheduleFurtherReadsOrPlayback() {
        Transport transport = new Transport("https://example.test/jf");
        transport.closeAccount();
        assertThrows(java.io.InterruptedIOException.class, () -> transport.send("Users/Me", "old", null));
        assertThrows(java.io.InterruptedIOException.class, () -> transport.send("Items/" + MOVIE + "/PlaybackInfo", "old", new JSONObject()));
    }

    @Test public void loginAndFreshPrincipalGate() throws Exception {
        Server api = new Server();
        Viewer viewer = viewer(api);
        assertEquals("synthetic password", api.lastPost.getString("Pw"));
        assertEquals("viewer", api.lastPost.getString("Username"));
        api.me = ME.replace(USER, OTHER);
        assertThrows(Transport.Status.class, () -> new Library(viewer).home());
        assertFalse(api.paths.contains("Moodyfin/v1/bootstrap"));
        api.me = ME.replace("false", "true");
        assertThrows(Transport.Status.class, () -> new Library(viewer).detail(MOVIE));
        api.me = ME.replace("true", "false");
        assertThrows(Transport.Status.class, () -> new Library(viewer).detail(MOVIE));
        viewer.logout();
        assertTrue(api.paths.contains("Sessions/Logout"));
    }

    @Test public void pluginOrdersOnlyCurrentAuthorizedNativeItems() throws Exception {
        Server api = new Server();
        List<Library.Row> rows = new Library(viewer(api)).home();
        assertEquals(2, rows.size());
        assertEquals("jellyfin.latest", rows.get(0).id());
        assertEquals(OTHER, rows.get(0).items().get(0).id());
        assertEquals(MOVIE, rows.get(0).items().get(1).id());
        assertEquals(2, rows.get(0).items().size());
        assertEquals("A film", rows.get(0).items().get(0).title());
        assertTrue(api.paths.contains("Moodyfin/v1/rows/jellyfin.continue"));
        assertTrue(api.paths.contains("Moodyfin/v1/rows/jellyfin.latest"));
    }

    @Test public void preferenceOverridesGlobalOrderOnlyWhenAdvertised() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        assertEquals(Companion.LATEST, library.home().get(0).id());
        assertFalse(api.paths.contains("Moodyfin/v1/preferences"));
        api.bootstrap = BOOT.replace("\"capabilities\":[]", "\"capabilities\":[{\"id\":\"viewer.preferences\",\"status\":\"ready\"}]");
        assertEquals(Companion.CONTINUE, library.home().get(0).id());
        assertTrue(api.paths.contains("Moodyfin/v1/preferences"));
        api.deniedPath = "Moodyfin/v1/preferences";
        assertThrows(Transport.Status.class, library::home);
    }

    @Test public void foreignBootstrapCannotOverrideCurrentJellyfin() throws Exception {
        Server api = new Server();
        api.bootstrap = BOOT.replace("example", "unrelated");
        List<Library.Row> rows = new Library(viewer(api)).home();
        assertEquals("jellyfin.continue", rows.get(0).id());
        assertFalse(api.paths.contains("Moodyfin/v1/rows/jellyfin.continue"));
        assertTrue(api.paths.stream().anyMatch(path -> path.startsWith("Items/Latest?")
                && path.contains("includeItemTypes=Movie&") && !path.contains("Episode")));
        assertEquals("Latest Movies", rows.get(1).name());
    }

    @Test public void nativeReadsDoNotWaitForCompanion() throws Exception {
        Server server = new Server();
        CountDownLatch bootstrap = new CountDownLatch(1);
        CountDownLatch nativeRead = new CountDownLatch(1);
        Viewer viewer = Viewer.login((path, token, body) -> {
            try {
                if (path.equals("Moodyfin/v1/bootstrap")) {
                    bootstrap.countDown();
                    assertTrue(nativeRead.await(2, TimeUnit.SECONDS));
                } else if (path.startsWith("UserItems/Resume?")) {
                    nativeRead.countDown();
                    assertTrue(bootstrap.await(2, TimeUnit.SECONDS));
                }
            } catch (InterruptedException interrupted) { throw new IOException(interrupted); }
            return server.send(path, token, body);
        }, "viewer", "synthetic");
        assertEquals(2, new Library(viewer).home().size());
    }

    @Test public void pluginFailuresAreDistinctFromDenial() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        for (IOException failure : List.of(new SocketTimeoutException(),
                new java.io.InterruptedIOException("timeout"), new Transport.Status(404))) {
            api.pluginError = failure;
            assertEquals("jellyfin.continue", library.home().get(0).id());
        }
        api.pluginError = null;
        api.bootstrap = BOOT.replace("1.0", "2.0");
        assertEquals("jellyfin.continue", library.home().get(0).id());
        api.bootstrap = BOOT;
        for (int code : new int[]{401, 403}) {
            api.denial = code;
            for (String path : List.of("Moodyfin/v1/bootstrap", "Moodyfin/v1/rows/jellyfin.latest", "Users/Me")) {
                api.deniedPath = path;
                assertEquals(code, assertThrows(Transport.Status.class, library::home).code);
            }
        }
    }

    @Test public void unsupportedBootstrapKeepsNativeHome() throws Exception {
        Server api = new Server();
        api.pluginError = new Transport.Status(405);
        assertNativeHome(new Library(viewer(api)));
    }

    @Test public void rateLimitedRowDiscardsAllOrderingHints() throws Exception {
        Server api = new Server();
        api.deniedPath = "Moodyfin/v1/rows/jellyfin.latest";
        api.denial = 429;
        assertNativeHome(new Library(viewer(api)));
    }

    @Test public void companionNetworkFailureKeepsNativeHome() throws Exception {
        Server api = new Server();
        api.pluginError = new IOException("connection reset");
        assertNativeHome(new Library(viewer(api)));
    }

    private static void assertNativeHome(Library library) throws Exception {
        List<Library.Row> rows = library.home();
        assertEquals(2, rows.size());
        assertEquals("jellyfin.continue", rows.get(0).id());
        assertEquals("jellyfin.latest", rows.get(1).id());
        assertEquals(MOVIE, rows.get(1).items().get(0).id());
    }

    @Test public void companionTlsAndInterruptionCannotFallBack() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        api.pluginError = new javax.net.ssl.SSLHandshakeException("untrusted");
        assertSame(api.pluginError, assertThrows(IOException.class, library::home));
        api.pluginError = new java.io.InterruptedIOException();
        assertSame(api.pluginError, assertThrows(IOException.class, library::home));
    }

    @Test public void interruptedCompanionThreadCannotPublishNativeHome() throws Exception {
        Server api = new Server();
        IOException failure = new IOException("cancelled");
        Viewer viewer = Viewer.login((path, token, body) -> {
            if (path.equals("Moodyfin/v1/bootstrap")) {
                Thread.currentThread().interrupt();
                throw failure;
            }
            return api.send(path, token, body);
        }, "viewer", "synthetic");
        assertSame(failure, assertThrows(IOException.class, new Library(viewer)::home));
    }

    @Test public void validatedDetailAndBoundedFocusReturn() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        assertEquals(34567L, library.detail(MOVIE).positionMs());
        api.detail = ITEM.replace(MOVIE, OTHER);
        assertThrows(Transport.Status.class, () -> library.detail(MOVIE));
        api.detail = ITEM.replace("Full", "None");
        assertThrows(Transport.Status.class, () -> library.detail(MOVIE));
        List<Library.Row> rows = library.home();
        assertEquals(new Focus(0, 1), Focus.restore(rows, "jellyfin.latest", MOVIE, 0, 0));
        assertEquals(new Focus(0, 1), Focus.restore(rows.subList(0, 1), "removed", MOVIE, 1, 6));
        assertNull(Focus.restore(List.of(), "removed", MOVIE, 1, 6));
    }
}
