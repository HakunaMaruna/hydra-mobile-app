package com.haligali.messenger.util;

import android.content.Context;
import android.content.SharedPreferences;

/** Personal per-space preferences: mute notifications and pin in the list. */
public final class SpacePrefs {
    private static final String PREF = "space_personal";
    private SpacePrefs() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String key(String prefix, String id) {
        return prefix + (id == null ? "" : id);
    }

    public static boolean isMuted(Context ctx, String id) {
        if (ctx == null || id == null) return false;
        return sp(ctx).getBoolean(key("m_", id), false);
    }

    public static void setMuted(Context ctx, String id, boolean muted) {
        if (ctx == null || id == null) return;
        sp(ctx).edit().putBoolean(key("m_", id), muted).apply();
    }

    public static boolean toggleMuted(Context ctx, String id) {
        boolean next = !isMuted(ctx, id);
        setMuted(ctx, id, next);
        return next;
    }

    public static boolean isPinned(Context ctx, String id) {
        if (ctx == null || id == null) return false;
        return sp(ctx).getBoolean(key("p_", id), false);
    }

    public static void setPinned(Context ctx, String id, boolean pinned) {
        if (ctx == null || id == null) return;
        sp(ctx).edit().putBoolean(key("p_", id), pinned).apply();
    }

    public static boolean togglePinned(Context ctx, String id) {
        boolean next = !isPinned(ctx, id);
        setPinned(ctx, id, next);
        return next;
    }

    /** True when a chat belongs to at least one space muted on this device. */
    public static boolean isPeerMuted(Context ctx, String peer) {
        if (ctx == null || peer == null) return false;
        try {
            for (CommunityStore.Community cm : CommunityStore.list(ctx)) {
                if (!isMuted(ctx, cm.id)) continue;
                if (cm.peers.contains(peer) || cm.localPeers.contains(peer)) return true;
                for (String item : cm.peers) if (peer.equalsIgnoreCase(item)) return true;
                for (String item : cm.localPeers) if (peer.equalsIgnoreCase(item)) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
}
