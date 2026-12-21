package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Local cache of the server-side block list (XEP-0191, ejabberd
 * mod_blocking). The server list is the source of truth; this cache exists
 * so incoming-stanza filtering and the blocked-users screen work offline
 * and before the first sync finishes. XmppManager refreshes it at login
 * and after every block/unblock.
 */
public final class BlockedStore {
    private static final String PREFS = "hg_blocked";
    private static final String KEY = "jids";

    private BlockedStore() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Bare, lower-cased JID — the only form ever stored or compared. */
    static String normalize(String jid) {
        if (jid == null) return "";
        String s = jid.trim().toLowerCase(Locale.ROOT);
        int slash = s.indexOf('/');
        return slash >= 0 ? s.substring(0, slash) : s;
    }

    static boolean contains(Set<String> set, String jid) {
        String n = normalize(jid);
        return !n.isEmpty() && set != null && set.contains(n);
    }

    public static boolean isBlocked(@Nullable Context c, @NonNull String jid) {
        if (c == null) return false;
        return contains(sp(c).getStringSet(KEY, Collections.<String>emptySet()), jid);
    }

    /** Sorted bare JIDs for display. */
    @NonNull public static List<String> list(@NonNull Context c) {
        Set<String> raw = sp(c).getStringSet(KEY, Collections.<String>emptySet());
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String j : raw) {
                String n = normalize(j);
                if (!n.isEmpty()) out.add(n);
            }
        }
        Collections.sort(out);
        return out;
    }

    public static void replaceAll(@NonNull Context c, @Nullable Set<String> bareJids) {
        Set<String> clean = new HashSet<>();
        if (bareJids != null) {
            for (String j : bareJids) {
                String n = normalize(j);
                if (!n.isEmpty()) clean.add(n);
            }
        }
        sp(c).edit().putStringSet(KEY, clean).apply();
    }

    public static void add(@NonNull Context c, @NonNull String jid) {
        String n = normalize(jid);
        if (n.isEmpty()) return;
        Set<String> cur = new HashSet<>(sp(c).getStringSet(KEY, Collections.<String>emptySet()));
        if (cur.add(n)) sp(c).edit().putStringSet(KEY, cur).apply();
    }

    public static void remove(@NonNull Context c, @NonNull String jid) {
        String n = normalize(jid);
        Set<String> cur = new HashSet<>(sp(c).getStringSet(KEY, Collections.<String>emptySet()));
        if (cur.remove(n)) sp(c).edit().putStringSet(KEY, cur).apply();
    }
}
