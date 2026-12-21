package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Timestamp of the last "clear history" for a chat. History that the server
 * archive returns with an older delay stamp is skipped, so the chat stays empty
 * instead of instantly reloading itself from MAM. The marker is persistent and
 * can also be synced from the other participant with a clear-history control
 * message; old server archive entries are filtered, not shown again.
 */
public final class ClearedStore {
    private static final String PREFS = "cleared_chats";
    private ClearedStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String peer) {
        return "c_" + (peer == null ? "" : peer.toLowerCase(java.util.Locale.ROOT));
    }

    public static synchronized long get(@NonNull Context ctx, @NonNull String peer) {
        try { return sp(ctx).getLong(key(peer), 0L); } catch (Throwable t) { return 0L; }
    }

    public static synchronized void markCleared(@NonNull Context ctx, @NonNull String peer) {
        markClearedAt(ctx, peer, System.currentTimeMillis());
    }

    /** Record when a chat was cleared. Never moves an existing clear marker backwards. */
    public static synchronized void markClearedAt(@Nullable Context ctx, @NonNull String peer, long clearedAt) {
        if (ctx == null || clearedAt <= 0L) return;
        try {
            String k = key(peer);
            SharedPreferences prefs = sp(ctx);
            long old = prefs.getLong(k, 0L);
            if (clearedAt < old) return;
            prefs.edit().putLong(k, clearedAt).apply();
        } catch (Throwable ignored) {}
    }

    /** True when an archived or live message should stay hidden because the chat was cleared. */
    public static boolean isCleared(@NonNull Context ctx, @NonNull String peer, long timestamp) {
        return isClearedAt(get(ctx, peer), timestamp);
    }

    /** Pure timestamp check: messages at/before the clearing point stay gone. */
    public static boolean isClearedAt(long clearedAt, long timestamp) {
        if (clearedAt <= 0L) return false;
        if (timestamp <= 0L) return true; // unknown timestamps must not resurrect old archive
        return timestamp <= clearedAt;
    }

    public static synchronized void forget(@NonNull Context ctx, @NonNull String peer) {
        try { sp(ctx).edit().remove(key(peer)).apply(); } catch (Throwable ignored) {}
    }
}
