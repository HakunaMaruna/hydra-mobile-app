package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/** Unsent message text per chat, so closing a conversation never loses typing. */
public final class DraftStore {
    private static final String PREF = "chat_drafts";
    private DraftStore() {}
    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE); }
    private static String key(String peer) { return "d_" + (peer == null ? "" : peer.toLowerCase()); }

    @NonNull public static String get(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return "";
        return sp(ctx).getString(key(peer), "");
    }

    public static void save(@Nullable Context ctx, @Nullable String peer, @Nullable String text) {
        if (ctx == null || peer == null) return;
        if (text == null || text.trim().isEmpty()) sp(ctx).edit().remove(key(peer)).apply();
        else sp(ctx).edit().putString(key(peer), text).apply();
    }

    public static void clear(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return;
        sp(ctx).edit().remove(key(peer)).apply();
    }
}
