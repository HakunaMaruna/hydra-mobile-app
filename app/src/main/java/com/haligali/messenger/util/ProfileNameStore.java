package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Cached display names for users (vCard FN/NICKNAME).
 *
 * <p>The app historically derived the visible name from the JID localpart.
 * Now a user may set a human-friendly display name; it is published to their
 * vCard and cached locally for peers. {@link #cached(String)} is a static
 * lookup used by {@code XmppManager.displayName} so all existing list/chat
 * adapters pick the name up without threading a Context everywhere.
 */
public final class ProfileNameStore {
    private static final String PREFS = "hg_profile_names";
    private static final int MAX_NAME = 64;

    private static final Map<String, String> CACHE = new ConcurrentHashMap<>();
    private static volatile String selfJid = "";
    private static volatile String selfName = "";
    private static volatile boolean preloaded = false;

    private ProfileNameStore() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(@Nullable String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        String bare = slash >= 0 ? jid.substring(0, slash) : jid;
        return bare.trim().toLowerCase(Locale.ROOT);
    }

    /** Trim, collapse whitespace and strip control characters. Empty clears the override. */
    @NonNull public static String clean(@Nullable String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean lastSpace = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7f) continue;
            if (Character.isWhitespace(ch)) {
                if (!lastSpace && sb.length() > 0) sb.append(' ');
                lastSpace = true;
            } else {
                sb.append(ch);
                lastSpace = false;
            }
        }
        String s = sb.toString().trim();
        if (s.length() > MAX_NAME) s = s.substring(0, MAX_NAME).trim();
        return s;
    }

    private static String selfJidFromPrefs(Context c) {
        String u = c.getApplicationContext()
                .getSharedPreferences("haligali_prefs", Context.MODE_PRIVATE)
                .getString("username", "");
        if (u == null || u.trim().isEmpty()) return "";
        String j = u.trim().toLowerCase(Locale.ROOT);
        if (j.contains("@")) return j;
        return j + "@" + com.haligali.messenger.XmppDefaults.XMPP_DOMAIN;
    }

    /** Drop cached profile names on logout/account switch. */
    public static synchronized void reset() {
        CACHE.clear();
        selfJid = "";
        selfName = "";
        preloaded = false;
    }

    /** Load peer names and the own name into the in-memory cache. Safe to call repeatedly. */
    public static void preload(@Nullable Context c) {
        if (c == null) return;
        Context app = c.getApplicationContext();
        if (selfName.isEmpty()) selfName = ProfilePrefs.displayName(app);
        if (selfJid.isEmpty()) selfJid = selfJidFromPrefs(app);
        if (preloaded) return;
        synchronized (ProfileNameStore.class) {
            if (preloaded) return;
            try {
                Map<String, ?> all = sp(app).getAll();
                for (Map.Entry<String, ?> e : all.entrySet()) {
                    Object v = e.getValue();
                    if (!(v instanceof String)) continue;
                    String k = key(e.getKey());
                    String name = clean((String) v);
                    if (!k.isEmpty() && !name.isEmpty()) CACHE.put(k, name);
                }
            } catch (Exception e) {
                DiagLog.w("PROFILE", "name cache preload failed", e);
            }
            preloaded = true;
        }
    }

    public static void setSelfJid(@Nullable String jid) {
        String k = key(jid);
        if (!k.isEmpty()) selfJid = k;
    }

    public static void setSelfName(@Nullable String name) {
        selfName = clean(name);
    }

    /**
     * Server vCard stores the public name in FN (preferred) and NICKNAME.
     * Returns the first usable value, cleaned.
     */
    @NonNull public static String pickServerName(@Nullable String fn, @Nullable String nickname) {
        String f = clean(fn);
        if (!f.isEmpty()) return f;
        return clean(nickname);
    }

    /**
     * Effective own display name: explicit local preference first, then the
     * server vCard name, then the account localpart fallback.
     */
    @NonNull public static String effectiveOwnName(@Nullable String localName,
                                                   @Nullable String serverName,
                                                   @Nullable String localpart) {
        String local = clean(localName);
        if (!local.isEmpty()) return local;
        String server = clean(serverName);
        if (!server.isEmpty()) return server;
        return clean(localpart);
    }

    /**
     * True when a server-side name should be written into local prefs: the
     * local value is empty and the server value is a real custom name (not
     * just the localpart fallback that old builds published on every save).
     */
    public static boolean shouldPersistServerName(@Nullable String localName,
                                                  @Nullable String serverName,
                                                  @Nullable String localpart) {
        if (!clean(localName).isEmpty()) return false;
        String server = clean(serverName);
        if (server.isEmpty()) return false;
        String lp = clean(localpart);
        return lp.isEmpty() || !server.equals(lp);
    }

    /** Synchronous lookup for static displayName() call sites (no Context needed). */
    @NonNull public static String cached(@Nullable String jid) {
        String k = key(jid);
        if (k.isEmpty()) return "";
        String v = CACHE.get(k);
        if (v != null && !v.isEmpty()) return v;
        String self = selfJid;
        if (!self.isEmpty() && k.equals(self) && !selfName.isEmpty()) return selfName;
        return "";
    }

    @NonNull public static String get(@NonNull Context c, @Nullable String jid) {
        preload(c);
        String cached = cached(jid);
        if (!cached.isEmpty()) return cached;
        String k = key(jid);
        if (k.isEmpty()) return "";
        String v = sp(c).getString(k, "");
        return v == null ? "" : v;
    }

    public static void put(@NonNull Context c, @Nullable String jid, @Nullable String name) {
        String k = key(jid);
        if (k.isEmpty()) return;
        String v = clean(name);
        if (v.isEmpty()) {
            CACHE.remove(k);
            sp(c).edit().remove(k).apply();
        } else {
            CACHE.put(k, v);
            sp(c).edit().putString(k, v).apply();
        }
    }
}
