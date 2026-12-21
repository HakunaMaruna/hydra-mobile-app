package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/** Local pinned-message IDs per chat (no Room schema bump). */
public final class PinnedStore {
    private static final String PREF = "pinned_msgs";
    private PinnedStore() {}
    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE); }
    private static String key(String peer) { return "p_" + (peer == null ? "" : peer.toLowerCase()); }

    @NonNull public static List<String> list(@NonNull Context ctx, @NonNull String peer) {
        ArrayList<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(key(peer), "[]"));
            for (int i = 0; i < a.length(); i++) {
                String id = a.optString(i, null);
                if (id != null && !id.isEmpty() && !out.contains(id)) out.add(id);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static boolean isPinned(@NonNull Context ctx, @NonNull String peer, @Nullable String msgId) {
        return msgId != null && list(ctx, peer).contains(msgId);
    }

    public static void toggle(@NonNull Context ctx, @NonNull String peer, @Nullable String msgId) {
        if (msgId == null) return;
        List<String> cur = list(ctx, peer);
        if (cur.contains(msgId)) cur.remove(msgId);
        else cur.add(msgId); // last pinned becomes newest
        save(ctx, peer, cur);
    }

    public static void unpin(@NonNull Context ctx, @NonNull String peer, @NonNull String msgId) {
        List<String> cur = list(ctx, peer);
        cur.remove(msgId);
        save(ctx, peer, cur);
    }

    public static void clear(@NonNull Context ctx, @NonNull String peer) { save(ctx, peer, new ArrayList<String>()); }

    public static void save(@NonNull Context ctx, @NonNull String peer, @NonNull List<String> ids) {
        JSONArray a = new JSONArray();
        for (String id : ids) if (id != null) a.put(id);
        sp(ctx).edit().putString(key(peer), a.toString()).apply();
    }
}
