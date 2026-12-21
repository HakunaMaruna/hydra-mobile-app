package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Contacts the user added (or accepted) as friends, plus the friend requests
 * that are still waiting for an answer. Local, no schema bump.
 */
public final class FriendsStore {
    private static final String PREFS = "friends";
    private static final String KEY_FRIENDS = "list";
    private static final String KEY_INCOMING = "incoming";
    private static final String KEY_OUTGOING = "outgoing";

    private FriendsStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Canonical bare-JID form for every stored/compared entry: strip
     *  '/resource', trim, lowercase. Heals legacy full-JID entries. */
    private static String normalize(String jid) {
        if (jid == null) return null;
        int slash = jid.indexOf('/');
        if (slash >= 0) jid = jid.substring(0, slash);
        return jid.trim().toLowerCase(Locale.ROOT);
    }

    @NonNull public static List<String> list(@NonNull Context ctx) {
        return read(ctx, KEY_FRIENDS);
    }

    /** Friend requests other people sent to this account. */
    @NonNull public static List<String> incoming(@NonNull Context ctx) {
        return read(ctx, KEY_INCOMING);
    }

    /** Requests this account sent that have not been answered yet. */
    @NonNull public static List<String> outgoing(@NonNull Context ctx) {
        return read(ctx, KEY_OUTGOING);
    }

    public static boolean isFriend(@NonNull Context ctx, @NonNull String jid) {
        return contains(ctx, KEY_FRIENDS, jid);
    }

    public static boolean hasIncoming(@NonNull Context ctx, @NonNull String jid) {
        return contains(ctx, KEY_INCOMING, jid);
    }

    public static boolean hasOutgoing(@NonNull Context ctx, @NonNull String jid) {
        return contains(ctx, KEY_OUTGOING, jid);
    }

    public static void add(@NonNull Context ctx, @NonNull String jid) {
        addTo(ctx, KEY_FRIENDS, jid);
    }

    public static void addIncoming(@NonNull Context ctx, @NonNull String jid) {
        addTo(ctx, KEY_INCOMING, jid);
    }

    public static void addOutgoing(@NonNull Context ctx, @NonNull String jid) {
        addTo(ctx, KEY_OUTGOING, jid);
    }

    public static void removeIncoming(@NonNull Context ctx, @NonNull String jid) {
        removeFrom(ctx, KEY_INCOMING, jid);
    }

    public static void removeOutgoing(@NonNull Context ctx, @NonNull String jid) {
        removeFrom(ctx, KEY_OUTGOING, jid);
    }

    public static void removeFriend(@NonNull Context ctx, @NonNull String jid) {
        removeFrom(ctx, KEY_FRIENDS, jid);
    }

    /** Match stored vs query tolerating legacy localpart-only entries:
     *  'bob' (stored pre-702) must match query 'bob@localhost'. */
    private static boolean matches(String stored, String query) {
        if (stored == null || query == null) return false;
        if (stored.equals(query)) return true;
        if (stored.indexOf('@') < 0 || query.indexOf('@') < 0) {
            return localpart(stored).equals(localpart(query));
        }
        return false;
    }

    private static String localpart(String jid) {
        int at = jid.indexOf('@');
        return at >= 0 ? jid.substring(0, at) : jid;
    }

    private static boolean contains(Context ctx, String key, String jid) {
        if (jid == null) return false;
        String n = normalize(jid);
        if (n.isEmpty()) return false;
        for (String s : read(ctx, key)) if (matches(s, n)) return true;
        return false;
    }

    private static List<String> read(Context ctx, String key) {
        ArrayList<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) {
                String s = normalize(a.optString(i, null));
                if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void addTo(Context ctx, String key, String jid) {
        String n = normalize(jid);
        if (n.isEmpty()) return;
        List<String> cur = read(ctx, key);
        for (int i = 0; i < cur.size(); i++) {
            String s = cur.get(i);
            if (s.equals(n)) return;
            if (matches(s, n)) { cur.set(i, n); write(ctx, key, cur); return; }
        }
        cur.add(n);
        write(ctx, key, cur);
    }

    private static void removeFrom(Context ctx, String key, String jid) {
        String n = normalize(jid);
        if (n.isEmpty()) return;
        List<String> cur = read(ctx, key);
        boolean changed = false;
        for (int i = cur.size() - 1; i >= 0; i--) {
            if (matches(cur.get(i), n)) { cur.remove(i); changed = true; }
        }
        if (changed) write(ctx, key, cur);
    }

    private static void write(Context ctx, String key, List<String> values) {
        JSONArray a = new JSONArray();
        for (String s : values) a.put(s);
        sp(ctx).edit().putString(key, a.toString()).commit();
    }
}
