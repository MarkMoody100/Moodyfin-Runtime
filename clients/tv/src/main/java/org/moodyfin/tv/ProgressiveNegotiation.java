package org.moodyfin.tv;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Only an explicit restart can request this single, non-seekable output profile. */
final class ProgressiveNegotiation {
    static final int BITRATE = 4_000_000;

    record Encoding(int audioIndex, int videoRate, int audioRate) {
        String stream(String item, String source, String session) {
            return "Videos/" + item + "/stream.mkv?static=false&mediaSourceId=" + source + "&playSessionId=" + session
                    + "&videoCodec=h264&audioCodec=aac&audioStreamIndex=" + audioIndex
                    + "&videoBitRate=" + videoRate + "&audioBitRate=" + audioRate + "&transcodingMaxAudioChannels=2"
                    + "&allowVideoStreamCopy=false&allowAudioStreamCopy=false&maxWidth=1920&maxHeight=1080"
                    + "&maxVideoBitDepth=8&subtitleStreamIndex=-1";
        }
    }

    static Playback.Selection resolve(Viewer viewer, String item) throws IOException, JSONException {
        JSONObject output = new JSONObject().put("Type", "Video").put("Context", "Streaming")
                .put("Protocol", "http").put("Container", "mkv").put("VideoCodec", "h264")
                .put("AudioCodec", "aac").put("MaxAudioChannels", "2");
        JSONObject profile = new JSONObject().put("Name", "Moodyfin TV").put("MaxStreamingBitrate", BITRATE)
                .put("DirectPlayProfiles", new JSONArray()).put("TranscodingProfiles", new JSONArray().put(output))
                .put("CodecProfiles", new JSONArray()).put("SubtitleProfiles", new JSONArray())
                .put("ContainerProfiles", new JSONArray());
        JSONObject request = new JSONObject().put("DeviceProfile", profile).put("StartTimeTicks", 0)
                .put("MaxStreamingBitrate", BITRATE).put("MaxAudioChannels", 2).put("SubtitleStreamIndex", -1)
                .put("AutoOpenLiveStream", false).put("EnableDirectPlay", false).put("EnableDirectStream", false)
                .put("EnableTranscoding", true).put("AllowVideoStreamCopy", false).put("AllowAudioStreamCopy", false);
        JSONObject response = new JSONObject(viewer.post("Items/" + item + "/PlaybackInfo", request));
        JSONArray sources = response.optJSONArray("MediaSources");
        if (!response.isNull("ErrorCode") || sources == null || sources.length() == 0
                || !(response.opt("PlaySessionId") instanceof String session) || !session.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new Playback.Unsupported();
        }
        // No automatic version changes. Use only the first source chosen by Jellyfin.
        JSONObject source = sources.optJSONObject(0);
        if (source == null || !(source.opt("Id") instanceof String id) || !id.matches("[A-Za-z0-9_-]{1,128}")
                || !"File".equals(source.opt("Protocol")) || !Boolean.TRUE.equals(source.opt("SupportsTranscoding"))
                || !Boolean.FALSE.equals(source.opt("SupportsDirectPlay")) || !Boolean.FALSE.equals(source.opt("SupportsDirectStream"))
                || !"http".equals(source.opt("TranscodingSubProtocol")) || !"mkv".equals(source.opt("TranscodingContainer"))
                || !source.isNull("LiveStreamId") || !source.isNull("OpenToken")
                || !(source.opt("TranscodingUrl") instanceof String url)) throw new Playback.Unsupported();
        for (String key : new String[]{"IsRemote", "IsInfiniteStream", "RequiresOpening", "RequiresClosing", "RequiresLooping"}) {
            if (source.has(key) && !Boolean.FALSE.equals(source.opt(key))) throw new Playback.Unsupported();
        }
        if (!source.isNull("RequiredHttpHeaders") && (source.optJSONObject("RequiredHttpHeaders") == null
                || source.optJSONObject("RequiredHttpHeaders").length() != 0)) throw new Playback.Unsupported();
        Encoding encoding = validate(url, item, id, session, source.optJSONArray("MediaStreams"));
        return new Playback.Selection(item, id, session, 0, Collections.emptyList(), encoding);
    }

    // A returned URL may contain a credential. Never load it, log it or attach it to exceptions.
    private static Encoding validate(String url, String item, String source, String session, JSONArray streams)
            throws Playback.Unsupported {
        int query = url.indexOf('?');
        if (query < 1 || url.length() > 8192 || url.indexOf('#') != -1 || url.indexOf('?', query + 1) != -1) {
            throw new Playback.Unsupported();
        }
        String[] path = url.substring(0, query).split("/", -1);
        if (path.length != 4 || !path[0].isEmpty() || !"videos".equalsIgnoreCase(path[1])
                || !Segment.matches(item, path[2]) || !"stream.mkv".equals(path[3])) throw new Playback.Unsupported();
        Map<String, String> fields = new HashMap<>();
        for (String pair : url.substring(query + 1).split("&", -1)) {
            int eq = pair.indexOf('=');
            if (eq < 1) throw new Playback.Unsupported();
            String key = pair.substring(0, eq).toLowerCase(Locale.ROOT);
            switch (key) {
                case "deviceid", "apikey", "tag", "audiosamplerate", "maxframerate", "requireavc",
                        "enableaudiovbrencoding", "h264-level", "h264-videobitdepth", "h264-profile",
                        "h264-audiochannels", "aac-profile", "transcodereasons" -> { /* Never forwarded. */ }
                case "mediasourceid", "playsessionid", "videocodec", "audiocodec", "audiostreamindex",
                        "videobitrate", "audiobitrate", "transcodingmaxaudiochannels", "allowvideostreamcopy",
                        "allowaudiostreamcopy" -> {
                    if (fields.put(key, pair.substring(eq + 1)) != null) throw new Playback.Unsupported();
                }
                default -> throw new Playback.Unsupported();
            }
        }
        String sourceId = fields.get("mediasourceid");
        if (sourceId == null || !(source.equals(sourceId) || Segment.matches(source, sourceId))
                || !session.equals(fields.get("playsessionid")) || !"h264".equals(fields.get("videocodec"))
                || !"aac".equals(fields.get("audiocodec")) || !"2".equals(fields.get("transcodingmaxaudiochannels"))
                || !"false".equals(fields.get("allowvideostreamcopy")) || !"false".equals(fields.get("allowaudiostreamcopy"))) {
            throw new Playback.Unsupported();
        }
        int video = number(fields.get("videobitrate"));
        int audio = number(fields.get("audiobitrate"));
        int index = number(fields.get("audiostreamindex"));
        if (video <= 0 || audio <= 0 || video + audio > BITRATE || streams == null) throw new Playback.Unsupported();
        boolean audioFound = false;
        boolean videoFound = false;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.optJSONObject(i);
            if (stream == null || stream.optBoolean("IsExternal")) continue;
            if ("Video".equals(stream.opt("Type"))) videoFound = true;
            if ("Audio".equals(stream.opt("Type")) && Integer.valueOf(index).equals(stream.opt("Index"))) audioFound = true;
        }
        if (!audioFound || !videoFound) throw new Playback.Unsupported();
        return new Encoding(index, video, audio);
    }

    private static int number(String value) throws Playback.Unsupported {
        if (value == null || !value.matches("[0-9]{1,7}")) throw new Playback.Unsupported();
        return Integer.parseInt(value);
    }
}
