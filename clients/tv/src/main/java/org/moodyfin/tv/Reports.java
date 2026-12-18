package org.moodyfin.tv;

import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;

/** Called on the same serial worker as subsequent Jellyfin reads and logout. */
final class Reports {
    private final Viewer viewer;
    private final Playback.Selection selection;
    private boolean started;
    private boolean stopped;
    private long last = -1;
    private boolean paused;

    Reports(Viewer viewer, Playback.Selection selection) {
        this.viewer = viewer;
        this.selection = selection;
    }

    void start(long position, boolean paused, boolean seekable) throws IOException, JSONException {
        if (started || stopped) return;
        started = true;
        report("", position, paused, seekable);
    }

    void progress(long position, boolean paused, boolean seekable) throws IOException, JSONException {
        if (!started || stopped) return;
        if (last == position && this.paused == paused) {
            // Keep the paused-session heartbeat without writing duplicate watch progress.
            if (paused) viewer.verify();
            return;
        }
        report("/Progress", position, paused, seekable);
    }

    private void report(String endpoint, long position, boolean paused, boolean seekable) throws IOException, JSONException {
        viewer.post("Sessions/Playing" + endpoint, snapshot(position).put("IsPaused", paused)
                .put("CanSeek", seekable && !selection.transcoded() && !selection.live())
                .put("PlayMethod", selection.live() ? "DirectStream" : selection.transcoded() ? "Transcode" : "DirectPlay"));
        last = position;
        this.paused = paused;
    }

    void stop(long position, boolean failed) throws IOException, JSONException {
        if (stopped) return;
        stopped = true;
        try {
            if (!started && !selection.transcoded()) return;
            // An encoder can start before the first playable frame. Never invent a position on early failure.
            JSONObject body = started ? snapshot(position) : identifiers();
            viewer.post("Sessions/Playing/Stopped", body.put("Failed", failed || !started));
        } finally {
            if (selection.live()) LiveTune.close(viewer, selection.liveId());
        }
    }

    private JSONObject identifiers() throws JSONException {
        JSONObject body = new JSONObject().put("ItemId", selection.item()).put("MediaSourceId", selection.source())
                .put("PlaySessionId", selection.session());
        if (selection.live()) body.put("LiveStreamId", selection.liveId());
        return body;
    }

    private JSONObject snapshot(long position) throws JSONException {
        return identifiers().put("PositionTicks", Math.max(0, position) * 10000L);
    }
}
