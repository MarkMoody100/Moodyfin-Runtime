package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class GuideTest {
    private static final Catalog.Query CHANNELS = Catalog.Query.root(Catalog.Kind.CHANNELS);
    private static final Catalog.Query GUIDE = new Catalog.Query(Catalog.Kind.GUIDE, "", MOVIE, "News", 0);
    private final List<String> paths = new ArrayList<>();
    private final Instant now = Instant.now();
    private final JSONArray channels = new JSONArray();
    private final JSONArray programs = new JSONArray();
    private JSONObject selected = channel(MOVIE, "News");
    private IOException failure;
    private boolean denied;

    private static JSONObject channel(String id, String name) {
        try {
            return new JSONObject().put("Id", id).put("Name", name).put("Type", "TvChannel");
        } catch (org.json.JSONException invalid) {
            throw new AssertionError(invalid);
        }
    }

    private JSONObject show(String channel, int id, String title, int start, int end) throws Exception {
        return new JSONObject().put("ChannelId", channel).put("Id", "%032x".formatted(id))
                .put("Name", title).put("Type", "Program").put("StartDate", now.plusSeconds(start).toString())
                .put("EndDate", now.plusSeconds(end).toString()).put("PlayAccess", "Full");
    }

    private Catalog.Page read(Catalog.Query query) throws Exception {
        String guide = new JSONObject().put("Items", programs).put("TotalRecordCount", 60).toString();
        String list = new JSONObject().put("Items", channels).put("TotalRecordCount", 42).toString();
        Viewer viewer = Viewer.authenticated((path, token, body) -> {
            assertEquals("synthetic-token", token);
            assertNull(body);
            paths.add(path);
            if (path.equals("Users/Me")) return denied ? ME : ME.replace("\"IsDisabled\"", "\"EnableLiveTvAccess\":true,\"IsDisabled\"");
            if (path.startsWith("LiveTv/Channels/" + MOVIE)) return selected.toString();
            if (path.startsWith("LiveTv/Programs?")) {
                if (failure != null) throw failure;
                return guide;
            }
            assertTrue(path.startsWith("LiveTv/Channels?"));
            return list;
        }, new Server().login);
        return new Catalog(viewer).read(query);
    }

    @Test public void oneBatchOnlyForVisibleChannelsOrdersNowAndNextAndHandlesAGap() throws Exception {
        channels.put(selected).put(channel(OTHER, "Sports")).put(channel(USER, "Restricted").put("PlayAccess", "None"));
        programs.put(show(OTHER, 1, "Game", 2400, 3000)).put(show(MOVIE, 2, "Later", 1500, 2000))
                .put(show(MOVIE, 3, "Bulletin", -120, 300)).put(show(MOVIE, 4, "Weather", 300, 1500))
                .put(show(USER, 5, "Secret", -120, 100)).put(show(OTHER, 6, "Blocked", -120, 100).put("PlayAccess", "None"));
        Catalog.Page page = read(CHANNELS.move(1));
        assertEquals(3, paths.size());
        assertTrue(paths.get(1).contains("startIndex=20"));
        assertTrue(paths.get(2).contains("channelIds=" + MOVIE + "," + OTHER));
        assertTrue(paths.get(2).contains("limit="));
        assertFalse(paths.get(2).contains(USER));
        assertEquals(2, page.entries().size());
        assertTrue(page.more());
        String first = page.entries().get(0).note();
        assertTrue(first.contains("Now: Bulletin"));
        assertTrue(first.contains("Next: Weather"));
        assertFalse(first.contains("Later"));
        assertTrue(page.entries().get(1).note().contains("Next: Game"));
        assertFalse(page.entries().get(1).note().contains("Now: Game"));
        assertFalse(page.toString().contains("Blocked"));
        assertFalse(page.entries().get(0).playable());
    }

    @Test public void guideRevalidatesChannelOnEveryPageAndUsesLocalClock() throws Exception {
        programs.put(show(MOVIE, 1, "Later", 1200, 1800)).put(show(MOVIE, 2, "First", -120, 600))
                .put(show(MOVIE, 2, "Duplicate", -120, 600)).put(show(OTHER, 3, "Foreign", -120, 600))
                .put(show(MOVIE, 4, "Blocked", 600, 700).put("PlayAccess", "None"))
                .put(show(MOVIE, 5, "Bad", 600, 599)).put(show(MOVIE, 6, "Expired", -600, -300))
                .put(show(MOVIE, 7, "Missing", 3000, 5000).put("EndDate", JSONObject.NULL))
                .put(show(MOVIE, 8, "Unexpected", 3000, 5000).put("StartDate", "not a time"))
                .put(show(MOVIE, 9, "https://private.invalid/stream", 700, 800)).put(JSONObject.NULL);
        Catalog.Page page = read(GUIDE.move(1));
        assertEquals(3, paths.size());
        assertTrue(paths.get(1).startsWith("LiveTv/Channels/" + MOVIE));
        assertTrue(paths.get(2).contains("channelIds=" + MOVIE));
        assertTrue(paths.get(2).contains("startIndex=20&limit=20"));
        assertEquals(2, page.entries().size());
        assertTrue(page.more());
        Catalog.Entry first = page.entries().get(0);
        assertEquals("First", first.title());
        assertFalse(first.playable());
        String local = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault()).format(now.minusSeconds(120));
        assertTrue(first.note().contains(local));
        assertFalse(first.note().contains(now.minusSeconds(120).toString()));
        assertEquals("Later", page.entries().get(1).title());
    }

    @Test public void refusesStaleOrRevokedChannelsWithoutQueryingPrograms() throws Exception {
        for (JSONObject unavailable : List.of(channel(OTHER, "Other"), channel(MOVIE, "Gone").put("PlayAccess", "None"),
                channel(MOVIE, "Wrong type").put("Type", "Movie"))) {
            selected = unavailable;
            paths.clear();
            assertTrue(read(GUIDE).entries().isEmpty());
            assertEquals(2, paths.size());
            assertTrue(paths.get(1).startsWith("LiveTv/Channels/"));
        }
        denied = true;
        paths.clear();
        assertTrue(read(GUIDE).entries().isEmpty());
        assertEquals(List.of("Users/Me"), paths);
    }

    @Test public void optionalScheduleOutageRetainsOnlySafeEmbeddedMetadata() throws Exception {
        channels.put(selected.put("CurrentProgram", new JSONObject().put("Name", "News hour")))
                .put(channel(OTHER, "Sports").put("CurrentProgram", new JSONObject().put("Name", "Hidden").put("PlayAccess", "None")))
                .put(channel(USER, "Empty").put("CurrentProgram", JSONObject.NULL));
        for (IOException outage : List.of(new SocketTimeoutException(), new InterruptedIOException("timeout"), new Transport.Status(503))) {
            failure = outage;
            Catalog.Page page = read(CHANNELS);
            assertTrue(page.entries().get(0).note().contains("News hour"));
            assertEquals("Schedule unavailable", page.entries().get(1).note());
            assertEquals("Schedule unavailable", page.entries().get(2).note());
        }
        failure = new Transport.Status(503);
        assertThrows(Transport.Status.class, () -> read(GUIDE));
    }

    @Test public void optionalReadDoesNotHideAccessCancellationOrTlsFailures() throws Exception {
        channels.put(selected);
        for (IOException issue : List.of(new Transport.Status(401), new Transport.Status(403),
                new InterruptedIOException(), new SSLException("tls"))) {
            failure = new IOException(issue);
            assertSame(issue, assertThrows(IOException.class, () -> read(CHANNELS)));
        }
    }
}
