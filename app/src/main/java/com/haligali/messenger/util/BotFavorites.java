package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import com.haligali.messenger.XmppManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Personal bot shelf ("Мои боты" in the Bots tab): bots the user pinned,
 * kept locally and synced per account via /api/me/bots/favorites. This is
 * deliberately separate from ownership: pinning never makes a bot yours.
 * Server sync is best-effort and only ever speaks to our own HTTPS host
 * with the signed-in account's credentials; nothing is logged.
 */
public final class BotFavorites {
    private static final String PREFS = "bot_favorites";
    private static final String KEY = "names_v1";
    private static final String ENDPOINT = "https://panel.hydrachat.online/api/me/bots/favorites";

    private BotFavorites() {}

    @NonNull public static String normName(@Nullable String s) {
        if (s == null) return "";
        String v = s.trim().toLowerCase(Locale.ROOT);
        int at = v.indexOf('@');
        return at >= 0 ? v.substring(0, at) : v;
    }

    @NonNull public static synchronized Set<String> load(@NonNull Context ctx) {
        Set<String> out = new HashSet<>();
        try {
            Set<String> raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getStringSet(KEY, null);
            if (raw != null) for (String n : raw) {
                String v = normName(n);
                if (!v.isEmpty()) out.add(v);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static synchronized void save(Context ctx, Set<String> names) {
        try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putStringSet(KEY, new HashSet<>(names)).apply();
        } catch (Throwable ignored) {}
    }

    public static boolean isFavorite(@NonNull Context ctx, @NonNull String name) {
        return load(ctx).contains(normName(name));
    }

    /** Toggle locally; returns the new state. Sync separately (off-thread). */
    public static synchronized boolean toggle(@NonNull Context ctx, @NonNull String name) {
        Set<String> cur = load(ctx);
        String v = normName(name);
        if (v.isEmpty()) return false;
        boolean now = !cur.contains(v);
        if (now) cur.add(v); else cur.remove(v);
        save(ctx, cur);
        return now;
    }

    public static synchronized void mergeNames(@NonNull Context ctx, @Nullable Iterable<String> names) {
        if (names == null) return;
        Set<String> cur = load(ctx);
        boolean changed = false;
        for (String n : names) {
            String v = normName(n);
            if (!v.isEmpty() && cur.add(v)) changed = true;
        }
        if (changed) save(ctx, cur);
    }

    private static String[] credentials(Context ctx) {
        try {
            XmppManager xm = XmppManager.get(ctx);
            String user = xm.ownLocalpart();
            String pw = xm.savedPassword();
            if (user != null && !user.isEmpty() && pw != null && !pw.isEmpty()) {
                return new String[]{user, pw};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static HttpURLConnection open(String method, String[] creds) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);
        conn.setRequestProperty("Accept", "application/json");
        String basic = Base64.getEncoder().encodeToString(
                (creds[0] + ":" + creds[1]).getBytes(StandardCharsets.UTF_8));
        conn.setRequestProperty("Authorization", "Basic " + basic);
        return conn;
    }

    /** Blocking GET + merge. Call off the main thread. Returns server list or null. */
    @Nullable public static List<String> fetchFromServer(@NonNull Context ctx) {
        String[] creds = credentials(ctx);
        if (creds == null) return null;
        HttpURLConnection conn = null;
        try {
            conn = open("GET", creds);
            if (conn.getResponseCode() != 200) return null;
            String text;
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > 256 * 1024) return null;
                    out.write(buf, 0, n);
                }
                text = out.toString("UTF-8");
            }
            JSONArray arr = new JSONObject(text).optJSONArray("favorites");
            if (arr == null) return null;
            List<String> names = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) names.add(arr.optString(i, ""));
            mergeNames(ctx, names);
            return names;
        } catch (Throwable t) {
            try { DiagLog.w("BOTS", "favorites sync failed: " + t); } catch (Throwable ignored) {}
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Blocking POST of one toggle. Call off the main thread. */
    public static void setOnServer(@NonNull Context ctx, @NonNull String name, boolean favorite) {
        String[] creds = credentials(ctx);
        if (creds == null) return;
        HttpURLConnection conn = null;
        try {
            conn = open("POST", creds);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            String body = new JSONObject().put("name", normName(name))
                    .put("favorite", favorite).toString();
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                DiagLog.w("BOTS", "favorites post failed code=" + code);
            }
        } catch (Throwable t) {
            try { DiagLog.w("BOTS", "favorites post failed: " + t); } catch (Throwable ignored) {}
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
