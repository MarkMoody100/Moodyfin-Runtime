package org.moodyfin.tv;

import static org.junit.Assert.*;
import static org.moodyfin.tv.PlayerPort.Track.*;

import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.TrackGroup;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.text.Cue;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@UnstableApi
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MediaTracksTest {
    private static Tracks.Group group(String id, String mime, String codec, boolean selected) {
        Format format = new Format.Builder().setSampleMimeType(mime).setCodecs(codec).setLanguage(id).build();
        return new Tracks.Group(new TrackGroup(id, format), false,
                new int[]{C.FORMAT_HANDLED}, new boolean[]{selected});
    }

    @Test public void selectsSupportedIndexAndPreservesOtherType() {
        Format audio = new Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).setLanguage("fr").build();
        TrackGroup french = new TrackGroup("fr", audio, audio.buildUpon().setId("second").build());
        Tracks.Group alternative = new Tracks.Group(french, false,
                new int[]{C.FORMAT_UNSUPPORTED_SUBTYPE, C.FORMAT_HANDLED}, new boolean[]{false, false});
        Tracks.Group english = group("en", MimeTypes.AUDIO_AAC, null, true);
        Tracks.Group text = group("es", MimeTypes.APPLICATION_MEDIA3_CUES, MimeTypes.APPLICATION_SUBRIP, true);
        Tracks tracks = new Tracks(List.of(english, alternative, text));
        TrackSelectionParameters initial = TrackSelectionParameters.DEFAULT.buildUpon()
                .setOverrideForType(new TrackSelectionOverride(text.getMediaTrackGroup(), 0)).build();
        MediaTracks options = MediaTracks.read(tracks, AUDIO);
        assertTrue(options.label().startsWith("Audio"));
        TrackSelectionParameters changed = options.next(initial);
        assertEquals(new TrackSelectionOverride(french, 1), changed.overrides.get(french));
        assertTrue(changed.overrides.containsKey(text.getMediaTrackGroup()));
        assertNull(MediaTracks.read(new Tracks(List.of(english)), AUDIO).label());
    }

    @Test public void captionsCycleFromDisabledToEmbeddedTextAndBackToOff() {
        Tracks.Group bitmap = group("en", MimeTypes.APPLICATION_MEDIA3_CUES, MimeTypes.APPLICATION_PGS, false);
        Tracks.Group text = group("fr", MimeTypes.APPLICATION_MEDIA3_CUES, MimeTypes.APPLICATION_TX3G, false);
        TrackSelectionParameters disabled = TrackSelectionParameters.DEFAULT.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build();
        MediaTracks options = MediaTracks.read(new Tracks(List.of(bitmap, text)), CAPTIONS);
        assertEquals("Captions: Off", options.label());
        TrackSelectionParameters on = options.next(disabled);
        assertFalse(on.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT));
        assertEquals(new TrackSelectionOverride(text.getMediaTrackGroup(), 0), on.overrides.get(text.getMediaTrackGroup()));
        Tracks.Group selected = group("fr", MimeTypes.APPLICATION_MEDIA3_CUES, MimeTypes.APPLICATION_TX3G, true);
        TrackSelectionParameters off = MediaTracks.read(new Tracks(List.of(bitmap, selected)), CAPTIONS).next(on);
        assertTrue(off.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT));
        assertTrue(off.overrides.isEmpty());
        assertNull(MediaTracks.read(new Tracks(List.of(bitmap)), CAPTIONS).label());
    }

    @Test public void rendersPlainTextCuesAndClearsEmptyGroups() {
        Cue first = new Cue.Builder().setText("First line").build();
        Cue second = new Cue.Builder().setText("Second line").build();
        assertEquals("First line\nSecond line", MediaTracks.text(new CueGroup(List.of(first, second), 0)));
        assertEquals("", MediaTracks.text(new CueGroup(List.of(), 0)));
    }
}
