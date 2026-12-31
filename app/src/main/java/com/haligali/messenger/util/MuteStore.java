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
    /** Expiry timestamp of a timed mute; absent = muted forever. */
    private static final String UNTIL_PREFIX = "mu_";

    private MuteStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String key(String peer) {
        return KEY_PREFIX + (peer == null ? "" : peer.toLowerCase());
    }

    private static String untilKey(String peer) {
        return UNTIL_PREFIX + (peer == null ? "" : peer.toLowerCase());
    }

    public static boolean isMuted(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return false;
        SharedPreferences p = sp(ctx);
        String k = key(peer);
        if (!p.getBoolean(k, false)) return false;
        long until = p.getLong(untilKey(peer), 0L);
        if (until > 0L && until <= System.currentTimeMillis()) {
            // Timed mute has expired: drop the flag so it never lingers.
            p.edit().putBoolean(k, false).remove(untilKey(peer)).apply();
            return false;
        }
        return true;
    }

    public static void setMuted(@Nullable Context ctx, @Nullable String peer, boolean muted) {
        if (ctx == null || peer == null) return;
        // Manual on/off always means "forever" (no pending expiry).
        sp(ctx).edit().putBoolean(key(peer), muted).remove(untilKey(peer)).apply();
    }

    /** Mute for a duration (Telegram-style); {@code durationMs <= 0} mutes forever. */
    public static void muteFor(@Nullable Context ctx, @Nullable String peer, long durationMs) {
        if (ctx == null || peer == null) return;
        long until = durationMs > 0L ? System.currentTimeMillis() + durationMs : 0L;
        SharedPreferences.Editor e = sp(ctx).edit().putBoolean(key(peer), true);
        if (until > 0L) e.putLong(untilKey(peer), until);
        else e.remove(untilKey(peer));
        e.apply();
    }

    /** @return 0 when not muted, {@link Long#MAX_VALUE} for an endless mute, else the expiry time. */
    public static long mutedUntil(@Nullable Context ctx, @Nullable String peer) {
        if (!isMuted(ctx, peer)) return 0L;
        long until = sp(ctx).getLong(untilKey(peer), 0L);
        return until > 0L ? until : Long.MAX_VALUE;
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
                String peer = e.getKey().substring(KEY_PREFIX.length());
                if (!peer.isEmpty() && isMuted(ctx, peer)) count++;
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
                if (!peer.isEmpty() && isMuted(ctx, peer)) {
                    result.add(peer);
                }
            }
        }
        return result;
    }
}
