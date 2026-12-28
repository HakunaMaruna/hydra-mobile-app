package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Cache of global server roles (currently only "moderator") for the visible
 * moderator tag in UI. Source of truth is the admin panel roles file, exposed
 * read-only at /api/public/roles; the last fetched set is kept in prefs so
 * tags still render offline.
 */
public final class RoleStore {
    private static final String PREFS = "hg_roles";
    private static final String KEY = "moderators";
    private static final String FETCHED = "fetched_at";
    private static final String URL = "https://panel.hydrachat.online/api/public/roles";
    private static final long REFRESH_MS = 5 * 60 * 1000L;

    private static volatile Set<String> cached;

    private RoleStore() {}

    /** Forget the cached role list (prefs are cleared separately on logout). */
    public static synchronized void reset() {
        cached = null;
    }

    private static synchronized Set<String> load(Context ctx) {
        if (cached != null) return cached;
        Set<String> out = new HashSet<>();
        try {
            SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            Set<String> stored = sp.getStringSet(KEY, null);
            if (stored != null) {
                for (String j : stored) out.add(j.toLowerCase(Locale.ROOT));
            }
        } catch (Throwable ignored) {}
        cached = out;
        return cached;
    }

    public static boolean isModerator(@Nullable Context ctx, @Nullable String jid) {
        if (ctx == null || jid == null || jid.isEmpty()) return false;
        String bare = jid.trim().toLowerCase(Locale.ROOT);
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        return load(ctx).contains(bare);
    }

    public static void refreshAsync(@Nullable Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        try {
            SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            long last = sp.getLong(FETCHED, 0L);
            boolean primed = cached != null;
            if (primed && System.currentTimeMillis() - last < REFRESH_MS) return;
        } catch (Throwable ignored) {}
        CoroutineHelper.background(() -> {
            try {
                String text = fetchText(URL, 128 * 1024);
                JSONObject root = new JSONObject(text);
                JSONArray arr = root.optJSONArray("roles");
                if (arr == null) return;
                Set<String> out = new HashSet<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    if (!"moderator".equals(o.optString("role", ""))) continue;
                    String jid = o.optString("jid", "").trim().toLowerCase(Locale.ROOT);
                    if (!jid.isEmpty()) out.add(jid);
                }
                synchronized (RoleStore.class) { cached = out; }
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putStringSet(KEY, new HashSet<>(out))
                        .putLong(FETCHED, System.currentTimeMillis())
                        .apply();
                DiagLog.i("ROLES", "moderators fetched=" + out.size());
            } catch (Throwable t) {
                DiagLog.w("ROLES", "fetch failed: " + t);
            }
        });
    }

    private static String fetchText(String url, int maxBytes) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Hydra-Roles/1.0");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > maxBytes) throw new Exception("too large");
                    out.write(buf, 0, n);
                }
                return out.toString("UTF-8");
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
