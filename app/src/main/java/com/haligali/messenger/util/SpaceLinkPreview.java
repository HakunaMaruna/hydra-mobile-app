package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.graphics.Bitmap;

import org.json.JSONObject;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared-space link previews for chat messages.
 *
 * <p>Public spaces resolve through the public API and render like an ordinary
 * OpenGraph link card. Private spaces use a deliberately unreadable, blurred
 * card with a lock; their names, descriptions and photos are never shown as
 * plain preview text.
 */
public final class SpaceLinkPreview {
    private SpaceLinkPreview() {}

    public interface Callback {
        void onPreview(JSONObject preview);
    }

    private static final class Cached {
        final JSONObject value;
        final long at;
        Cached(JSONObject value, long at) {
            this.value = value;
            this.at = at;
        }
    }

    private static final ConcurrentHashMap<String, Cached> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Bitmap> BLUR_CACHE = new ConcurrentHashMap<>();

    private static String cacheKey(String slug, String token) {
        return slug + "|" + (token == null ? "" : token);
    }

    /** Last resolved metadata if still fresh, or null. */
    @Nullable public static JSONObject cached(@NonNull String slug, @NonNull String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return null;
        Cached c = CACHE.get(cacheKey(canonical, token));
        if (c == null) return null;
        long ttl = c.value == null ? 15_000L : 60_000L;
        if (System.currentTimeMillis() - c.at > ttl) return null;
        return c.value;
    }

    /** Load public/private space metadata on a worker thread; callback is off the UI thread. */
    public static void load(@Nullable Context ctx, @NonNull String slug, @NonNull String token, @Nullable Callback cb) {
        final String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty() || ctx == null) {
            if (cb != null) cb.onPreview(null);
            return;
        }
        final String key = cacheKey(canonical, token);
        final Context app = ctx.getApplicationContext();
        Cached entry = CACHE.get(key);
        if (entry != null) {
            long ttl = entry.value == null ? 15_000L : 60_000L;
            if (System.currentTimeMillis() - entry.at <= ttl) {
                if (cb != null) cb.onPreview(entry.value);
                return;
            }
        }
        CoroutineHelper.background(() -> {
            Result<JSONObject> result = SpaceCloudSync.previewResult(app, canonical, token);
            if (result.isFailure() && result.getError() != null) {
                DiagLog.w("SPACE", "preview failed slug=" + canonical
                        + " code=" + result.getError().getCode());
            }
            JSONObject value = result.getData();
            if (CACHE.size() >= 96) CACHE.clear();
            CACHE.put(key, new Cached(value, System.currentTimeMillis()));
            CoroutineHelper.main(() -> {
                if (cb != null) cb.onPreview(value);
            });
        });
    }

    /** Public endpoint serving the space photo; private links require their invite token. */
    @NonNull public static String photoUrl(@NonNull String slug, @Nullable String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return "";
        String url = "https://panel.hydrachat.online/api/public/spaces/"
                + encodeUtf8(canonical) + "/photo";
        if (token != null && !token.isEmpty()) {
            url += "?t=" + encodeUtf8(token);
        }
        return url;
    }

    /** URL-encode as UTF-8 on every Android version (the Charset overload needs API 33). */
    private static String encodeUtf8(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    /** Downscale/upscale blur suitable for a private space preview backdrop. */
    @Nullable public static Bitmap blurCached(@Nullable String key, @Nullable Bitmap src) {
        if (src == null) return null;
        if (key != null) {
            Bitmap cached = BLUR_CACHE.get(key);
            if (cached != null && !cached.isRecycled()) return cached;
        }
        Bitmap out = blur(src);
        if (out != null && key != null) {
            if (BLUR_CACHE.size() > 40) BLUR_CACHE.clear();
            BLUR_CACHE.put(key, out);
        }
        return out;
    }

    private static Bitmap blur(Bitmap src) {
        try {
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) return null;
            int smallW = 18;
            int smallH = Math.max(8, Math.round(smallW * (h / (float) w)));
            Bitmap small = Bitmap.createScaledBitmap(src, smallW, smallH, true);
            int outW = 640;
            int outH = Math.max(1, Math.round(outW * (h / (float) w)));
            Bitmap out = Bitmap.createScaledBitmap(small, outW, outH, true);
            if (small != src) small.recycle();
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
