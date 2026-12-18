package org.moodyfin.tv;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A narrow TS path: the only destination is the trusted Jellyfin host, never a tuner URL. */
final class LiveTune {
    private LiveTune() {}

    static void verify(Viewer viewer, String channel) throws IOException, JSONException {
        if (!Boolean.TRUE.equals(viewer.verify().opt("EnableLiveTvAccess"))) throw new Transport.Status(403);
        JSONObject row = new JSONObject(viewer.get("LiveTv/Channels/" + Viewer.id(channel)));
        if (!channel.equals(Viewer.id(row.getString("Id"))) || !"TvChannel".equals(row.optString("Type"))
                || !"Full".equals(row.optString("PlayAccess")) || row.optBoolean("IsBlocked")
                || row.optBoolean("IsPlaceHolder")) throw new Transport.Status(403);
    }

    static Playback.Selection open(Viewer viewer, String channel) throws IOException, JSONException {
        verify(viewer, channel);
        JSONObject output = new JSONObject().put("Type", "Video").put("Context", "Streaming")
                .put("Protocol", "http").put("Container", "mkv").put("VideoCodec", "h264")
                .put("AudioCodec", "aac").put("MaxAudioChannels", "2");
        JSONObject profile = new JSONObject().put("Name", "Moodyfin TV").put("MaxStreamingBitrate", 4000000)
                .put("DirectPlayProfiles", new JSONArray()).put("TranscodingProfiles", new JSONArray().put(output))
                .put("CodecProfiles", new JSONArray()).put("SubtitleProfiles", new JSONArray())
                .put("ContainerProfiles", new JSONArray());
        JSONObject request = new JSONObject().put("DeviceProfile", profile).put("StartTimeTicks", 0)
                .put("MaxStreamingBitrate", 4000000).put("MaxAudioChannels", 2).put("SubtitleStreamIndex", -1)
                .put("AutoOpenLiveStream", true).put("EnableDirectPlay", false).put("EnableDirectStream", false)
                .put("EnableTranscoding", true).put("AllowVideoStreamCopy", false).put("AllowAudioStreamCopy", false);
        JSONObject response = new JSONObject(viewer.post("Items/" + channel + "/PlaybackInfo", request));
        JSONArray sources = response.getJSONArray("MediaSources");
        String handle = null;
        boolean transferred = false;
        try {
            for (int i = 0; i < sources.length(); i++) {
                JSONObject source = sources.optJSONObject(i);
                if (source == null || !safe(source.opt("LiveStreamId"))) continue;
                String opened = source.getString("LiveStreamId");
                if (handle != null && !handle.equals(opened)) close(viewer, opened);
                else handle = opened;
            }
            if (handle == null || sources.length() != 1 || !response.isNull("ErrorCode")
                    || !safe(response.opt("PlaySessionId"))) throw new Playback.Unsupported();
            JSONObject source = sources.getJSONObject(0);
            String session = response.getString("PlaySessionId");
            if (!safe(source.opt("Id")) || !"Http".equals(source.optString("Protocol"))
                    || !"ts".equals(source.optString("Container")) || !"http".equals(source.optString("TranscodingSubProtocol"))
                    || !source.optBoolean("IsInfiniteStream") || !source.optBoolean("RequiresClosing")
                    || !source.optBoolean("SupportsTranscoding") || !compatible(source.optJSONArray("MediaStreams"))) {
                throw new Playback.Unsupported();
            }
            String id = source.getString("Id");
            validate(source.getString("TranscodingUrl"), channel, id, session, handle);
            verify(viewer, channel);
            transferred = true;
            return new Playback.Selection(channel, id, session, 0, Collections.emptyList(), null, handle);
        } finally {
            if (!transferred && handle != null) close(viewer, handle);
        }
    }

    private static boolean safe(Object value) {
        return value instanceof String id && id.matches("[A-Za-z0-9_-]{1,512}");
    }

    private static boolean compatible(JSONArray streams) {
        if (streams == null) return false;
        boolean video = false, audio = false;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.optJSONObject(i);
            if (stream == null || stream.optBoolean("IsExternal")) continue;
            if ("Video".equals(stream.opt("Type"))) {
                if (!"h264".equals(stream.opt("Codec")) || stream.optInt("Width") > 1920
                        || stream.optInt("Height") > 1080 || stream.optInt("BitDepth") > 8) return false;
                video = true;
            } else if ("Audio".equals(stream.opt("Type"))) {
                if (!"aac".equals(stream.opt("Codec")) || stream.optInt("Channels") > 2) return false;
                audio = true;
            }
        }
        return video && audio;
    }

    private static void validate(String value, String item, String source, String session, String live) throws Playback.Unsupported {
        int idx = value.indexOf('?');
        if (idx < 0 || value.length() > 8192 || value.contains("#")) throw new Playback.Unsupported();
        String[] path = value.substring(0, idx).split("/", -1);
        if (path.length != 4 || !path[0].isEmpty() || !path[1].equalsIgnoreCase("videos")
                || !Segment.matches(item, path[2]) || !path[3].equals("stream")) throw new Playback.Unsupported();
        Map<String,String> ids = new HashMap<>();
        for (String part : value.substring(idx + 1).split("&")) {
            int eq = part.indexOf('=');
            if (eq < 1) throw new Playback.Unsupported();
            String key = part.substring(0, eq).toLowerCase(Locale.ROOT);
            if (key.equals("mediasourceid") || key.equals("playsessionid") || key.equals("livestreamid")) {
                if (ids.put(key, part.substring(eq + 1)) != null) throw new Playback.Unsupported();
            }
        }
        if (!source.equals(ids.get("mediasourceid")) || !session.equals(ids.get("playsessionid"))
                || !live.equals(ids.get("livestreamid"))) throw new Playback.Unsupported();
    }

    static void close(Viewer viewer, String handle) throws IOException {
        if (!safe(handle)) throw new IOException("Invalid stream handle");
        viewer.post("LiveStreams/Close?liveStreamId=" + handle, new JSONObject());
    }
}
