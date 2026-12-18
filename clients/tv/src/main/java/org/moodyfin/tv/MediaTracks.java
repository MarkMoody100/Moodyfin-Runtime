package org.moodyfin.tv;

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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** A snapshot of playable tracks, using Media3 group identity and index, not server stream numbers. */
@UnstableApi
final class MediaTracks {
    private record Choice(TrackGroup group, int index, String language) {}
    private final List<Choice> choices = new ArrayList<>();
    private final boolean captions;
    private int selected = -1;

    private MediaTracks(boolean captions) { this.captions = captions; }

    static MediaTracks read(Tracks tracks, PlayerPort.Track type) {
        MediaTracks result = new MediaTracks(type == PlayerPort.Track.CAPTIONS);
        int trackType = result.captions ? C.TRACK_TYPE_TEXT : C.TRACK_TYPE_AUDIO;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != trackType) continue;
            for (int i = 0; i < group.length; i++) {
                Format format = group.getTrackFormat(i);
                if (!group.isTrackSupported(i) || (result.captions && !plainText(format))) continue;
                if (group.isTrackSelected(i)) result.selected = result.choices.size();
                String language = format.language == null ? "" : Locale.forLanguageTag(format.language).getDisplayLanguage();
                result.choices.add(new Choice(group.getMediaTrackGroup(), i, language));
            }
        }
        return result;
    }

    private static boolean plainText(Format format) {
        // Extractors that convert subtitles to Media3 cues retain the original MIME in codecs.
        String mime = MimeTypes.APPLICATION_MEDIA3_CUES.equals(format.sampleMimeType) ? format.codecs : format.sampleMimeType;
        if (mime == null) return false;
        return switch (mime) {
            case MimeTypes.APPLICATION_SUBRIP, MimeTypes.TEXT_VTT, MimeTypes.APPLICATION_MP4VTT,
                    MimeTypes.APPLICATION_TX3G, MimeTypes.TEXT_SSA, MimeTypes.APPLICATION_CEA608,
                    MimeTypes.APPLICATION_CEA708, MimeTypes.APPLICATION_MP4CEA608 -> true;
            default -> false;
        };
    }

    String label() {
        if (choices.isEmpty() || (!captions && choices.size() == 1 && selected == 0)) return null;
        String prefix = captions ? "Captions: " : "Audio: ";
        if (selected < 0) return prefix + "Off";
        String language = choices.get(selected).language();
        return prefix + (selected + 1) + "/" + choices.size() + (language.isEmpty() ? "" : " · " + language);
    }

    TrackSelectionParameters next(TrackSelectionParameters current) {
        if (choices.isEmpty()) return current;
        int type = captions ? C.TRACK_TYPE_TEXT : C.TRACK_TYPE_AUDIO;
        if (captions && selected == choices.size() - 1) {
            return current.buildUpon().clearOverridesOfType(type).setTrackTypeDisabled(type, true).build();
        }
        Choice next = choices.get((selected + 1) % choices.size());
        return current.buildUpon().setTrackTypeDisabled(type, false)
                .setOverrideForType(new TrackSelectionOverride(next.group(), next.index())).build();
    }

    static String text(CueGroup group) {
        StringBuilder text = new StringBuilder();
        for (Cue cue : group.cues) {
            if (cue.text == null || cue.text.length() == 0) continue;
            if (text.length() > 0) text.append('\n');
            text.append(cue.text, 0, Math.min(cue.text.length(), 1024 - text.length()));
            if (text.length() >= 1024) break;
        }
        return text.toString();
    }
}
