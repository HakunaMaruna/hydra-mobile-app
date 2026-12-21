package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;

import com.haligali.messenger.XmppManager;

import org.json.JSONObject;

import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;

/**
 * Best-effort sync of room discovery tags to the panel
 * ({@code POST /api/me/rooms/tags}), mirroring {@link BotFavorites}: own
 * HTTPS host only, signed-in account credentials, nothing logged. The
 * panel authorizes the caller as room owner/admin before storing; a
 * failure here only means other users' catalogs lag behind the local
 * {@link ChannelSettings} mirror.
 */
public final class RoomTagsSync {
    private static final String ENDPOINT = "https://panel.hydrachat.online/api/me/rooms/tags";

    private RoomTagsSync() {}

    /** Blocking POST of one room's tags. Call off the main thread. */
    public static void sync(@NonNull Context ctx, @NonNull String roomJid, @NonNull List<String> tags) {
        try {
            XmppManager xm = XmppManager.get(ctx);
            String user = xm.ownLocalpart();
            String pw = xm.savedPassword();
            if (user == null || user.isEmpty() || pw == null || pw.isEmpty()) return;
            String room = roomName(roomJid);
            if (room.isEmpty()) return;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                conn.setRequestMethod("POST");
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(20000);
                conn.setRequestProperty("Accept", "application/json");
                String basic = Base64.getEncoder().encodeToString(
                        (user + ":" + pw).getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Authorization", "Basic " + basic);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String t : SearchTokens.normalizeTags(tags)) arr.put(t);
                String body = new JSONObject().put("room", room).put("tags", arr).toString();
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    DiagLog.w("TAGS", "room tags post failed code=" + code);
                }
            } finally {
                if (conn != null) conn.disconnect();
            }
        } catch (Throwable t) {
            try { DiagLog.w("TAGS", "room tags sync failed: " + t); } catch (Throwable ignored) {}
        }
    }

    private static String roomName(String roomJid) {
        if (roomJid == null) return "";
        String bare = roomJid.trim();
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        int at = bare.indexOf('@');
        String local = at >= 0 ? bare.substring(0, at) : bare;
        return local.toLowerCase(Locale.ROOT);
    }
}
