package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;

/**
 * Last-seen timestamps observed from XMPP presence while the app is connected.
 *
 * <p>Only stored when a peer transitions to unavailable. This is a local hint
 * ("last seen ..."), not a server-side guarantee: if the peer hides online
 * visibility, they appear unavailable and no more precise data is available.
 */
public final class LastSeenStore {
    private static final String PREFS = "hg_last_seen";

    private LastSeenStore() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(@Nullable String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        String bare = slash >= 0 ? jid.substring(0, slash) : jid;
        return bare.trim().toLowerCase(Locale.ROOT);
    }

    public static void markOffline(@NonNull Context c, @Nullable String jid) {
        String k = key(jid);
        if (k.isEmpty()) return;
        sp(c).edit().putLong(k, System.currentTimeMillis()).apply();
    }

    public static long lastSeen(@NonNull Context c, @Nullable String jid) {
        String k = key(jid);
        if (k.isEmpty()) return 0L;
        return sp(c).getLong(k, 0L);
    }

    public static void clear(@NonNull Context c, @Nullable String jid) {
        String k = key(jid);
        if (k.isEmpty()) return;
        sp(c).edit().remove(k).apply();
    }
}
