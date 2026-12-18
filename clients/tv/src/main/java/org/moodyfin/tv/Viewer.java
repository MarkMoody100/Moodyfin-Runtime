package org.moodyfin.tv;

import java.io.IOException;
import java.util.Locale;
import org.json.JSONException;
import org.json.JSONObject;

final class Viewer {
    private final String id;
    private final Api api;
    final String token;
    final String serverId;

    private Viewer(Api api, String id, String token, String serverId) {
        this.serverId = serverId;
        this.api = api;
        this.id = id;
        this.token = token;
    }

    static String id(String value) throws Transport.Status {
        if (!value.matches("(?i)([0-9a-f]{32}|[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12})")) {
            throw new Transport.Status(403);
        }
        return value.replace("-", "").toLowerCase(Locale.ROOT);
    }

    static Viewer login(Api api, String name, String password) throws IOException, JSONException {
        JSONObject body = new JSONObject().put("Username", name).put("Pw", password);
        return authenticated(api, api.send("Users/AuthenticateByName", null, body));
    }

    static Viewer authenticated(Api api, String response) throws IOException, JSONException {
        JSONObject result = new JSONObject(response);
        String token = result.getString("AccessToken");
        if (!token.matches("[a-zA-Z0-9._~-]{1,2048}")) throw new Transport.Status(401);
        try {
            return new Viewer(api, id(result.getJSONObject("User").getString("Id")), token,
                    result.isNull("ServerId") ? "" : result.getString("ServerId"));
        } catch (JSONException | Transport.Status e) {
            revoke(api, token);
            throw e;
        }
    }

    JSONObject verify() throws IOException, JSONException {
        JSONObject me = new JSONObject(get("Users/Me"));
        JSONObject policy = me.optJSONObject("Policy");
        if (!id.equals(id(me.optString("Id"))) || policy == null
                || !Boolean.FALSE.equals(policy.opt("IsDisabled"))
                || !Boolean.TRUE.equals(policy.opt("EnableMediaPlayback"))) {
            throw new Transport.Status(403);
        }
        return policy;
    }

    String get(String path) throws IOException { return api.send(path, token, null); }
    String post(String path, JSONObject body) throws IOException { return api.send(path, token, body); }
    String removeFavorite(String item) throws IOException { return api.removeFavorite(id(item), token); }
    String saveFirst(String revision, String key, String first) throws IOException, JSONException {
        verify();
        JSONObject body = new JSONObject().put("scope", "user").put("values", new JSONObject().put("homeFirst", first));
        return api.preferences(token, revision, key, body);
    }
    void logout() { revoke(api, token); }

    private static void revoke(Api api, String token) {
        try {
            api.send("Sessions/Logout", token, new JSONObject());
        } catch (IOException ignored) {
            // Local sign-out never depends on the remote server being reachable.
        }
    }
}
