package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/** Per-chat "без звука" flag (no Room schema bump). */
public final class MuteStore {
    private static final String PREF = "chat_mute";
    private MuteStore() {}
    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE); }
    private static String key(String peer) { return "m_" + (peer == null ? "" : peer.toLowerCase()); }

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
}
