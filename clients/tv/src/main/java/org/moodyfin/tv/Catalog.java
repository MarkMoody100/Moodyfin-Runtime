package org.moodyfin.tv;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Session-scoped browser. Only item IDs from a current native response can start playback. */
final class Catalog {
    static final int SIZE = 20;
    enum Kind {
        MOVIES("Movies"), SERIES("Series"), SEASONS("Seasons"), EPISODES("Episodes"),
        FAVORITES("Favorites"), NEXT("Next Up"), SEARCH("Search"), CHANNELS("Live TV"), GUIDE("Program guide"),
        SHORT("Under two hours"), PICKS("For you"), COLLECTIONS("Collections"), CONTENTS("Collection"),
        UNWATCHED("Unwatched"), RECENT("Recently added"), PLAYLISTS("Playlists");
        final String label;
        Kind(String label) { this.label = label; }
    }
    record Entry(String id, String title, String type, String note) {
        boolean playable() { return type.equals("Movie") || type.equals("Episode"); }
    }
    record Query(Kind kind, String series, String parent, String term, int page) {
        static Query root(Kind kind) { return new Query(kind, "", "", "", 0); }
        static Query search(String term) {
            String text = term.trim();
            if (text.isEmpty() || text.length() > 256) throw new IllegalArgumentException();
            return new Query(Kind.SEARCH, "", "", text, 0);
        }
        Query move(int distance) { return new Query(kind, series, parent, term, Math.max(0, page + distance)); }
        Query child(Entry item) throws Transport.Status {
            String id = Viewer.id(item.id());
            return switch (item.type()) {
                case "Series" -> new Query(Kind.SEASONS, id, "", item.title(), 0);
                case "Season" -> new Query(Kind.EPISODES, Viewer.id(series), id, item.title(), 0);
                case "BoxSet", "Playlist" -> new Query(Kind.CONTENTS, "", id, item.title(), 0);
                case "TvChannel" -> new Query(Kind.GUIDE, "", id, item.title(), 0);
                default -> throw new IllegalArgumentException();
            };
        }
        String label() { return kind.label + (term.isEmpty() ? "" : "  ·  " + term); }
    }
    record Page(List<Entry> entries, boolean more, String summary) {
        Page(List<Entry> entries, boolean more) { this(entries, more, ""); }
    }
    private final Viewer viewer;
    Catalog(Viewer viewer) { this.viewer = viewer; }

    Page read(Query q) throws IOException, JSONException {
        JSONObject policy = viewer.verify();
        if (q.kind == Kind.SHORT || q.kind == Kind.PICKS) return discovery(q);
        if (q.kind == Kind.CHANNELS || q.kind == Kind.GUIDE) {
            if (!Boolean.TRUE.equals(policy.opt("EnableLiveTvAccess"))) return new Page(new ArrayList<>(), false);
            return Guide.read(viewer, q);
        }
        String route = switch (q.kind) {
            case SEASONS -> "Shows/" + Viewer.id(q.series) + "/Seasons?";
            case EPISODES -> "Shows/" + Viewer.id(q.series) + "/Episodes?seasonId=" + Viewer.id(q.parent) + "&";
            case NEXT -> "Shows/NextUp?";
            default -> items(q);
        };
        int offset = Math.multiplyExact(q.page, SIZE);
        boolean localPage = q.kind == Kind.SEASONS;
        if (!localPage) route += "startIndex=" + offset + "&limit=" + SIZE + "&";
        route += "enableImages=false&enableUserData=true&fields=PlayAccess,Overview";
        JSONObject result = new JSONObject(viewer.get(route));
        JSONArray items = result.getJSONArray("Items");
        int start = localPage ? offset : 0;
        List<Entry> entries = new ArrayList<>();
        for (int i = start; i < Math.min(items.length(), start + SIZE); ++i) {
            Entry entry = project(items.getJSONObject(i), q);
            if (entry != null) entries.add(entry);
        }
        int total = localPage ? items.length() : result.optInt("TotalRecordCount", offset + items.length());
        return new Page(entries, items.length() > start && offset + SIZE < total);
    }

