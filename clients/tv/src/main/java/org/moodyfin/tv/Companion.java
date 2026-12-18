package org.moodyfin.tv;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Declarative order hints only. No plugin-provided title, art, route or action reaches the UI. */
final class Companion {
    static final String CONTINUE = "jellyfin.continue";
    static final String LATEST = "jellyfin.latest";
    private static final String ROOT = "Moodyfin/v1/";

    private final Map<String, Integer> orders = new HashMap<>();
    private final Map<String, JSONArray> pages = new HashMap<>();
    boolean discovery;
    String revision;
    String first;

    private static boolean ready(JSONObject boot, String id) {
        JSONArray capabilities = boot.optJSONArray("capabilities");
        if (capabilities == null) return false;
        for (int i = 0; i < Math.min(100, capabilities.length()); i++) {
            JSONObject capability = capabilities.optJSONObject(i);
            if (capability != null && id.equals(capability.optString("id"))
                    && "ready".equals(capability.optString("status"))) return true;
        }
        return false;
    }

    static Companion fetch(Viewer viewer) throws IOException {
        Companion layout = new Companion();
        try {
            JSONObject boot = new JSONObject(viewer.get(ROOT + "bootstrap"));
            if (viewer.serverId.isEmpty() || !viewer.serverId.equals(boot.getString("serverId"))
                    || !"1.0".equals(boot.getString("contractMin"))
                    || !boot.getString("contractMax").matches("1\\.[0-9]+")) return layout;
            JSONArray descriptors = boot.getJSONArray("rows");
            if (descriptors.length() > 100) return layout;
            for (int i = 0; i < descriptors.length(); i++) {
                JSONObject descriptor = descriptors.optJSONObject(i);
                if (descriptor == null || !"jellyfin".equals(descriptor.optString("source"))) continue;
                String id = descriptor.optString("rowId");
                String kind = descriptor.optString("kind");
                int size = descriptor.optInt("pageSize");
                if (size < 1 || size > 100) continue;
                if ((CONTINUE.equals(id) && "continueWatching".equals(kind))
                        || (LATEST.equals(id) && "horizontalCards".equals(kind))) {
                    layout.orders.put(id, descriptor.getInt("order"));
                }
            }
            String revision = boot.getJSONObject("preferences").getString("revision");
            for (String id : layout.orders.keySet()) {
                JSONObject page = new JSONObject(viewer.get(ROOT + "rows/" + id));
                if (!id.equals(page.getString("rowId")) || !revision.equals(page.getString("revision"))) {
                    return new Companion();
                }
                layout.pages.put(id, page.getJSONArray("items"));
            }
            layout.discovery = ready(boot, "jellyfin.discovery");
            if (ready(boot, "viewer.preferences")) {
                JSONObject preferences = new JSONObject(viewer.get(ROOT + "preferences"));
                layout.first = preferences.getJSONObject("values").getString("homeFirst");
                if (layout.orders.containsKey(layout.first)) layout.orders.put(layout.first, Integer.MIN_VALUE);
                JSONArray editable = preferences.getJSONArray("editableKeys");
                for (int i = 0; i < editable.length(); i++) {
                    if ("homeFirst".equals(editable.optString(i))) layout.revision = preferences.getString("revision");
                }
            }
            return layout;
        } catch (IOException failure) {
            if (Thread.currentThread().isInterrupted()) throw failure;
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof Transport.Status status && status.denied()) throw status;
                if (cause instanceof javax.net.ssl.SSLException tls) throw tls;
                // OkHttp 4.12 uses InterruptedIOException("timeout") for its whole-call deadline.
                if (cause instanceof java.io.InterruptedIOException interrupted
                        && !(cause instanceof java.net.SocketTimeoutException)
                        && !"timeout".equals(interrupted.getMessage())) throw interrupted;
            }
            // Optional ordering unavailable. Keep only the independently authorized native rows.
        } catch (JSONException malformed) {
            // Unknown contract or malformed page: discard the complete ordering snapshot.
        }
        return new Companion();
    }

    List<Library.Row> arrange(List<Library.Row> nativeRows) {
        List<Library.Row> result = new ArrayList<>();
        for (Library.Row row : nativeRows) {
            JSONArray cards = pages.get(row.id());
            result.add(cards == null ? row : ordered(row, cards));
        }
        result.sort(Comparator.comparingInt(row -> orders.getOrDefault(row.id(), Integer.MAX_VALUE)));
        return result;
    }

    private static Library.Row ordered(Library.Row row, JSONArray cards) {
        Map<String, Library.Item> remaining = new LinkedHashMap<>();
        for (Library.Item item : row.items()) remaining.put(item.id(), item);
        List<Library.Item> items = new ArrayList<>();
        for (int i = 0; i < Math.min(cards.length(), 100); i++) {
            JSONObject card = cards.optJSONObject(i);
            JSONObject ref = card == null ? null : card.optJSONObject("ref");
            if (ref == null || !"library".equals(ref.optString("kind"))) continue;
            try {
                Library.Item match = remaining.remove(Viewer.id(ref.optString("jellyfinId")));
                if (match != null) items.add(match);
            } catch (Transport.Status invalidId) {
                // Untrusted reference, never a server authorization response.
            }
        }
        items.addAll(remaining.values());
        return new Library.Row(row.id(), row.name(), items);
    }
}
