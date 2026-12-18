package org.moodyfin.tv;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Playback {
    private static final int LIMIT = 20_000_000;
    static final class Unsupported extends IOException {}
    interface Decoder { boolean supports(int width, int height); }

    record Selection(String item, String source, String session, long positionMs, List<Segment> segments,
                     ProgressiveNegotiation.Encoding encoding, String liveId) {
        Selection(String item, String source, String session, long positionMs, List<Segment> segments,
                  ProgressiveNegotiation.Encoding encoding) {
            this(item, source, session, positionMs, segments, encoding, null);
        }
        boolean live() { return liveId != null; }
        Selection(String item, String source, String session, long positionMs) {
            this(item, source, session, positionMs, Collections.emptyList());
        }

        Selection(String item, String source, String session, long positionMs, List<Segment> segments) {
            this(item, source, session, positionMs, segments, null);
        }

        boolean transcoded() { return encoding != null; }

        Segment segmentAt(long position, long duration) {
            Segment active = null;
            for (Segment segment : segments) {
                if (position < segment.startMs() || position >= segment.endMs() || segment.endMs() > duration) continue;
                if (active != null) return null;
                active = segment;
            }
            return active;
        }

        String stream() {
            if (live()) return "Videos/" + item + "/stream?static=false&mediaSourceId=" + source
                    + "&playSessionId=" + session + "&liveStreamId=" + liveId;
            if (transcoded()) return encoding.stream(item, source, session);
            return "Videos/" + item + "/stream?static=true&mediaSourceId=" + source + "&playSessionId=" + session;
        }
    }

    static Selection resolve(Library library, String id, boolean restart, Decoder device)
            throws IOException, JSONException {
        return resolve(library, id, restart, device, 0);
    }

    static Selection resolve(Library library, String id, boolean restart, Decoder device, int bitrate)
            throws IOException, JSONException {
        Library.Item item = library.detail(id);
        if (bitrate != 0) {
            if (bitrate != ProgressiveNegotiation.BITRATE || (!restart && item.positionMs() > 0)
                    || !device.supports(1920, 1080)) throw new Unsupported();
            return ProgressiveNegotiation.resolve(library.viewer, item.id());
        }
        // Overlap the optional, short-deadline read with negotiation, after the item's permission check.
        FutureTask<List<Segment>> segments = new FutureTask<>(() -> Segment.fetch(library.viewer, item));
        new Thread(segments, "tv-segments").start();
        try {
            Selection selection = negotiate(library, item, restart ? 0 : item.positionMs(), device);
            List<Segment> windows = segments.get();
            if (!Segment.matches(item.id(), selection.source()) || windows.isEmpty()) return selection;
            return new Selection(item.id(), selection.source(), selection.session(), selection.positionMs(), windows);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) throw io;
            throw new IOException(failure.getCause());
        } finally {
            segments.cancel(true);
        }
    }

    private static Selection negotiate(Library library, Library.Item item, long start, Decoder device)
            throws IOException, JSONException {
        JSONObject direct = new JSONObject().put("Type", "Video").put("Container", "mp4,mkv")
                .put("VideoCodec", "h264").put("AudioCodec", "aac");
        JSONObject profile = new JSONObject().put("Name", "Moodyfin TV")
                .put("MaxStreamingBitrate", LIMIT).put("MaxStaticBitrate", LIMIT)
                .put("DirectPlayProfiles", new JSONArray().put(direct))
                .put("TranscodingProfiles", new JSONArray()).put("CodecProfiles", new JSONArray())
                .put("SubtitleProfiles", new JSONArray()).put("ContainerProfiles", new JSONArray());
        JSONObject request = new JSONObject().put("DeviceProfile", profile).put("StartTimeTicks", start * 10000)
                .put("MaxStreamingBitrate", LIMIT).put("MaxAudioChannels", 2).put("SubtitleStreamIndex", -1)
                .put("AutoOpenLiveStream", false).put("EnableDirectPlay", true)
                .put("EnableDirectStream", false).put("EnableTranscoding", false);
        JSONObject result = new JSONObject(library.viewer.post("Items/" + item.id() + "/PlaybackInfo", request));
        String play = result.optString("PlaySessionId", "");
        JSONArray sources = result.optJSONArray("MediaSources");
        if (!result.isNull("ErrorCode") || !safe(play) || sources == null) throw new Unsupported();
        for (int i = 0; i < sources.length(); i++) {
            JSONObject source = sources.getJSONObject(i);
            String sourceId = source.optString("Id", "");
            if (safe(sourceId) && compatible(source, device)) {
                return new Selection(item.id(), sourceId, play, start);
            }
        }
        throw new Unsupported();
    }

    private static boolean safe(String value) { return value.matches("[A-Za-z0-9_-]{1,128}"); }

    private static boolean compatible(JSONObject source, Decoder device) throws JSONException {
        if (!Boolean.TRUE.equals(source.opt("SupportsDirectPlay")) || !"File".equals(source.optString("Protocol"))
                || source.optBoolean("IsRemote") || source.optBoolean("IsInfiniteStream")
                || source.optBoolean("RequiresOpening") || source.optBoolean("RequiresClosing")
                || !("mp4".equals(source.optString("Container")) || "mkv".equals(source.optString("Container")))
                || source.optLong("Bitrate") <= 0 || source.optLong("Bitrate") > LIMIT) return false;
        JSONArray streams = source.optJSONArray("MediaStreams");
        if (streams == null) return false;
        JSONObject video = null;
        boolean audio = false;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.getJSONObject(i);
            if (stream.optBoolean("IsExternal")) continue;
            if ("Video".equals(stream.optString("Type"))) {
                if (video != null || !"h264".equals(stream.optString("Codec"))
                        || !"SDR".equals(stream.optString("VideoRange")) || stream.optInt("BitDepth", 8) > 8) return false;
                video = stream;
            } else if ("Audio".equals(stream.optString("Type"))) {
                int channels = stream.optInt("Channels");
                if (channels < 1 || channels > 2 || !"aac".equals(stream.optString("Codec"))) return false;
                audio = true;
            }
        }
        if (video == null || !audio) return false;
        int width = video.optInt("Width");
        int height = video.optInt("Height");
        return width > 0 && width <= 1920 && height > 0 && height <= 1080 && device.supports(width, height);
    }
}
