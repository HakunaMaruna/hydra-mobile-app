package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Optional client-side metrics flush for panel dashboard (9.2.2).
 *
 * <p>Disabled by default: sends nothing unless an explicit endpoint is provided.
 * Payload contains only aggregated counters/timings, no message content and no JID.
 */
public final class MetricsReporter {
    private static final String PREFS = "hg_metrics";
    private static final String KEY_INSTALL_ID = "install_id";
    /** Optional ingest token key; value is local-only and must never be logged. */
    private static final String KEY_INGEST_TOKEN = "ingest_token";
    private static final String PROP_INGEST_TOKEN = "hg.metrics.token";
    /** Planned panel endpoint (can be adjusted when server side is deployed). */
    public static final String DEFAULT_ENDPOINT = "https://panel.hydrachat.online/api/admin/metrics/client";

    private MetricsReporter() {}

    /** Build JSON payload from current in-process counters. */
    @NonNull public static JSONObject payload(@NonNull Context ctx) {
        JSONObject root = new JSONObject();
        try {
            root.put("schema", 1);
            root.put("ts", System.currentTimeMillis());
            root.put("install_id", installId(ctx));
            root.put("app", "hydra-android");
            root.put("appVersion", appVersion(ctx));
            root.put("build", appBuild(ctx));
            root.put("device", "android");
            root.put("os", Build.VERSION.RELEASE);
            root.put("metrics", Metrics.snapshotJson());
        } catch (Throwable t) {
            DiagLog.w("METRIC", "payload build failed: " + t);
        }
        return root;
    }

    /** Random installation id (no JID/PII), persisted locally. */
    @NonNull public static synchronized String installId(@Nullable Context ctx) {
        if (ctx == null) return "";
        try {
            android.content.SharedPreferences sp = ctx.getApplicationContext()
                    .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            String id = sp.getString(KEY_INSTALL_ID, null);
            if (id == null || id.isEmpty()) {
                id = UUID.randomUUID().toString();
                sp.edit().putString(KEY_INSTALL_ID, id).apply();
            }
            return id;
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * POST metrics payload to an explicit HTTPS endpoint.
     * No-op when endpoint is empty. Call off the UI thread.
     *
     * @return true when server accepted the payload (2xx)
     */
    public static boolean flush(@NonNull Context ctx, @Nullable String endpointUrl) {
        if (endpointUrl == null || endpointUrl.trim().isEmpty()) return false;
        HttpURLConnection conn = null;
        try {
            byte[] body = payload(ctx).toString().getBytes(StandardCharsets.UTF_8);
            conn = (HttpURLConnection) new URL(endpointUrl.trim()).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            String token = ingestToken(ctx);
            if (token != null && !token.isEmpty()) {
                // Optional server-side ingest auth; token value is intentionally never logged.
                conn.setRequestProperty("X-Metrics-Token", token);
            }
            try (OutputStream out = conn.getOutputStream()) { out.write(body); }
            int code = conn.getResponseCode();
            boolean ok = code >= 200 && code < 300;
            if (ok) {
                DiagLog.i("METRIC", "flush ok endpoint=" + safeEndpoint(endpointUrl) + " code=" + code);
            } else {
                DiagLog.w("METRIC", "flush failed endpoint=" + safeEndpoint(endpointUrl) + " code=" + code);
            }
            return ok;
        } catch (Throwable t) {
            DiagLog.w("METRIC", "flush failed endpoint=" + safeEndpoint(endpointUrl), t);
            return false;
        } finally {
            if (conn != null) try { conn.disconnect(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Reads optional ingest token from local prefs, then system property fallback.
     * Empty/missing token keeps legacy behavior (no auth header).
     */
    @Nullable private static String ingestToken(@Nullable Context ctx) {
        try {
            if (ctx != null) {
                android.content.SharedPreferences sp = ctx.getApplicationContext()
                        .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String token = sp.getString(KEY_INGEST_TOKEN, null);
                if (token != null) {
                    token = token.trim();
                    if (!token.isEmpty()) return token;
                }
            }
        } catch (Throwable ignored) {
            // Best-effort: missing prefs must not break metrics flush.
        }
        try {
            String prop = System.getProperty(PROP_INGEST_TOKEN);
            if (prop != null) {
                prop = prop.trim();
                if (!prop.isEmpty()) return prop;
            }
        } catch (Throwable ignored) {
            // Best-effort: property lookup must not break metrics flush.
        }
        return null;
    }

    private static String appVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable t) { return ""; }
    }

    private static int appBuild(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return (int) pi.getLongVersionCode();
        } catch (Throwable t) { return 0; }
    }

    private static String safeEndpoint(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        return q < 0 ? url : url.substring(0, q) + "?…";
    }
}
