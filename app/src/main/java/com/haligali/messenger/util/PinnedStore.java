package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Pinned-message IDs per chat. Stored locally for instant UI and synced per
 * account with the panel server (see {@link PinnedSync}) so pins survive
 * switching devices. Metadata lives in the same prefs file, so account reset
 * clears pins and sync state together.
 */
public final class PinnedStore {
    private static final String PREF = "pinned_msgs";
    private static final String PREFIX = "p_";
    private static final String DIRTY_PREFIX = "dirty_";
    private static final String VER_PREFIX = "v_";
    private static final String KEY_MIGRATED = "migrated_v1";
    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();

    private PinnedStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    @NonNull public static String normPeer(@Nullable String peer) {
        return peer == null ? "" : peer.trim().toLowerCase(Locale.ROOT);
    }

    private static String key(String peer) { return PREFIX + normPeer(peer); }
    private static String dirtyKey(String peer) { return DIRTY_PREFIX + normPeer(peer); }
    private static String verKey(String peer) { return VER_PREFIX + normPeer(peer); }

    public static void addListener(@NonNull Runnable listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(@NonNull Runnable listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try { r.run(); } catch (Throwable t) { DiagLog.w("PINS", "listener failed: " + t); }
        }
    }

    @NonNull private static List<String> parseIds(String raw) {
        ArrayList<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < a.length(); i++) {
                String id = a.optString(i, null);
                if (id != null && !id.isEmpty() && !out.contains(id)) out.add(id);
            }
        } catch (Throwable t) { DiagLog.w("PINS", "bad local pins json: " + t); }
        return out;
    }

    @NonNull private static List<String> listLocked(SharedPreferences prefs, String peer) {
        return parseIds(prefs.getString(key(peer), "[]"));
    }

    @NonNull public static List<String> list(@NonNull Context ctx, @NonNull String peer) {
        synchronized (LOCK) {
            return listLocked(sp(ctx), peer);
        }
    }

    public static boolean isPinned(@NonNull Context ctx, @NonNull String peer, @Nullable String msgId) {
        return msgId != null && list(ctx, peer).contains(msgId);
    }

    /** All peers that currently have a local entry (even an empty one). */
    @NonNull public static Set<String> localPeers(@NonNull Context ctx) {
        HashSet<String> out = new HashSet<>();
        synchronized (LOCK) {
            for (String k : sp(ctx).getAll().keySet()) {
                if (k != null && k.startsWith(PREFIX)) out.add(k.substring(PREFIX.length()));
            }
        }
        return out;
    }

    /** Local user edit: marks the peer dirty so the next sync pushes it. */
    public static void toggle(@NonNull Context ctx, @NonNull String peer, @Nullable String msgId) {
        if (msgId == null) return;
        synchronized (LOCK) {
            List<String> cur = listLocked(sp(ctx), peer);
            if (cur.contains(msgId)) cur.remove(msgId);
            else cur.add(msgId); // last pinned becomes newest
            saveLocked(ctx, peer, cur, true);
        }
        notifyListeners();
    }

    public static void unpin(@NonNull Context ctx, @NonNull String peer, @NonNull String msgId) {
        synchronized (LOCK) {
            List<String> cur = listLocked(sp(ctx), peer);
            cur.remove(msgId);
            saveLocked(ctx, peer, cur, true);
        }
        notifyListeners();
    }

    public static void clear(@NonNull Context ctx, @NonNull String peer) {
        synchronized (LOCK) {
            saveLocked(ctx, peer, new ArrayList<String>(), true);
        }
        notifyListeners();
    }

    /** Local replace (kept for callers that edit pins directly). Marks dirty. */
    public static void save(@NonNull Context ctx, @NonNull String peer, @NonNull List<String> ids) {
        synchronized (LOCK) {
            saveLocked(ctx, peer, ids, true);
        }
        notifyListeners();
    }

    private static void saveLocked(Context ctx, String peer, List<String> ids, boolean dirty) {
        SharedPreferences prefs = sp(ctx);
        JSONArray a = new JSONArray();
        for (String id : ids) if (id != null) a.put(id);
        SharedPreferences.Editor ed = prefs.edit()
                .putString(key(peer), a.toString())
                .putInt(verKey(peer), prefs.getInt(verKey(peer), 0) + 1);
        if (dirty) ed.putBoolean(dirtyKey(peer), true);
        else ed.remove(dirtyKey(peer));
        ed.apply();
    }

    public static boolean isDirty(@NonNull Context ctx, @NonNull String peer) {
        synchronized (LOCK) {
            return sp(ctx).getBoolean(dirtyKey(peer), false);
        }
    }

    public static void markDirty(@NonNull Context ctx, @NonNull String peer) {
        synchronized (LOCK) {
            sp(ctx).edit().putBoolean(dirtyKey(peer), true).apply();
        }
    }

    public static int version(@NonNull Context ctx, @NonNull String peer) {
        synchronized (LOCK) {
            return sp(ctx).getInt(verKey(peer), 0);
        }
    }

    /** Clears dirty only if the local version still matches what was pushed. */
    public static boolean clearDirtyIfVersion(@NonNull Context ctx, @NonNull String peer, int version) {
        synchronized (LOCK) {
            SharedPreferences prefs = sp(ctx);
            if (prefs.getInt(verKey(peer), 0) != version) return false;
            prefs.edit().remove(dirtyKey(peer)).apply();
            return true;
        }
    }

    public static boolean isMigrated(@NonNull Context ctx) {
        synchronized (LOCK) {
            return sp(ctx).getBoolean(KEY_MIGRATED, false);
        }
    }

    public static void markMigrated(@NonNull Context ctx) {
        synchronized (LOCK) {
            sp(ctx).edit().putBoolean(KEY_MIGRATED, true).apply();
        }
    }

    /**
     * Applies the server snapshot to all peers that have no pending local edit.
     * Dirty peers are left untouched so an offline pin is never lost; peers
     * missing on the server are removed locally (authoritative after migration).
     */
    public static void replaceFromServer(@NonNull Context ctx,
                                         @NonNull Map<String, List<String>> serverPins) {
        boolean changed = false;
        synchronized (LOCK) {
            SharedPreferences prefs = sp(ctx);
            java.util.HashMap<String, List<String>> normalized = new java.util.HashMap<>();
            for (Map.Entry<String, List<String>> e : serverPins.entrySet()) {
                String np = normPeer(e.getKey());
                if (!np.isEmpty() && e.getValue() != null) normalized.put(np, e.getValue());
            }
            Set<String> peers = new HashSet<>(localPeers(ctx));
            peers.addAll(normalized.keySet());
            for (String peer : peers) {
                if (prefs.getBoolean(dirtyKey(peer), false)) continue;
                List<String> server = normalized.get(peer);
                List<String> target = new ArrayList<>();
                if (server != null) {
                    for (String id : server) {
                        if (id != null && !id.isEmpty() && !target.contains(id)) target.add(id);
                    }
                }
                List<String> cur = listLocked(prefs, peer);
                if (cur.equals(target)) continue;
                int nextVer = prefs.getInt(verKey(peer), 0) + 1;
                SharedPreferences.Editor ed = prefs.edit().putInt(verKey(peer), nextVer);
                if (target.isEmpty()) {
                    ed.remove(key(peer));
                } else {
                    JSONArray a = new JSONArray();
                    for (String id : target) a.put(id);
                    ed.putString(key(peer), a.toString());
                }
                ed.apply();
                changed = true;
            }
        }
        if (changed) notifyListeners();
    }
}
