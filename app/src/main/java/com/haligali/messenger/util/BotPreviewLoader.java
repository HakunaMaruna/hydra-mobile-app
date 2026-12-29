package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.util.Log;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.ProtocolException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/** Loads bot metadata (description, commands, tags) from the public API and caches it per-user. */
public final class BotPreviewLoader {
    private BotPreviewLoader() {}

    private static final String TAG = "BOT_PREVIEW";

    private static final ConcurrentHashMap<String, JSONObject> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> CACHE_TTL = new ConcurrentHashMap<>();

    /** TTL for bot metadata cache: 24 hours. */
    private static final long TTL_MS = 24L * 60 * 60 * 1000L;

    /** Client-side rate limit: one request per bot per 10 seconds. */
    private static final long MIN_INTERVAL_MS = 10L * 1000L;

    private static final ConcurrentHashMap<String, Long> LAST_REQUEST = new ConcurrentHashMap<>();
    private static final java.util.concurrent.atomic.AtomicLong RATE_LIMIT_HITS = new java.util.concurrent.atomic.AtomicLong();

    // Test hooks: production values stay fixed, tests override them to point at
    // a local HTTP server and to shorten timeouts.
    static String baseUrl = "https://panel.hydrachat.online/api/public/bots/";
    static int connectTimeoutMs = 5000;
    static int readTimeoutMs = 15000;
    static int maxBodyBytes = 1_048_576;

    /** Async callback for bot metadata. */
    public interface Callback {
        void onBotMetadata(JSONObject metadata);
    }

    /** Load bot metadata from /api/public/bots/<name>. Cache key is user-bot pair. */
    public static void load(@Nullable Context ctx, @Nullable String userId, @Nullable String botName, @Nullable Callback cb) {
        if (botName == null || botName.isEmpty() || ctx == null) {
            if (cb != null) cb.onBotMetadata(null);
            return;
        }
        String canonical = botName.trim().toLowerCase();
        String key = cacheKey(userId, canonical);

        // Check cache (fail-closed: missing or expired -> load fresh)
        Long ttl = CACHE_TTL.get(key);
        if (ttl != null && isCacheFresh(ttl, System.currentTimeMillis())) {
            JSONObject cached = CACHE.get(key);
            if (cached != null) {
                if (cb != null) cb.onBotMetadata(cached);
                return;
            }
        }

        // Client-side rate limiting
        Long last = LAST_REQUEST.get(key);
        if (last != null && isThrottled(last, System.currentTimeMillis())) {
            long hits = RATE_LIMIT_HITS.incrementAndGet();
            DiagLog.w("RATE_LIMIT", "bot preview throttled endpoint=/api/public/bots/" + canonical
                    + " user=" + (userId == null ? "anon" : userId)
                    + " totalHits=" + hits);
            if (cb != null) cb.onBotMetadata(null);
            return;
        }
        LAST_REQUEST.put(key, System.currentTimeMillis());

        CoroutineHelper.background(() -> {
            Result<JSONObject> fetched = fetchNow(canonical);
            JSONObject value = fetched.getData();
            if (value != null) {
                CACHE.put(key, value);
                CACHE_TTL.put(key, System.currentTimeMillis());
            } else if (fetched.getError() != null) {
                Log.w(TAG, "bot preview failed for " + canonical
                        + " code=" + fetched.getError().getCode()
                        + " msg=" + fetched.getError().getMessage());
            }
            final JSONObject result = value;
            CoroutineHelper.main(() -> {
                if (cb != null) cb.onBotMetadata(result);
            });
        });
    }

