package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class LiveTuneTest {
    private final List<String> paths = new ArrayList<>();
    private boolean allowed = true;
    private boolean failStop;
    private String format = "ts";
    private String bound = MOVIE;

    private Viewer account() throws Exception {
        return Viewer.authenticated((path, token, body) -> {
            paths.add(path);
            if (path.equals("Users/Me")) return allowed ? ME.replace("\"IsDisabled\"", "\"EnableLiveTvAccess\":true,\"IsDisabled\"") : ME;
            if (path.equals("LiveTv/Channels/" + MOVIE)) return ITEM.replace("Movie", "TvChannel");
            if (path.endsWith("/PlaybackInfo")) {
                assertTrue(body.optBoolean("AutoOpenLiveStream"));
                return "{\"PlaySessionId\":\"session\",\"MediaSources\":[{\"Id\":\"source\",\"LiveStreamId\":\"live\",\"RequiresClosing\":true,\"IsInfiniteStream\":true,\"Container\":\""+format+"\",\"Protocol\":\"Http\",\"SupportsTranscoding\":true,\"TranscodingSubProtocol\":\"http\",\"MediaStreams\":[{\"Type\":\"Video\",\"Codec\":\"h264\"},{\"Type\":\"Audio\",\"Codec\":\"aac\"}],\"TranscodingUrl\":\"/videos/"+bound+"/stream?LiveStreamId=live&MediaSourceId=source&PlaySessionId=session&ApiKey=private\"}]}";
            }
            if (path.equals("Sessions/Playing/Stopped") && failStop) throw new IOException();
            if (path.equals("Sessions/Playing")) {
                assertEquals("live", body.optString("LiveStreamId"));
                assertFalse(body.optBoolean("CanSeek"));
            }
            return "";
        }, new Server().login);
    }

    @Test public void denialNeverOpensSource() throws Exception {
        Viewer v = account();
        allowed = false;
        assertThrows(Transport.Status.class, () -> LiveTune.open(v, MOVIE));
        assertEquals(List.of("Users/Me"), paths);
    }

    @Test public void opensOnlyBoundSourceAndClosesOnStopFailure() throws Exception {
        Viewer v = account();
        Playback.Selection selection = LiveTune.open(v, MOVIE);
        assertTrue(selection.live());
        assertFalse(selection.stream().contains("private"));
        assertTrue(selection.stream().startsWith("Videos/" + MOVIE + "/stream?"));
        Reports reports = new Reports(v, selection);
        reports.start(0,false,true);
        failStop = true;
        assertThrows(IOException.class, () -> reports.stop(100,true));
        reports.stop(100,true);
        assertEquals(1, Collections.frequency(paths,"LiveStreams/Close?liveStreamId=live"));
    }

    @Test public void badNegotiationReleasesHandleInsteadOfPlaying() throws Exception {
        Viewer v = account();
        format = "hls";
        assertThrows(Playback.Unsupported.class, () -> LiveTune.open(v, MOVIE));
        format = "ts";
        bound = OTHER;
        assertThrows(Playback.Unsupported.class, () -> LiveTune.open(v, MOVIE));
        assertEquals(2, Collections.frequency(paths,"LiveStreams/Close?liveStreamId=live"));
    }

    @Test public void abandonedStreamClosesEvenWithoutReady() throws Exception {
        Viewer v = account();
        Reports reports = new Reports(v, LiveTune.open(v, MOVIE));
        reports.stop(0,true);
        assertEquals(1, Collections.frequency(paths,"LiveStreams/Close?liveStreamId=live"));
        assertFalse(paths.contains("Sessions/Playing"));
    }
}
