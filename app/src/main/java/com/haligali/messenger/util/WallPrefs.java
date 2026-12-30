package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.LinkedHashSet;
import java.util.Set;

/** Wall settings: which channels show up, filters and post order. */
public final class WallPrefs {

    private static final String PREF = "wall_prefs";
    private static final String KEY_HIDDEN = "hidden_channels";
    private static final String KEY_ONLY_ARTICLES = "only_articles";
    private static final String KEY_ANCHOR_ID = "anchor_id";
    private static final String KEY_ANCHOR_INDEX = "anchor_index";
    private static final String KEY_ANCHOR_OFFSET = "anchor_offset";
    private static final String KEY_ANCHOR_BOTTOM = "anchor_at_bottom";
    private static final String KEY_BRIDGE_ENABLED = "bridge_feed_enabled";
    private static final String KEY_BRIDGE_HIDDEN = "hidden_bridge_channels";

    private WallPrefs() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** Channels the user switched off on the wall. */
    @NonNull public static Set<String> hiddenChannels(@NonNull Context ctx) {
        Set<String> out = new LinkedHashSet<>();
        String raw = sp(ctx).getString(KEY_HIDDEN, "");
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("\n")) {
            if (!part.trim().isEmpty()) out.add(part.trim());
        }
        return out;
    }

    public static void setHidden(@Nullable Context ctx, @Nullable String peer, boolean hidden) {
        if (ctx == null || peer == null) return;
        Set<String> hiddenSet = hiddenChannels(ctx);
        if (hidden) hiddenSet.add(peer);
        else hiddenSet.remove(peer);
        StringBuilder out = new StringBuilder();
        for (String p : hiddenSet) out.append(p).append('\n');
        sp(ctx).edit().putString(KEY_HIDDEN, out.toString()).apply();
    }

    public static boolean onlyArticles(@NonNull Context ctx) {
        return sp(ctx).getBoolean(KEY_ONLY_ARTICLES, false);
    }

    public static void setOnlyArticles(@NonNull Context ctx, boolean on) {
        sp(ctx).edit().putBoolean(KEY_ONLY_ARTICLES, on).apply();
    }

    // ---- Telegram bridge feed (separate from regular channels) -------------

    /** Master switch for Telegram-bridge feeds on the wall (default on). */
    public static boolean bridgeEnabled(@NonNull Context ctx) {
        return sp(ctx).getBoolean(KEY_BRIDGE_ENABLED, true);
    }

    public static void setBridgeEnabled(@NonNull Context ctx, boolean on) {
        sp(ctx).edit().putBoolean(KEY_BRIDGE_ENABLED, on).apply();
    }

    /** Bridge rooms the user switched off on the wall. */
    @NonNull public static Set<String> hiddenBridgeChannels(@NonNull Context ctx) {
        Set<String> out = new LinkedHashSet<>();
        String raw = sp(ctx).getString(KEY_BRIDGE_HIDDEN, "");
        if (raw == null || raw.isEmpty()) return out;
        for (String part : raw.split("\n")) {
            if (!part.trim().isEmpty()) out.add(part.trim());
        }
        return out;
    }

    public static void setBridgeHidden(@Nullable Context ctx, @Nullable String peer, boolean hidden) {
        if (ctx == null || peer == null) return;
        Set<String> hiddenSet = hiddenBridgeChannels(ctx);
        if (hidden) hiddenSet.add(peer);
        else hiddenSet.remove(peer);
        StringBuilder out = new StringBuilder();
        for (String p : hiddenSet) out.append(p).append('\n');
        sp(ctx).edit().putString(KEY_BRIDGE_HIDDEN, out.toString()).apply();
    }

    // ---- reading position -------------------------------------------------
    // The wall is chronological (oldest first, newest at the bottom), so the
    // position is kept as the first visible post (peer/id) plus the pixel
    // offset of its top edge. Ids survive new posts being appended and the
    // occasional prune of old ones; the index is only a fallback.

    @Nullable public static String anchorId(@NonNull Context ctx) {
        String v = sp(ctx).getString(KEY_ANCHOR_ID, null);
        return (v == null || v.isEmpty()) ? null : v;
    }

    public static int anchorIndex(@NonNull Context ctx) {
        return sp(ctx).getInt(KEY_ANCHOR_INDEX, -1);
    }

    public static int anchorOffset(@NonNull Context ctx) {
        return sp(ctx).getInt(KEY_ANCHOR_OFFSET, 0);
    }

    /** True when the user left the wall on the newest post. Such a visit
     *  reopens at the tail, so posts that arrived meanwhile are visible. */
    public static boolean anchorAtBottom(@NonNull Context ctx) {
        return sp(ctx).getBoolean(KEY_ANCHOR_BOTTOM, true);
    }

    public static void setAnchor(@NonNull Context ctx, @Nullable String id, int index, int offset, boolean atBottom) {
        SharedPreferences.Editor e = sp(ctx).edit()
                .putString(KEY_ANCHOR_ID, id == null ? "" : id)
                .putInt(KEY_ANCHOR_INDEX, index)
                .putInt(KEY_ANCHOR_OFFSET, offset)
                .putBoolean(KEY_ANCHOR_BOTTOM, atBottom);
        e.apply();
    }
}
