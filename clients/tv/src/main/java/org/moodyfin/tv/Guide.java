package org.moodyfin.tv;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Metadata only. Catalog checks the current account's Live TV permission before each page. */
final class Guide {
    private static final String FIELDS = "&enableImages=false&enableUserData=false&fields=PlayAccess";
    private static final int BATCH_LIMIT = Catalog.SIZE * 4;
    private record Program(String id, String channel, String title, Instant start, Instant end) {}

    static Catalog.Page read(Viewer viewer, Catalog.Query q) throws IOException, JSONException {
        int offset = Math.multiplyExact(q.page(), Catalog.SIZE);
        return switch (q.kind()) {
            case CHANNELS -> channels(viewer, offset);
            case GUIDE -> schedule(viewer, Viewer.id(q.parent()), offset);
            default -> throw new IllegalArgumentException();
        };
    }

    private static Catalog.Page channels(Viewer viewer, int offset) throws IOException, JSONException {
        JSONObject data = new JSONObject(viewer.get("LiveTv/Channels?startIndex=" + offset + "&limit=" + Catalog.SIZE + FIELDS));
        JSONArray rows = data.getJSONArray("Items");
        Map<String, JSONObject> visible = new LinkedHashMap<>();
        for (int i = 0; i < Math.min(rows.length(), Catalog.SIZE); i++) {
            JSONObject row = rows.optJSONObject(i);
            String id = channelId(row);
            if (id != null) visible.putIfAbsent(id, row);
        }
        List<Program> programs = new ArrayList<>();
        if (!visible.isEmpty()) {
            try {
                JSONObject batch = programs(viewer, visible.keySet(), 0, BATCH_LIMIT);
                programs = ordered(batch.getJSONArray("Items"), visible.keySet(), BATCH_LIMIT, Instant.now());
            } catch (IOException failure) {
                requireOptional(failure);
            } catch (JSONException malformed) {
                // The independently scoped channel list may still carry a valid CurrentProgram.
            }
        }
        Instant now = Instant.now();
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
        List<Catalog.Entry> entries = new ArrayList<>();
        for (Map.Entry<String, JSONObject> channel : visible.entrySet()) {
            String id = channel.getKey();
            JSONObject row = channel.getValue();
            String current = embedded(row.optJSONObject("CurrentProgram"), id, now);
            String next = null;
            for (Program program : programs) {
                if (!id.equals(program.channel()) || !program.end().isAfter(now)) continue;
                if (!program.start().isAfter(now)) current = program.title();
                else {
                    next = program.title() + " (" + clock.format(program.start()) + ")";
                    break;
                }
            }
            String note = current == null ? "" : "Now: " + current;
            if (next != null) note += (note.isEmpty() ? "" : "  ·  ") + "Next: " + next;
            entries.add(new Catalog.Entry(id, name(row), "TvChannel", note.isEmpty() ? "Schedule unavailable" : note));
        }
        return new Catalog.Page(entries, more(data, rows, offset));
    }

    private static Catalog.Page schedule(Viewer viewer, String id, int offset) throws IOException, JSONException {
        // The selected channel can disappear or become restricted between the list and any guide page.
        JSONObject channel;
        try {
            channel = new JSONObject(viewer.get("LiveTv/Channels/" + id));
        } catch (Transport.Status status) {
            if (status.code != 404) throw status;
            return new Catalog.Page(Collections.emptyList(), false);
        }
        if (!id.equals(channelId(channel))) return new Catalog.Page(Collections.emptyList(), false);
        Set<String> ids = Collections.singleton(id);
        JSONObject data = programs(viewer, ids, offset, Catalog.SIZE);
        JSONArray rows = data.getJSONArray("Items");
        Instant now = Instant.now();
        ZoneId zone = ZoneId.systemDefault();
        DateTimeFormatter start = DateTimeFormatter.ofPattern("EEE d MMM HH:mm").withZone(zone);
        DateTimeFormatter end = DateTimeFormatter.ofPattern("HH:mm").withZone(zone);
        List<Catalog.Entry> entries = new ArrayList<>();
        for (Program show : ordered(rows, ids, Catalog.SIZE, now)) {
            String note = (show.start().isAfter(now) ? "" : "Now  ·  ") + start.format(show.start()) + " - " + end.format(show.end());
            entries.add(new Catalog.Entry(show.id(), show.title(), "Program", note));
        }
        return new Catalog.Page(entries, more(data, rows, offset));
    }

