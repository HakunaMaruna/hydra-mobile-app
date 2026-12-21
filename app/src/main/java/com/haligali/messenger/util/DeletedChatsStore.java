package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** Peers whose chat was explicitly deleted by the user. Such chats must not be
 *  recreated by incoming messages, MAM sync or a Room reload. The marker is
 *  cleared only when the user explicitly starts a chat with that peer again. */
public final class DeletedChatsStore {
    private static final String PREFS = "deleted_chats";
    private static final String KEY = "peers";
    private DeletedChatsStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String norm(String peer) {
        if (peer == null) return "";
        String p = peer.trim();
        // Strip a resource part (user@host/resource) so a bare and a full JID
        // map to the same deleted-chat marker.
        int slash = p.indexOf('/');
        if (slash >= 0) p = p.substring(0, slash);
        return p.toLowerCase(Locale.ROOT).trim();
    }

    public static synchronized boolean isDeleted(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return false;
        try {
            Set<String> set = sp(ctx).getStringSet(KEY, Collections.emptySet());
            return set != null && set.contains(norm(peer));
        } catch (Throwable t) { return false; }
    }

    public static synchronized void markDeleted(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return;
        try {
            Set<String> cur = new HashSet<>(sp(ctx).getStringSet(KEY, Collections.emptySet()));
            cur.add(norm(peer));
            sp(ctx).edit().putStringSet(KEY, cur).commit();
        } catch (Throwable ignored) {}
    }

    public static synchronized void forget(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return;
        try {
            Set<String> cur = new HashSet<>(sp(ctx).getStringSet(KEY, Collections.emptySet()));
            cur.remove(norm(peer));
            sp(ctx).edit().putStringSet(KEY, cur).commit();
        } catch (Throwable ignored) {}
    }
}