    /**
     * Synchronous fetch returning a result type (remediation 2.3.1):
     * failures are categorized via {@link AppException} instead of null.
     */
    /** URL-encode as UTF-8 on every Android version (the Charset overload needs API 33). */
    private static String encodeUtf8(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return s == null ? "" : s;
        }
    }

    static Result<JSONObject> fetchNow(String canonical) {
        HttpURLConnection conn = null;
        try {
            String url = baseUrl + encodeUtf8(canonical);
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "HydraBotPreview/1.0");

            int code = conn.getResponseCode();
            if (!isSuccessResponse(code)) {
                return Result.failure(httpFailure(code));
            }
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line);
                    if (!isWithinBodyLimit(body.length())) { // 1 MB hard limit
                        return Result.failure(new AppException(
                                AppException.Code.PARSE, "bot preview body too large"));
                    }
                }
            }
            JsonObject root = ApiJson.parseObjectStrict(body.toString(), "bot");
            JsonElement botEl = root.get("bot");
            if (botEl == null || botEl.isJsonNull() || !botEl.isJsonObject()) {
                return Result.failure(new AppException(
                        AppException.Code.PARSE, "missing bot object"));
            }
            JsonObject bot = ApiJson.validateBot(botEl.getAsJsonObject());
            return Result.success(new JSONObject(bot.toString()));
        } catch (AppException e) {
            return Result.failure(e);
        } catch (java.net.SocketTimeoutException e) {
            return Result.failure(new AppException(AppException.Code.TIMEOUT, "bot preview timeout", e));
        } catch (java.net.MalformedURLException e) {
            // The base URL is a compile-time constant, so this can only
            // mean the build itself is broken.
            Log.e(TAG, "bad base url for bot " + canonical + ": " + e);
            return Result.failure(new AppException(AppException.Code.UNKNOWN, "bad base url", e));
        } catch (ProtocolException e) {
            // Request line rejected: same class of build/config bug.
            Log.e(TAG, "protocol error for bot " + canonical + ": " + e);
            return Result.failure(new AppException(AppException.Code.NETWORK, "protocol error", e));
        } catch (IOException e) {
            // Offline, timeout, DNS, TLS or a truncated body. A bot preview
            // is decoration: the caller gets null and the message renders
            // without it, so this stays a warning.
            Log.w(TAG, "network error for bot " + canonical + ": " + e);
            return Result.failure(new AppException(AppException.Code.NETWORK, "network error", e));
        } catch (org.json.JSONException e) {
            // The endpoint answered 200 with something that is not the
            // documented JSON — a server bug, not a client failure.
            Log.w(TAG, "bad json for bot " + canonical + ": " + e);
            return Result.failure(new AppException(AppException.Code.PARSE, "bad json", e));
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (RuntimeException ignored) {
                    // disconnect() has no checked failure mode and no
                    // recovery: the socket is dropped by the runtime.
                }
            }
        }
    }

    /** Map a non-200 HTTP status to a categorized error. */
    static AppException httpFailure(int code) {
        if (code == 404) return new AppException(AppException.Code.NOT_FOUND, "bot not found");
        if (code == 401) return new AppException(AppException.Code.AUTH, "auth required");
        if (code == 403) return new AppException(AppException.Code.FORBIDDEN, "forbidden");
        return new AppException(AppException.Code.SERVER, "HTTP " + code);
    }

    // ---- pure helpers (unit-tested on the JVM, no Android runtime needed) ----

    /** Cache/rate-limit key: one entry per (user, bot) pair. */
    static String cacheKey(String userId, String botName) {
        String user = (userId == null || userId.isEmpty()) ? "anon" : userId;
        String bot = botName == null ? "" : botName.trim().toLowerCase();
        return user + ":" + bot;
    }

    /** True while a cached entry is younger than the 24 h TTL. */
    static boolean isCacheFresh(long cachedAt, long now) {
        return now - cachedAt < TTL_MS;
    }

    /** True while a second request for the same bot is still rate-limited (10 s). */
    static boolean isThrottled(long lastRequestAt, long now) {
        return now - lastRequestAt < MIN_INTERVAL_MS;
    }

    /** Only HTTP 200 carries usable bot metadata (404 and errors are a miss). */
    static boolean isSuccessResponse(int code) {
        return code == 200;
    }

    /** Stops reading a response body past the 1 MB hard limit. */
    static boolean isWithinBodyLimit(int length) {
        return length <= maxBodyBytes;
    }

    /** Clear cache for a user (e.g. on logout). */
    public static void clearCache(@Nullable String userId) {
        if (userId == null) return;
        String prefix = userId + ":";
        CACHE.keySet().removeIf(k -> k.startsWith(prefix));
        CACHE_TTL.keySet().removeIf(k -> k.startsWith(prefix));
        LAST_REQUEST.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /** Clear cached bot previews for every user on logout/account switch. */
    public static void clearAll() {
        CACHE.clear();
        CACHE_TTL.clear();
        LAST_REQUEST.clear();
    }
}
