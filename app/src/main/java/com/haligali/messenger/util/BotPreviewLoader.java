package com.haligali.messenger.util;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;

/** Loads bot metadata (description, commands, tags) from the public API and caches it. */
public final class BotPreviewLoader {
    private BotPreviewLoader() {}

    private static final ConcurrentHashMap<String, JSONObject> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> CACHE_TTL = new ConcurrentHashMap<>();

    /** TTL for bot metadata cache: 24 hours. */
    private static final long TTL_MS = 24L * 60 * 60 * 1000L;

    /** Async callback for bot metadata. */
    public interface Callback {
        void onBotMetadata(JSONObject metadata);
    }

    /** Load bot metadata from /api/public/bots/<name>. */
    public static void load(Context ctx, String botName, Callback cb) {
        if (botName == null || botName.isEmpty() || ctx == null) {
            if (cb != null) cb.onBotMetadata(null);
            return;
        }
        String canonical = botName.trim().toLowerCase();
        Long ttl = CACHE_TTL.get(canonical);
        if (ttl != null && System.currentTimeMillis() - ttl < TTL_MS) {
            JSONObject cached = CACHE.get(canonical);
            if (cached != null) {
                if (cb != null) cb.onBotMetadata(cached);
                return;
            }
        }
        new Thread(() -> {
            JSONObject value = null;
            try {
                String url = "https://panel.hydrachat.online/api/public/bots/" + URLEncoder.encode(canonical, StandardCharsets.UTF_8);
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(15000);
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 200) {
                    StringBuilder body = new StringBuilder();
                    try (BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = reader.readLine()) != null) {
                            body.append(line);
                        }
                    }
                    JSONObject root = new JSONObject(body.toString());
                    JSONObject bot = root.optJSONObject("bot");
                    value = bot;
                }
            } catch (Throwable t) {
                Log.w("BOT_PREVIEW", "Failed to load bot metadata for " + canonical + ": " + t);
            }
            if (value != null) {
                CACHE.put(canonical, value);
                CACHE_TTL.put(canonical, System.currentTimeMillis());
            }
            if (cb != null) cb.onBotMetadata(value);
        }, "bot-preview-loader").start();
    }
}
