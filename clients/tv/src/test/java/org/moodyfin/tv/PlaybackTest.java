package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;

import java.util.Collections;
import org.json.JSONObject;
import org.junit.Test;

public class PlaybackTest {
    static final String DIRECT = """
            {"PlaySessionId":"play-1","MediaSources":[
             {"Id":"unsupported","SupportsDirectPlay":false},
             {"Id":"source-1","Protocol":"File","Path":"https://elsewhere.invalid/private",
              "SupportsDirectPlay":true,"Container":"mp4","Bitrate":1000000,"MediaStreams":[
                {"Type":"Video","Codec":"h264","Width":1280,"Height":720,"VideoRange":"SDR"},
                {"Type":"Audio","Codec":"aac","Channels":2}]}]}
            """;

    @Test public void freshlyResolvedDirectStreamUsesBoundIdsAndPosition() throws Exception {
        Server api = new Server();
        api.playback = DIRECT;
        Library library = new Library(viewer(api));
        Playback.Selection selection = Playback.resolve(library, MOVIE, false, (w,h) -> w == 1280 && h == 720);
        assertTrue(api.paths.indexOf("Items/" + MOVIE) < api.paths.indexOf("Items/" + MOVIE + "/PlaybackInfo"));
        assertFalse(api.lastPost.getBoolean("EnableDirectStream"));
        assertFalse(api.lastPost.getBoolean("EnableTranscoding"));
        assertTrue(api.lastPost.getBoolean("EnableDirectPlay"));
        assertEquals(345670000, api.lastPost.getLong("StartTimeTicks"));
        assertEquals("Videos/" + MOVIE + "/stream?static=true&mediaSourceId=source-1&playSessionId=play-1", selection.stream());
        assertEquals(34567, selection.positionMs());
        assertEquals(0, Playback.resolve(library, MOVIE, true, (w,h) -> true).positionMs());
    }

    @Test public void sourceMustBeSupportedAndExplicitlyApproved() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        for (String response : new String[]{DIRECT.replace("true", "false"), DIRECT.replace("h264", "hevc"),
                DIRECT.replace("SDR", "HDR"), DIRECT.replace("aac", "ac3"), DIRECT.replace("source-1", "../a"),
                DIRECT.replace("File", "Http"), DIRECT.replace("1000000", "90000000")}) {
            api.playback = response;
            assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> true));
        }
        api.playback = DIRECT;
        assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> false));
        api.detail = ITEM.replace("Full", "None");
        api.paths.clear();
        assertThrows(Transport.Status.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> true));
        assertFalse(api.paths.contains("Items/" + MOVIE + "/PlaybackInfo"));
    }

    @Test public void optionalSegmentsUseVerifiedItemAndCannotHideRevocation() throws Exception {
        Server api = new Server();
        api.playback = DIRECT;
        Library library = new Library(viewer(api));
        api.deniedPath = "MediaSegments/" + MOVIE;
        api.denial = 404;
        assertEquals("source-1", Playback.resolve(library, MOVIE, true, (w,h) -> true).source());
        assertTrue(api.paths.indexOf(api.deniedPath) > api.paths.indexOf("Items/" + MOVIE));
        for (int code : new int[]{401, 403}) {
            api.denial = code;
            Transport.Status denied = assertThrows(Transport.Status.class,
                    () -> Playback.resolve(library, MOVIE, true, (w,h) -> true));
            assertEquals(code, denied.code);
        }
        api.paths.clear();
        api.detail = ITEM.replace("Full", "None");
        assertThrows(Transport.Status.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> true));
        assertFalse(api.paths.contains(api.deniedPath));
    }

    @Test public void cancellationDuringSegmentReadStopsPlayback() throws Exception {
        Server api = new Server();
        api.playback = DIRECT;
        Viewer account = Viewer.login((path, token, body) -> {
            if (path.equals("MediaSegments/" + MOVIE)) throw new java.io.InterruptedIOException();
            return api.send(path, token, body);
        }, "viewer", "synthetic password");
        assertThrows(java.io.InterruptedIOException.class,
                () -> Playback.resolve(new Library(account), MOVIE, true, (w,h) -> true));
    }

    @Test public void stationaryPauseStillDetectsARevokedSession() throws Exception {
        Server api = new Server();
        Reports reports = new Reports(viewer(api), new Playback.Selection(MOVIE, "source", "session", 0));
        reports.start(0, false, true);
        reports.progress(95000, true, true);
        api.deniedPath = "Users/Me";
        api.denial = 401;
        Transport.Status denial = assertThrows(Transport.Status.class, () -> reports.progress(95000, true, true));
        assertEquals(401, denial.code);
        assertEquals(1, Collections.frequency(api.paths, "Sessions/Playing/Progress"));
    }

    @Test public void progressRepresentsActualPlayerStateAndStopIsTerminal() throws Exception {
        Server api = new Server();
        api.playback = DIRECT;
        Viewer viewer = viewer(api);
        Playback.Selection selection = Playback.resolve(new Library(viewer), MOVIE, true, (w,h) -> true);
        Reports reports = new Reports(viewer, selection);
        reports.progress(10, true, true);
        reports.start(100, false, true);
        reports.start(200, false, true);
        assertEquals(1, Collections.frequency(api.paths, "Sessions/Playing"));
        reports.progress(12345, true, true);
        assertTrue(api.lastPost.getBoolean("IsPaused"));
        assertEquals(123450000L, api.lastPost.getLong("PositionTicks"));
        reports.progress(12345, true, true);
        reports.progress(22345, false, true);
        assertEquals(2, Collections.frequency(api.paths, "Sessions/Playing/Progress"));
        reports.stop(22346, true);
        reports.stop(50000, false);
        reports.progress(50001, false, true);
        assertEquals(1, Collections.frequency(api.paths, "Sessions/Playing/Stopped"));
        JSONObject stop = api.lastPost;
        assertEquals(223460000L, stop.getLong("PositionTicks"));
        assertEquals("play-1", stop.getString("PlaySessionId"));
        assertEquals("source-1", stop.getString("MediaSourceId"));
        assertEquals(MOVIE, stop.getString("ItemId"));
        assertTrue(stop.getBoolean("Failed"));
    }
}
