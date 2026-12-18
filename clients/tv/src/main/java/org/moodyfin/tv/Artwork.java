package org.moodyfin.tv;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import okhttp3.Call;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/** One screen, one viewer. No shared bitmap cache, cookies, redirect following or disk writes. */
final class Artwork {
    private final Transport transport;
    private final Viewer viewer;
    private final Runnable denied;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService posters = Executors.newFixedThreadPool(2);
    private final ExecutorService backdrop = Executors.newSingleThreadExecutor();
    private final Map<ImageView, Call> pending = new IdentityHashMap<>();
    private boolean closed;

    Artwork(Transport transport, Viewer viewer, Runnable denied) {
        this.transport = transport;
        this.viewer = viewer;
        this.denied = denied;
    }

    static Request request(Transport transport, Viewer viewer, String id, boolean hero) throws Transport.Status {
        String image = hero ? "Backdrop/0?maxWidth=1280&maxHeight=720" : "Primary/0?maxWidth=256&maxHeight=384";
        String route = "Items/" + Viewer.id(id) + "/Images/" + image + "&format=Jpg&quality=83";
        return new Request.Builder().url(transport.url(route))
                .header("Authorization", transport.authorization(viewer.token))
                .header("Cache-Control", "no-store").header("Accept", "image/jpeg").build();
    }

    void bind(ImageView target, String id, boolean hero) {
        if (closed || transport == null || viewer == null) return;
        Call old = pending.remove(target);
        if (old != null) old.cancel();
        target.setImageDrawable(null);
        try {
            Call call = transport.media.newCall(request(transport, viewer, id, hero));
            call.timeout().timeout(5, TimeUnit.SECONDS);
            pending.put(target, call);
            (hero ? backdrop : posters).execute(() -> load(target, call, hero));
        } catch (Transport.Status invalidId) {
            // No network request for unknown or malformed identity.
        }
    }

    private void load(ImageView target, Call call, boolean hero) {
        if (call.isCanceled()) return;
        try (Response response = call.execute()) {
            if (response.code() == 401 || response.code() == 403) {
                revoke();
                return;
            }
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null || body.contentLength() > limit(hero)
                    || body.contentType() == null || !"image".equals(body.contentType().type())) return;
            Bitmap image = decode(body.byteStream(), hero);
            if (image == null || call.isCanceled()) return;
            main.post(() -> {
                if (!closed && pending.get(target) == call && target.isAttachedToWindow()) {
                    target.setImageBitmap(image);
                }
            });
        } catch (SSLException tls) {
            revoke();
        } catch (IOException unavailable) {
            // Missing art, cancellation and ordinary outages keep the legible text fallback.
        }
    }

    private void revoke() {
        main.post(() -> { if (!closed) denied.run(); });
    }

    private static int limit(boolean hero) { return hero ? 2 * 1024 * 1024 : 512 * 1024; }

    static Bitmap decode(InputStream in, boolean hero) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = in.read(buffer)) != -1; ) {
            if (bytes.size() + n > limit(hero)) throw new IOException("Image exceeds byte limit");
            bytes.write(buffer, 0, n);
        }
        byte[] encoded = bytes.toByteArray();
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
        int width = options.outWidth;
        int height = options.outHeight;
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192 || (long) width * height > 24_000_000) return null;
        options.inSampleSize = 1;
        while (width > (hero ? 1280 : 256) || height > (hero ? 720 : 384)) {
            options.inSampleSize *= 2;
            width = (width + 1) / 2;
            height = (height + 1) / 2;
        }
        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        return BitmapFactory.decodeByteArray(encoded, 0, encoded.length, options);
    }

    void close() {
        closed = true;
        pending.forEach((target, call) -> {
            call.cancel();
            target.setImageDrawable(null);
        });
        pending.clear();
        main.removeCallbacksAndMessages(null);
        posters.shutdownNow();
        backdrop.shutdownNow();
    }
}
