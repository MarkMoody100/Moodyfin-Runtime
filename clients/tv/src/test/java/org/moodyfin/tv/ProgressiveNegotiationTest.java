package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;

import java.util.Collections;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ProgressiveNegotiationTest {
    private static final String URL = "/videos/22222222-2222-2222-2222-222222222222/stream.mkv?"
            + "DeviceId=ignored&MediaSourceId=" + MOVIE + "&VideoCodec=h264&AudioCodec=aac&AudioStreamIndex=1"
            + "&VideoBitrate=3808000&AudioBitrate=192000&PlaySessionId=play-1&ApiKey=synthetic-token"
            + "&TranscodingMaxAudioChannels=2&Tag=ignored&h264-videobitdepth=8"
            + "&allowVideoStreamCopy=false&allowAudioStreamCopy=false";

    private static String response(String url) throws Exception {
        JSONObject source = new JSONObject().put("Id", MOVIE).put("Protocol", "File")
                .put("SupportsDirectPlay", false).put("SupportsDirectStream", false)
                .put("SupportsTranscoding", true).put("TranscodingSubProtocol", "http")
                .put("TranscodingContainer", "mkv").put("TranscodingUrl", url)
                .put("MediaStreams", new JSONArray().put(new JSONObject().put("Index", 0).put("Type", "Video"))
                        .put(new JSONObject().put("Index", 1).put("Type", "Audio")));
        return new JSONObject().put("PlaySessionId", "play-1").put("MediaSources", new JSONArray().put(source)).toString();
    }

    @Test public void optInBuildsOnlyTheBoundProgressiveRouteAndRequestsBothEncoders() throws Exception {
        Server api = new Server();
        api.playback = response(URL);
        Playback.Selection result = Playback.resolve(new Library(viewer(api)), MOVIE, true,
                (w,h) -> w == 1920 && h == 1080, 4_000_000);
        assertTrue(result.transcoded());
        assertEquals(0, result.positionMs());
        assertTrue(result.segments().isEmpty());
        assertEquals("Videos/" + MOVIE + "/stream.mkv?static=false&mediaSourceId=" + MOVIE
                + "&playSessionId=play-1&videoCodec=h264&audioCodec=aac&audioStreamIndex=1"
                + "&videoBitRate=3808000&audioBitRate=192000&transcodingMaxAudioChannels=2"
                + "&allowVideoStreamCopy=false&allowAudioStreamCopy=false&maxWidth=1920&maxHeight=1080"
                + "&maxVideoBitDepth=8&subtitleStreamIndex=-1", result.stream());
        assertFalse(result.toString().contains("synthetic-token"));
        JSONObject request = api.lastPost;
        assertFalse(request.getBoolean("EnableDirectPlay"));
        assertFalse(request.getBoolean("EnableDirectStream"));
        assertTrue(request.getBoolean("EnableTranscoding"));
        assertFalse(request.getBoolean("AllowVideoStreamCopy"));
        assertFalse(request.getBoolean("AllowAudioStreamCopy"));
        assertEquals(0, request.getLong("StartTimeTicks"));
        assertEquals(4_000_000, request.getInt("MaxStreamingBitrate"));
        JSONObject profile = request.getJSONObject("DeviceProfile");
        assertEquals(0, profile.getJSONArray("DirectPlayProfiles").length());
        JSONObject transcode = profile.getJSONArray("TranscodingProfiles").getJSONObject(0);
        assertEquals("http", transcode.getString("Protocol"));
        assertEquals("mkv", transcode.getString("Container"));
        assertEquals("h264", transcode.getString("VideoCodec"));
        assertEquals("aac", transcode.getString("AudioCodec"));
    }

    @Test public void rejectsUnboundOrUnapprovedResponseRatherThanFollowingItsUrl() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        for (String bad : new String[]{"https://other.invalid" + URL, "/" + URL, URL + "#x", URL + "&videoCodec=h264",
                URL.replace("play-1", "other"), URL.replace(MOVIE, USER), URL.replace("22222222-", "33333333-"),
                URL.replace("/stream.mkv", "/master.m3u8"), URL.replace("/stream.mkv", "/../stream.mkv"),
                URL.replace("AudioStreamIndex=1", "AudioStreamIndex=0"), URL.replace("3808000", "4000001"),
                URL.replace("3808000", "2147483647"), URL.replace("3808000", "1e2"), URL.replace("aac", "opus"),
                URL.replace("h264", "hevc"), URL.replace("Copy=false", "Copy=true"), URL + "&static=true",
                URL + "&LiveStreamId=untrusted", URL + "&startTimeTicks=1000000", URL + "&%61udioCodec=opus"}) {
            api.playback = response(bad);
            assertThrows(Playback.Unsupported.class,
                    () -> Playback.resolve(library, MOVIE, true, (w,h) -> true, 4_000_000));
        }
    }

    @Test public void failsClosedOnWrongSourceFormatMissingPermissionOrNonzeroResume() throws Exception {
        Server api = new Server();
        Library library = new Library(viewer(api));
        String valid = response(URL);
        for (String bad : new String[]{valid.replace("\"http\"", "\"hls\""), valid.replace("\"mkv\"", "\"ts\""),
                valid.replace("\"SupportsTranscoding\":true", "\"SupportsTranscoding\":false"),
                valid.replace("\"File\"", "\"Http\""), valid.replace("\"File\"", "\"File\",\"IsRemote\":true"),
                valid.replace("\"File\"", "\"File\",\"RequiresOpening\":true"), valid.replace("\"File\"", "\"File\",\"IsInfiniteStream\":true"),
                valid.replace("\"File\"", "\"File\",\"RequiredHttpHeaders\":{\"Cookie\":\"x\"}"),
                new JSONObject(valid).put("ErrorCode", "NotAllowed").toString()}) {
            api.playback = bad;
            assertThrows(Playback.Unsupported.class,
                    () -> Playback.resolve(library, MOVIE, true, (w,h) -> true, 4_000_000));
        }
        api.playback = valid;
        assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, false, (w,h) -> true, 4_000_000));
        assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> false, 4_000_000));
        assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> true, 9_000_000));
        assertThrows(Playback.Unsupported.class, () -> Playback.resolve(library, MOVIE, true, (w,h) -> true));
    }

    @Test public void reportsOnlyActualNonseekableTranscodeAndStopsOnceEvenOnEarlyFailure() throws Exception {
        Server api = new Server();
        Viewer viewer = viewer(api);
        api.playback = response(URL);
        Playback.Selection selection = Playback.resolve(new Library(viewer), MOVIE, true, (w,h) -> true, 4_000_000);
        Reports reports = new Reports(viewer, selection);
        reports.start(0, false, true);
        assertEquals("Transcode", api.lastPost.getString("PlayMethod"));
        assertFalse(api.lastPost.getBoolean("CanSeek"));
        reports.progress(12345, true, true);
        assertEquals("Transcode", api.lastPost.getString("PlayMethod"));
        assertFalse(api.lastPost.getBoolean("CanSeek"));
        assertEquals(123450000, api.lastPost.getLong("PositionTicks"));
        reports.stop(12346, false);
        assertEquals(123460000, api.lastPost.getLong("PositionTicks"));
        assertFalse(api.lastPost.getBoolean("Failed"));
        Reports failed = new Reports(viewer, selection);
        failed.stop(0, false);
        failed.stop(0, true);
        assertEquals(2, Collections.frequency(api.paths, "Sessions/Playing/Stopped"));
        assertEquals("play-1", api.lastPost.getString("PlaySessionId"));
        assertTrue(api.lastPost.getBoolean("Failed"));
        assertFalse(api.lastPost.has("PositionTicks"));
    }
}
