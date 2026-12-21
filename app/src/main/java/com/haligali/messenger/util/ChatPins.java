package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/** Per-chat "pinned to the top of the list" flag (no Room schema bump). */
public final class ChatPins {
    private static final String PREF = "chat_pins";
    private ChatPins() {}
    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE); }
    private static String key(String peer) { return "p_" + (peer == null ? "" : peer.toLowerCase()); }

    public static boolean isPinned(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return false;
        return sp(ctx).getBoolean(key(peer), false);
    }

    public static void setPinned(@Nullable Context ctx, @Nullable String peer, boolean pinned) {
        if (ctx == null || peer == null) return;
        sp(ctx).edit().putBoolean(key(peer), pinned).apply();
    }

    /** @return the new pinned state. */
    public static boolean toggle(@NonNull Context ctx, @NonNull String peer) {
        boolean next = !isPinned(ctx, peer);
        setPinned(ctx, peer, next);
        return next;
    }
}
