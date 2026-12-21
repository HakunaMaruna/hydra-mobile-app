package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/** View counts of channel posts plus the local "already reported my view" marks. */
public final class ViewStore {

    private static final String PREF = "post_views";
    private static final String KEY_VIEWS = "views_v1";
    private static final String KEY_SEEN = "seen_v1";

    private ViewStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static JSONObject readViews(Context c) {
        try {
            String raw = prefs(c).getString(KEY_VIEWS, "{}");
            return new JSONObject(raw == null ? "{}" : raw);
        } catch (Throwable t) {
            return new JSONObject();
        }
    }

    /** Add one unique viewer and return the new count. */
    public static synchronized int addViewer(@Nullable Context c, @Nullable String msgId, @Nullable String viewerKey) {
        if (c == null || msgId == null || msgId.isEmpty()
                || viewerKey == null || viewerKey.isEmpty()) return 0;
        JSONObject all = readViews(c);
        JSONArray viewers = all.optJSONArray(msgId);
        if (viewers == null) viewers = new JSONArray();
        for (int i = 0; i < viewers.length(); i++) {
            if (viewerKey.equals(viewers.optString(i))) return viewers.length();
        }
        viewers.put(viewerKey);
        try { all.put(msgId, viewers); } catch (Throwable ignored) {}
        prefs(c).edit().putString(KEY_VIEWS, all.toString()).apply();
        return viewers.length();
    }

    public static synchronized int count(@Nullable Context c, @Nullable String msgId) {
        if (c == null || msgId == null || msgId.isEmpty()) return 0;
        JSONArray viewers = readViews(c).optJSONArray(msgId);
        return viewers == null ? 0 : viewers.length();
    }

    /** True only the first time this device reports a view of that post. */
    public static boolean claimSeen(@Nullable Context c, @Nullable String msgId) {
        if (c == null || msgId == null || msgId.isEmpty()) return false;
        synchronized (ViewStore.class) {
            SharedPreferences sp = prefs(c);
            try {
                JSONArray seen = new JSONArray(sp.getString(KEY_SEEN, "[]"));
                for (int i = 0; i < seen.length(); i++) {
                    if (msgId.equals(seen.optString(i))) return false;
                }
                seen.put(msgId);
                sp.edit().putString(KEY_SEEN, seen.toString()).apply();
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }
}
