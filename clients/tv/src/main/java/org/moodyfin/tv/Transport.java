package org.moodyfin.tv;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.json.JSONObject;

/** One origin and one ephemeral device identity per sign-in. No persisted cookies or cache. */
final class Transport implements Api {
    static final class Status extends IOException {
        final int code;
        Status(int code) { this.code = code; }
        boolean denied() { return code == 401 || code == 403; }
    }

    private final String base;
    private final String device = UUID.randomUUID().toString();
    final OkHttpClient media = new OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(6, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build();
    private final java.util.Set<Call> activeReads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    void closeAccount() {
        closed = true;
        cancelRead();
    }

    Transport(String server) {
        URI uri = URI.create(server.trim());
        String path = uri.getRawPath();
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")
                || !path.matches("(?:/[A-Za-z0-9._~-]+)*/?") || path.matches(".*/\\.{1,2}(/.*)?")) {
            throw new IllegalArgumentException();
        }
        base = uri.toASCIIString().replaceFirst("/$", "") + "/";
    }

    String url(String path) {
        String route = path.split("\\?", 2)[0];
        if (!route.matches("[A-Za-z0-9][A-Za-z0-9_./-]*") || route.contains("..")
                || !path.substring(route.length()).matches("(?:\\?(?:[A-Za-z0-9_.,~&=+*-]|%[0-9a-fA-F]{2})*)?")) {
            throw new IllegalArgumentException();
        }
        return base + path;
    }

    String authorization(String token) {
        String header = "MediaBrowser Client=\"Moodyfin\", Device=\"Android TV\", DeviceId=\""
                + device + "\", Version=\"0.1.0\"";
        return token == null ? header : header + ", Token=\"" + token + "\"";
    }

    void cancelRead() {
        for (Call call : activeReads) call.cancel();
    }

    @Override public String send(String path, String token, JSONObject body) throws IOException {
        Request.Builder request = new Request.Builder().url(url(path))
                .header("Authorization", authorization(token)).header("Accept", "application/json")
                .header("Cache-Control", "no-store");
        if (body != null) request.post(RequestBody.create(body.toString(), MediaType.get("application/json")));
        // Drain an in-flight tuner open even after Back so the owner can release its handle.
        return execute(path, request, body == null || (path.endsWith("/PlaybackInfo") && !body.optBoolean("AutoOpenLiveStream"))
                || path.endsWith("/discovery/query"));
    }

    @Override public String removeFavorite(String id, String token) throws IOException {
        String path = "UserFavoriteItems/" + Viewer.id(id);
        return execute(path, new Request.Builder().url(url(path)).header("Authorization", authorization(token)).delete(), false);
    }

    @Override public String preferences(String token, String revision, String key, JSONObject body) throws IOException {
        if (!revision.matches("[A-Za-z0-9_-]{1,128}")) throw new IOException();
        String path = "Moodyfin/v1/preferences";
        return execute(path, new Request.Builder().url(url(path)).header("Authorization", authorization(token))
                .header("If-Match", "\"" + revision + "\"").header("Idempotency-Key", key)
                .patch(RequestBody.create(body.toString(), MediaType.get("application/json"))), false);
    }

    private String execute(String path, Request.Builder request, boolean cancellable) throws IOException {
        Call call = media.newCall(request.build());
        int seconds = path.startsWith("Moodyfin/") || path.startsWith("MediaSegments/") ? 1
                : path.startsWith("Sessions/") ? 3 : 10;
        call.timeout().timeout(seconds, TimeUnit.SECONDS);
        // Login responses must be drained so a late token can be revoked; stop and logout are ordered writes.
        if (cancellable) activeReads.add(call);
        boolean cleanup = path.startsWith("Sessions/") || path.startsWith("LiveStreams/Close?");
        if (!cleanup && (closed || Thread.currentThread().isInterrupted())) {
            activeReads.remove(call);
            throw new java.io.InterruptedIOException();
        }
        try (Response response = call.execute()) {
            if (!response.isSuccessful()) throw new Status(response.code());
            ResponseBody result = response.body();
            if (result == null || response.code() == 204) return "";
            InputStream in = result.byteStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) != -1; ) {
                if (bytes.size() + n > 2 * 1024 * 1024) throw new IOException();
                bytes.write(buffer, 0, n);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            activeReads.remove(call);
        }
    }
}
