package com.haligali.messenger.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Connection state of the Telegram bridge. The bridge mini-app stores its
 * accounts on the panel; the wall needs the state to show/hide its separate
 * "Telegram-мост" settings section and to include bridge rooms in the feed.
 * A successful status check is cached; before the first check (or offline)
 * we fall back to the local bridge space/rooms.
 */
public final class BridgeState {
    private static final String PREF = "bridge_state";
    private static final String KEY_CONNECTED = "connected";
    private static final String PANEL_BASE = "https://panel.hydrachat.online";
    private static final int TIMEOUT_MS = 8000;

    private BridgeState() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** True when the bridge is connected; cached server state wins over stale rooms. */
    public static boolean isConnected(@NonNull Context ctx) {
        SharedPreferences p = sp(ctx);
        if (p.contains(KEY_CONNECTED)) return p.getBoolean(KEY_CONNECTED, false);
        return localPresent(ctx);
    }

    /** Local heuristic: a bridge space or imported bridge room exists. */
    public static boolean localPresent(@NonNull Context ctx) {
        try {
            for (CommunityStore.Community cm : CommunityStore.list(ctx)) {
                if (cm != null && com.haligali.messenger.ui.CommunityUi.isBridgeSpace(cm)) return true;
            }
        } catch (Throwable t) {
            DiagLog.w("BRIDGE", "local space probe failed: " + t);
        }
        try {
            for (Conversation c : ChatStore.conversations()) {
                if (c != null && c.peer != null && ChatStore.isBridgePeer(c.peer)) return true;
            }
        } catch (Throwable t) {
            DiagLog.w("BRIDGE", "local room probe failed: " + t);
        }
        return false;
    }

    public static void store(@NonNull Context ctx, boolean connected) {
        sp(ctx).edit().putBoolean(KEY_CONNECTED, connected).apply();
    }

    /**
     * Fetch /api/me/bridge/accounts and update the cache. Returns the last
     * known state when the network or auth is unavailable.
     */
    public static boolean refresh(@NonNull Context ctx) {
        Boolean fetched = fetchConnected(ctx);
        if (fetched != null) {
            store(ctx, fetched);
            return fetched;
        }
        return isConnected(ctx);
    }

    @Nullable
    static Boolean fetchConnected(@NonNull Context ctx) {
        HttpURLConnection conn = null;
        try {
            String user = XmppManager.get(ctx).ownLocalpart();
            String pw = XmppManager.get(ctx).savedPassword();
            if (user == null || user.isEmpty() || pw == null || pw.isEmpty()) return null;
            conn = (HttpURLConnection) new URL(PANEL_BASE + "/api/me/bridge/accounts").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            String raw = user + ":" + pw;
            conn.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(
                    raw.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            int status = conn.getResponseCode();
            if (status < 200 || status >= 300) return null;
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            JSONObject json = new JSONObject(out.toString("UTF-8"));
            if (json.has("ok") && !json.optBoolean("ok", true)) return null;
            return parseConnected(json);
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean parseConnected(@NonNull JSONObject json) {
        String st = json.optString("status", "").trim().toLowerCase();
        if ("connected".equals(st)) return true;
        if ("disconnected".equals(st) || "code_sent".equals(st)
                || "password_needed".equals(st)) return false;
        if (json.optBoolean("connected", false)) return true;
        JSONObject account = json.optJSONObject("account");
        if (account != null && "connected".equalsIgnoreCase(account.optString("status", ""))) return true;
        JSONArray accounts = json.optJSONArray("accounts");
        if (accounts != null) {
            for (int i = 0; i < accounts.length(); i++) {
                JSONObject a = accounts.optJSONObject(i);
                if (a != null && "connected".equalsIgnoreCase(a.optString("status", ""))) return true;
            }
        }
        JSONArray arr = json.optJSONArray("chats");
        return arr != null && arr.length() > 0 && "connected".equalsIgnoreCase(st);
    }
}
