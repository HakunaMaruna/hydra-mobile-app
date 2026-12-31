package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Per-chat "без звука" flag (no Room schema bump). */
public final class MuteStore {
    private static final String PREF = "chat_mute";
    private static final String KEY_PREFIX = "m_";

    private MuteStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String key(String peer) {
        return KEY_PREFIX + (peer == null ? "" : peer.toLowerCase());
    }

    public static boolean isMuted(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return false;
        return sp(ctx).getBoolean(key(peer), false);
    }

    public static void setMuted(@Nullable Context ctx, @Nullable String peer, boolean muted) {
        if (ctx == null || peer == null) return;
        sp(ctx).edit().putBoolean(key(peer), muted).apply();
    }

    /** @return the new muted state. */
    public static boolean toggle(@NonNull Context ctx, @NonNull String peer) {
        boolean next = !isMuted(ctx, peer);
        setMuted(ctx, peer, next);
        return next;
    }

    /** @return count of currently muted chats. */
    public static int getMutedCount(@NonNull Context ctx) {
        int count = 0;
        Map<String, ?> all = sp(ctx).getAll();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            if (e.getKey().startsWith(KEY_PREFIX) && Boolean.TRUE.equals(e.getValue())) {
                count++;
            }
        }
        return count;
    }

    /** @return list of muted peer JIDs. */
    @NonNull
    public static List<String> getMutedPeers(@NonNull Context ctx) {
        List<String> result = new ArrayList<>();
        Map<String, ?> all = sp(ctx).getAll();
        for (Map.Entry<String, ?> e : all.entrySet()) {
            if (e.getKey().startsWith(KEY_PREFIX) && Boolean.TRUE.equals(e.getValue())) {
                // Strip the prefix to get the peer
                String peer = e.getKey().substring(KEY_PREFIX.length());
                if (!peer.isEmpty()) {
                    result.add(peer);
                }
            }
        }
        return result;
    }
}
