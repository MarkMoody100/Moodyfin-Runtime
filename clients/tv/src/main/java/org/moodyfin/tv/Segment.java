package org.moodyfin.tv;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Item-bound, manual only. The Jellyfin endpoint does not describe alternate versions. */
record Segment(String label, long startMs, long endMs) {
    static List<Segment> fetch(Viewer viewer, Library.Item item) throws IOException {
        try {
            String response = viewer.get("MediaSegments/" + item.id());
            JSONArray rows = new JSONObject(response).getJSONArray("Items");
            if (rows.length() > 64) return Collections.emptyList();
            List<Segment> segments = new ArrayList<>();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null || !matches(item.id(), row.optString("ItemId"))) continue;
                String label = switch (row.optString("Type")) {
                    case "Intro" -> "Skip intro";
                    case "Recap" -> "Skip recap";
                    case "Preview" -> "Skip preview";
                    case "Outro" -> "Skip credits";
                    default -> null;
                };
                long start = millis(row.opt("StartTicks"));
                long end = millis(row.opt("EndTicks"));
                if (label == null || start < 0 || end <= start || (item.durationMs() > 0 && end > item.durationMs())) continue;
                segments.add(new Segment(label, start, end));
            }
            return Collections.unmodifiableList(segments);
        } catch (IOException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            // Optional metadata can time out. Never downgrade revoked access, cancellation or TLS failures.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof Transport.Status status && status.denied()) throw status;
                if (cause instanceof SSLException tls) throw tls;
                if (cause instanceof InterruptedIOException interrupted && !(cause instanceof SocketTimeoutException)
                        && !"timeout".equals(interrupted.getMessage())) throw interrupted;
            }
        } catch (JSONException malformed) {
            // Older servers may not implement this endpoint or response shape.
        }
        return Collections.emptyList();
    }

    static boolean matches(String item, String id) {
        try {
            return item.equals(Viewer.id(id));
        } catch (Transport.Status invalidId) {
            return false;
        }
    }

    private static long millis(Object value) {
        if (!(value instanceof Long || value instanceof Integer)) return -1;
        long ticks = ((Number) value).longValue();
        // Round both boundaries up. A button never appears early or seeks back inside the segment.
        return ticks <= 0 ? ticks : 1 + (ticks - 1) / 10000;
    }
}
