package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;

import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.RequestGate;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Public room catalog (panel {@code /api/public/rooms}): fetches and caches
 * per-room subscriber counts and moderation flags. Extracted from
 * {@link XmppManager} (section 2.1.1.c of the remediation plan).
 * <p>
 * All network access goes through {@link RequestGate#PANEL} so the device
 * never runs more than two concurrent panel requests and never duplicates a
 * request for the same key.
 */
public final class RoomCatalogManager {

    private static final String PUBLIC_ROOMS_URL = "https://panel.hydrachat.online/api/public/rooms";
    /** Short cache (5.1.2): a room deleted or renamed on the panel must show
     *  up on the next catalog open, not five minutes later. */
    private static final long CACHE_TTL_MS = 30L * 1000L;
    private static final int MAX_BODY_BYTES = 512 * 1024;

    private final XmppManager xmpp;
    private final Context ctx;

    private volatile long cacheAt = 0L;
    private volatile Map<String, Integer> subscribers = new HashMap<>();
    private volatile Set<String> moderated = new HashSet<>();

    RoomCatalogManager(XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
    }

    /**
     * Refreshes the cached public-rooms list from the panel.
     *
     * <p>Blocking: call from a background thread. Network access is deduped/limited
     * by {@link RequestGate#PANEL}.</p>
     *
     * @return {@code true} when the catalog was fetched and parsed successfully
     */
    public boolean refreshPublicRooms() {
        return RequestGate.PANEL.call(PUBLIC_ROOMS_URL, this::fetchPublicRooms, Boolean.FALSE);
    }

    private boolean fetchPublicRooms() {
        HttpURLConnection connHttp = null;
        try {
            connHttp = (HttpURLConnection) new URL(PUBLIC_ROOMS_URL).openConnection();
            connHttp.setConnectTimeout(15000);
            connHttp.setReadTimeout(20000);
            connHttp.setRequestProperty("Accept", "application/json");
            int code = connHttp.getResponseCode();
            if (code < 200 || code >= 300) return false;
            InputStream in = connHttp.getInputStream();
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > MAX_BODY_BYTES) break;
                    out.write(buf, 0, n);
                }
                String text = out.toString("UTF-8");
                Map<String, Integer> subs = new HashMap<>();
                Set<String> mod = new HashSet<>();
                if (!parseRooms(text, subs, mod)) return false;
                subscribers = subs;
                moderated = mod;
                cacheAt = System.currentTimeMillis();
                return true;
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        } catch (IOException e) {
            // Offline or a panel hiccup: the catalog keeps the previous list.
            DiagLog.w("MUC", "public rooms refresh failed: " + e);
            return false;
        } finally {
            if (connHttp != null) {
                try { connHttp.disconnect(); } catch (RuntimeException ignored) {}
            }
        }
    }

    /**
     * Parse the public-rooms payload into normalized lowercase JID maps.
     * Exposed package-private so schema handling is unit-testable without a
     * live panel connection.
     */
    static boolean parseRooms(@Nullable String text, @NonNull Map<String, Integer> subs,
                              @NonNull Set<String> mod) {
        if (text == null || text.trim().isEmpty()) return false;
        try {
            JSONObject obj = new JSONObject(text);
            JSONArray arr = obj.optJSONArray("rooms");
            if (arr == null) return false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String jid = o.optString("jid", "");
                if (jid.isEmpty()) continue;
                String key = jid.toLowerCase(Locale.ROOT);
                subs.put(key, o.optInt("subscribers", 0));
                if (o.optBoolean("moderated", false)) mod.add(key);
            }
            return true;
        } catch (org.json.JSONException e) {
            DiagLog.w("MUC", "public rooms parse failed: " + e);
            return false;
        }
    }

    /**
     * Ensures the public-rooms cache is fresh enough for reads.
     *
     * <p>Refreshes synchronously when the cache is empty or older than
     * {@value #CACHE_TTL_MS} ms. Safe to call from background threads.</p>
     */
    public void ensurePublicRoomsCached() {
        if (subscribers.isEmpty()
                || System.currentTimeMillis() - cacheAt > CACHE_TTL_MS) {
            refreshPublicRooms();
        }
    }

    /**
     * Returns the cached subscriber count for a public room.
     *
     * @param roomJid room bare JID
     * @return subscriber count, or {@code -1} when the room is unknown/not cached
     */
    public int publicRoomSubscriberCount(@Nullable String roomJid) {
        if (roomJid == null) return -1;
        ensurePublicRoomsCached();
        Integer v = subscribers.get(roomJid.toLowerCase(Locale.ROOT));
        return (v == null) ? -1 : v.intValue();
    }

    /**
     * Returns whether the public room is marked as moderated in the panel catalog.
     *
     * @param roomJid room bare JID
     * @return {@code true} when the room is known as moderated
     */
    public boolean isPublicModeratedRoom(@Nullable String roomJid) {
        if (roomJid == null) return false;
        ensurePublicRoomsCached();
        return moderated.contains(roomJid.toLowerCase(Locale.ROOT));
    }
}