    private static JSONObject programs(Viewer viewer, Set<String> ids, int offset, int limit) throws IOException, JSONException {
        String route = "LiveTv/Programs?channelIds=" + String.join(",", ids)
                + "&hasAired=false&sortBy=StartDate&sortOrder=Ascending&startIndex=" + offset + "&limit=" + limit + FIELDS;
        return new JSONObject(viewer.get(route));
    }

    private static List<Program> ordered(JSONArray rows, Set<String> channels, int limit, Instant now) {
        List<Program> programs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < Math.min(rows.length(), limit); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (!visible(row) || !"Program".equals(row.opt("Type"))) continue;
            String channel = id(row, "ChannelId");
            String program = id(row, "Id");
            if (channel == null || !channels.contains(channel) || program == null) continue;
            try {
                Instant start = Instant.parse(row.optString("StartDate"));
                Instant end = Instant.parse(row.optString("EndDate"));
                if (end.isAfter(start) && end.isAfter(now) && seen.add(program)) {
                    programs.add(new Program(program, channel, name(row), start, end));
                }
            } catch (DateTimeParseException malformed) {
                // One unusable listing is not a reason to discard the rest of the page.
            }
        }
        programs.sort(Comparator.comparing(Program::start));
        return programs;
    }

    private static String embedded(JSONObject program, String channel, Instant now) {
        if (!visible(program) || (program.has("ChannelId") && !channel.equals(id(program, "ChannelId")))
                || (program.has("Type") && !"Program".equals(program.opt("Type")))) return null;
        if (!program.has("StartDate") && !program.has("EndDate")) return name(program);
        try {
            return !Instant.parse(program.optString("StartDate")).isAfter(now)
                    && Instant.parse(program.optString("EndDate")).isAfter(now) ? name(program) : null;
        } catch (DateTimeParseException malformed) {
            return null;
        }
    }

    private static String channelId(JSONObject row) {
        return visible(row) && "TvChannel".equals(row.opt("Type")) ? id(row, "Id") : null;
    }

    private static String id(JSONObject row, String key) {
        try {
            return row.opt(key) instanceof String value ? Viewer.id(value) : null;
        } catch (Transport.Status malformed) {
            return null;
        }
    }

    private static boolean visible(JSONObject row) {
        return row != null && (!row.has("PlayAccess") || "Full".equals(row.opt("PlayAccess")))
                && !row.optBoolean("IsPlaceHolder") && !row.optBoolean("IsBlocked") && name(row) != null;
    }

    private static String name(JSONObject row) {
        if (!(row.opt("Name") instanceof String text) || text.length() > 256 || text.contains("://")) return null;
        String clean = text.trim().replaceAll("\\s+", " ");
        return clean.isEmpty() ? null : clean;
    }

    private static boolean more(JSONObject data, JSONArray rows, int offset) {
        return rows.length() != 0 && (long) offset + Catalog.SIZE < data.optLong("TotalRecordCount", 0);
    }

    private static void requireOptional(IOException failure) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw failure;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof Transport.Status status && status.denied()) throw status;
            if (cause instanceof SSLException tls) throw tls;
            if (cause instanceof InterruptedIOException interrupted && !(cause instanceof SocketTimeoutException)
                    && !"timeout".equals(interrupted.getMessage())) throw interrupted;
        }
    }
}