    private static String items(Query q) throws IOException {
        String filter = switch (q.kind) {
            case MOVIES -> "includeItemTypes=Movie";
            case SERIES -> "includeItemTypes=Series";
            case COLLECTIONS -> "includeItemTypes=BoxSet";
            case PLAYLISTS -> "includeItemTypes=Playlist";
            case CONTENTS -> "parentId=" + Viewer.id(q.parent) + "&includeItemTypes=Movie,Episode,Series";
            case FAVORITES -> "isFavorite=true&includeItemTypes=Movie,Series,Episode";
            case UNWATCHED -> "filters=IsUnplayed&includeItemTypes=Movie,Episode";
            case RECENT -> "includeItemTypes=Movie,Episode";
            case SEARCH -> "includeItemTypes=Movie,Series,Episode&searchTerm=" + URLEncoder.encode(q.term, "UTF-8");
            default -> throw new IllegalArgumentException();
        };
        String sort = q.kind == Kind.RECENT ? "DateCreated&sortOrder=Descending" : "SortName&sortOrder=Ascending";
        return "Items?recursive=" + (q.kind != Kind.CONTENTS) + "&" + filter + "&sortBy=" + sort + "&";
    }

    private static Entry project(JSONObject dto, Query q) throws IOException, JSONException {
        String type = dto.optString("Type");
        if ("Series".equals(type) || "BoxSet".equals(type) || "Playlist".equals(type)
                || ("Season".equals(type) && q.kind == Kind.SEASONS)) {
            return new Entry(Viewer.id(dto.getString("Id")), dto.getString("Name"), type,
                    "BoxSet".equals(type) ? "Collection" : type);
        }
        Library.Item item = Library.parse(dto);
        if (item == null) return null;
        return new Entry(item.id(), item.title(), item.type(), metadata(dto, item));
    }

    static String metadata(JSONObject dto, Library.Item item) {
        String note = item.type() + (item.year() > 0 ? "  ·  " + item.year() : "");
        if (item.positionMs() > 0) note += "  ·  Resume " + Screens.time(item.positionMs());
        double rating = dto.optDouble("CommunityRating", -1);
        if (rating >= 0 && rating <= 10) note += "  ·  Community " + rating + "/10";
        if (!dto.isNull("OfficialRating")) note += "  ·  " + dto.optString("OfficialRating");
        return note;
    }

    private Page discovery(Query q) throws IOException, JSONException {
        JSONObject filters = new JSONObject().put("limit", 8);
        if (q.term.isEmpty()) {
            filters.put("mediaType", "movie");
            if (q.kind == Kind.SHORT) filters.put("maxRuntimeMinutes", 120);
            else filters.put("unwatchedOnly", true);
        }
        JSONObject query = new JSONObject().put("query", q.term).put("filters", filters);
        JSONObject response = new JSONObject(viewer.post("Moodyfin/v1/discovery/query", query));
        JSONArray results = response.getJSONArray("results");
        JSONArray rules = response.optJSONArray("refinements");
        StringBuilder summary = new StringBuilder();
        if (rules != null) for (int i = 0; i < Math.min(6, rules.length()); i++) {
            String rule = rules.optString(i);
            if (rule.isEmpty() || rule.length() > 100) continue;
            if (summary.length() > 0) summary.append("  ·  ");
            summary.append(rule);
        }
        List<Entry> entries = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < Math.min(results.length(), 8); i++) {
            JSONObject card = results.getJSONObject(i);
            JSONObject ref = card.getJSONObject("ref");
            if (!"library".equals(ref.optString("kind")) || !"playable".equals(card.getJSONObject("availability").optString("state"))) continue;
            String id = Viewer.id(ref.getString("jellyfinId"));
            if (!seen.add(id)) continue;
            JSONObject dto;
            try {
                dto = new JSONObject(viewer.get("Items/" + id));
            } catch (Transport.Status status) {
                if (status.code == 404) continue;
                throw status;
            }
            Library.Item item = Library.parse(dto);
            if (item != null && id.equals(item.id())) {
                entries.add(new Entry(id, item.title(), item.type(), card.optString("reason", metadata(dto, item))));
            }
        }
        return new Page(entries, false, summary.toString());
    }
}
