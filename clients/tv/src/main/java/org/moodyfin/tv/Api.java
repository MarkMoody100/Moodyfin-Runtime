package org.moodyfin.tv;

import java.io.IOException;
import org.json.JSONObject;

/** Relative API paths only. Null body means GET. */
interface Api {
    String send(String path, String token, JSONObject body) throws IOException;
    default String removeFavorite(String itemId, String token) throws IOException {
        throw new IOException("Favorite updates unavailable");
    }
    default String preferences(String token, String revision, String key, JSONObject body) throws IOException {
        throw new IOException("Preferences unavailable");
    }
}
