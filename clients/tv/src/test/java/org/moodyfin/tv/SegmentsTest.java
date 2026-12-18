package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.LibraryTest.*;
import static org.moodyfin.tv.PlaybackTest.DIRECT;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import javax.net.ssl.SSLException;
import org.junit.Test;

public class SegmentsTest {
    private static final String INTRO = """
            {"Id":"%s","ItemId":"%s","Type":"Intro","StartTicks":10000001,"EndTicks":123456789}
            """.formatted(OTHER, MOVIE);

    private Playback.Selection play(String segments, String source, IOException failure) throws Exception {
        Server api = new Server();
        api.playback = DIRECT.replace("source-1", source);
        Viewer viewer = Viewer.login((path, token, body) -> {
            if (!path.equals("MediaSegments/" + MOVIE)) return api.send(path, token, body);
            assertNull(body);
            assertEquals("synthetic-token", token);
            if (failure != null) throw failure;
            return "{\"Items\":[" + segments + "]}";
        }, "viewer", "synthetic password");
        return Playback.resolve(new Library(viewer), MOVIE, true, (w,h) -> true);
    }

    @Test public void validWindowUsesPreciseTicksAndActualTimeline() throws Exception {
        Playback.Selection selection = play(INTRO, MOVIE, null);
        assertNull(selection.segmentAt(1000, 40000));
        assertNull(selection.segmentAt(1001, 0));
        assertNull(selection.segmentAt(1001, 12345));
        assertEquals("Skip intro", selection.segmentAt(1001, 40000).label());
        assertEquals(12346, selection.segmentAt(12345, 40000).endMs());
        assertNull(selection.segmentAt(12346, 40000));
        assertNull(play(INTRO, OTHER, null).segmentAt(1001, 40000));
        assertEquals("Skip credits", play(INTRO.replace("Intro", "Outro"), MOVIE, null)
                .segmentAt(1001, 40000).label());
    }

    @Test public void ambiguousOrUntrustedMetadataOffersNoSkip() throws Exception {
        for (String bad : new String[]{INTRO.replace(MOVIE, USER), INTRO.replace("Intro", "Unknown"),
                INTRO.replace("10000001", "-1"), INTRO.replace("10000001", "0.2"),
                INTRO.replace("10000001", "\"1\""), INTRO.replace("123456789", "10000001"),
                INTRO.replace("123456789", "9223372036854775808"), INTRO + "," + INTRO,
                String.join(",", Collections.nCopies(65, INTRO)), "{}", "null", "not-json["}) {
            assertNull(play(bad, MOVIE, null).segmentAt(2000, 40000));
        }
    }

    @Test public void optionalReadFailuresDoNotBlockDirectPlayOrMaskTlsAndAccessFailures() throws Exception {
        for (IOException unavailable : new IOException[]{new SocketTimeoutException(),
                new InterruptedIOException("timeout"), new Transport.Status(503), new IOException()}) {
            assertNull(play(null, MOVIE, unavailable).segmentAt(2000, 40000));
        }
        assertThrows(SSLException.class, () -> play(null, MOVIE, new SSLException("untrusted")));
        assertThrows(Transport.Status.class,
                () -> play(null, MOVIE, new IOException(new Transport.Status(403))));
    }
}
