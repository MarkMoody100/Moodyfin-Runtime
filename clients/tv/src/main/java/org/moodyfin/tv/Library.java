package org.moodyfin.tv;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class Library {
    record Item(String id, String title, String type, String overview, int year, long durationMs, long positionMs) {}
    record Row(String id, String name, List<Item> items) {}

    private static final String FILTER = "limit=20&enableUserData=true&enableImages=false&fields=PlayAccess,Overview";
    final Viewer viewer;
    private volatile Companion layout = new Companion();
    private volatile boolean channels;
    Companion layout() { return layout; }
    boolean channels() { return channels; }

    Library(Viewer viewer) { this.viewer = viewer; }

    List<Row> home() throws IOException, JSONException {
        channels = Boolean.TRUE.equals(viewer.verify().opt("EnableLiveTvAccess"));
        // Fetch bounded ordering hints alongside native rows. Never paint first and discover a 403 later.
        FutureTask<Companion> layout = new FutureTask<>(() -> Companion.fetch(viewer));
        new Thread(layout, "tv-layout").start();
        try {
            List<Row> rows = nativeRows();
            Companion resolved = layout.get();
            this.layout = resolved;
            return resolved.arrange(rows);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) throw io;
            throw new IOException(failed.getCause());
        } finally {
            layout.cancel(true);
        }
    }

    private List<Row> nativeRows() throws IOException, JSONException {
        JSONArray resume = new JSONObject(viewer.get("UserItems/Resume?includeItemTypes=Movie,Episode&" + FILTER)).getJSONArray("Items");
        JSONArray latest = new JSONArray(viewer.get("Items/Latest?groupItems=false&includeItemTypes=Movie&" + FILTER));
        List<Row> rows = new ArrayList<>();
        rows.add(row(Companion.CONTINUE, "Continue watching", resume));
        rows.add(row(Companion.LATEST, "Latest Movies", latest));
        rows.removeIf(row -> row.items().isEmpty());
        return rows;
    }

    record Details(Item item, boolean favorite, String metadata) {}

    Details details(String id) throws IOException, JSONException {
        viewer.verify();
        String requested = Viewer.id(id);
        JSONObject dto = new JSONObject(viewer.get("Items/" + requested));
        Item item = parse(dto);
        if (item == null || !requested.equals(item.id())) throw new Transport.Status(403);
        JSONObject state = dto.optJSONObject("UserData");
        return new Details(item, state != null && state.optBoolean("IsFavorite"), Catalog.metadata(dto, item));
    }

    Item detail(String id) throws IOException, JSONException { return details(id).item(); }

    Details favorite(String id, boolean desired) throws IOException, JSONException {
        Details current = details(id);
        if (current.favorite() == desired) return current;
        String target = current.item().id();
        String response = desired ? viewer.post("UserFavoriteItems/" + target, new JSONObject()) : viewer.removeFavorite(target);
        if (!Boolean.valueOf(desired).equals(new JSONObject(response).opt("IsFavorite"))) throw new IOException();
        return details(id);
    }

    private static Row row(String id, String name, JSONArray data) throws IOException, JSONException {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < Math.min(20, data.length()); i++) {
            Item item = parse(data.getJSONObject(i));
            if (item != null) items.add(item);
        }
        return new Row(id, name, items);
    }

    static Item parse(JSONObject value) throws JSONException, IOException {
        String type = value.getString("Type");
        if ((!"Movie".equals(type) && !"Episode".equals(type))
                || !"Full".equals(value.optString("PlayAccess")) || value.optBoolean("IsPlaceHolder")) return null;
        JSONObject userData = value.optJSONObject("UserData");
        long duration = Math.max(0, value.optLong("RunTimeTicks") / 10000);
        long resume = userData == null ? 0 : Math.max(0, userData.optLong("PlaybackPositionTicks") / 10000);
        String title = value.getString("Name");
        if ("Episode".equals(type) && !value.isNull("SeriesName")) {
            title = value.getString("SeriesName") + " · " + title;
        }
        return new Item(Viewer.id(value.getString("Id")), title, type,
                value.isNull("Overview") ? "" : value.optString("Overview"), value.optInt("ProductionYear"),
                duration, duration > 0 && resume >= duration ? 0 : resume);
    }
}
