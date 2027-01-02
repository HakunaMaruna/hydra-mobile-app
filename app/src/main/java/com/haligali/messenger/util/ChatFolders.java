package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Lightweight folder/archive/favorites storage (SharedPreferences) to avoid Room schema bumps.
 * Folders are simple named buckets; a chat can belong to one folder (or none).
 */
public final class ChatFolders {
    private static final String PREF = "chat_folders";
    private static final String K_FOLDERS = "folders_json"; // ["Работа","Друзья"]
    private static final String K_ASSIGN = "assign_json";   // {"peer":"folder"}
    private static final String K_ARCHIVED = "archived_json"; // ["peer1"]
    private static final String K_FAVORITES = "fav_json";   // ["msgId"]
    private static final String K_FAV_META = "fav_meta_json"; // {"msgId":{peer,title,preview,ts}}
    private static final String K_ENABLED = "folders_enabled";

    public static final String ALL = "__all__";

    private ChatFolders() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(@NonNull Context ctx) { return sp(ctx).getBoolean(K_ENABLED, false); }
    public static void setEnabled(@NonNull Context ctx, boolean v) { sp(ctx).edit().putBoolean(K_ENABLED, v).apply(); }

    @NonNull public static List<String> folders(@NonNull Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(K_FOLDERS, "[]"));
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "").trim();
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static void saveFolders(@NonNull Context ctx, @NonNull List<String> folders) {
        JSONArray a = new JSONArray();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String f : folders) {
            if (f == null) continue;
            String t = f.trim();
            if (t.isEmpty() || t.equals("Все чаты")) continue;
            if (seen.add(t)) a.put(t);
        }
        sp(ctx).edit().putString(K_FOLDERS, a.toString()).apply();
    }

    public static void addFolder(@NonNull Context ctx, @Nullable String name) {
        List<String> f = folders(ctx);
        String t = name == null ? "" : name.trim();
        if (t.isEmpty()) return;
        if (!f.contains(t)) { f.add(t); saveFolders(ctx, f); }
    }

    public static void removeFolder(@NonNull Context ctx, @NonNull String name) {
        List<String> f = folders(ctx);
        f.remove(name);
        saveFolders(ctx, f);
        // clear assignments to removed folder
        try {
            JSONObject o = new JSONObject(sp(ctx).getString(K_ASSIGN, "{}"));
            JSONArray keys = o.names();
            if (keys != null) {
                List<String> rm = new ArrayList<>();
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i);
                    if (name.equals(o.optString(k))) rm.add(k);
                }
                for (String k : rm) o.remove(k);
                sp(ctx).edit().putString(K_ASSIGN, o.toString()).apply();
            }
        } catch (Throwable ignored) {}
    }

    public static void assign(@NonNull Context ctx, @Nullable String peer, @Nullable String folderOrNull) {
        if (peer == null) return;
        try {
            JSONObject o = new JSONObject(sp(ctx).getString(K_ASSIGN, "{}"));
            if (folderOrNull == null || folderOrNull.trim().isEmpty() || ALL.equals(folderOrNull)) o.remove(peer);
            else o.put(peer, folderOrNull.trim());
            sp(ctx).edit().putString(K_ASSIGN, o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    @Nullable public static String folderOf(@NonNull Context ctx, @Nullable String peer) {
        if (peer == null) return null;
        try {
            JSONObject o = new JSONObject(sp(ctx).getString(K_ASSIGN, "{}"));
            String v = o.optString(peer, null);
            return (v == null || v.isEmpty()) ? null : v;
        } catch (Throwable ignored) { return null; }
    }

    /** Legacy peer -> folder-name map, parsed once (used by the v2 migration). */
    @NonNull public static java.util.Map<String, String> assignments(@NonNull Context ctx) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try {
            JSONObject o = new JSONObject(sp(ctx).getString(K_ASSIGN, "{}"));
            JSONArray keys = o.names();
            if (keys != null) {
                for (int i = 0; i < keys.length(); i++) {
                    String k = keys.optString(i);
                    String v = o.optString(k, "");
                    if (k != null && !k.isEmpty() && !v.isEmpty()) out.put(k, v);
                }
            }
        } catch (org.json.JSONException | RuntimeException e) {
            DiagLog.w("FOLDERS", "legacy assignments parse failed: " + e);
        }
        return out;
    }

    public static boolean isArchived(@NonNull Context ctx, @NonNull String peer) {
        return setContains(ctx, K_ARCHIVED, peer);
    }
    public static void setArchived(@NonNull Context ctx, @NonNull String peer, boolean v) {
        setToggle(ctx, K_ARCHIVED, peer, v);
        syncDirty(ctx);
    }

    /** Peers of archived chats (order preserved, deduped). */
    @NonNull public static List<String> archivedPeers(@NonNull Context ctx) {
        return readStringList(sp(ctx).getString(K_ARCHIVED, "[]"));
    }

    /** Raw archive replacement from a server snapshot (does not mark dirty). */
    public static void replaceArchived(@NonNull Context ctx, @NonNull List<String> peers) {
        JSONArray b = new JSONArray();
        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (String p : peers) {
            String n = ChatFolder.normPeer(p);
            if (n.isEmpty() || !seen.add(n)) continue;
            if (b.length() >= 1000) break;
            b.put(n);
        }
        sp(ctx).edit().putString(K_ARCHIVED, b.toString()).apply();
    }

    public static boolean isFavorite(@NonNull Context ctx, @NonNull String msgId) { return setContains(ctx, K_FAVORITES, msgId); }

    /** Ids of all messages marked as favorite (newest first is up to the caller). */
    @NonNull public static List<String> favoriteIds(@NonNull Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(K_FAVORITES, "[]"));
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (!s.isEmpty() && !out.contains(s)) out.add(s);
            }
        } catch (Throwable ignored) {}
        return out;
    }
    public static void toggleFavorite(@NonNull Context ctx, @NonNull String msgId) {
        setToggle(ctx, K_FAVORITES, msgId, !isFavorite(ctx, msgId));
        syncDirty(ctx);
    }

    /** Favorites with origin metadata, sanitised for the server (only valid peers). */
    @NonNull public static JSONArray favoritesJson(@NonNull Context ctx) {
        JSONArray out = new JSONArray();
        for (String id : favoriteIds(ctx)) {
            String[] meta = favoriteMeta(ctx, id);
            if (meta == null) continue;
            String peer = ChatFolder.normPeer(meta[0]);
            if (!ChatFolder.isValidPeer(peer)) continue;
            try {
                out.put(new JSONObject()
                        .put("id", id)
                        .put("peer", peer)
                        .put("title", cleanField(meta[1], 200))
                        .put("preview", cleanField(meta[2], 300))
                        .put("ts", Math.max(0L, parseLong(meta[3]))));
            } catch (org.json.JSONException e) {
                DiagLog.w("FOLDERS", "favorite serialize failed: " + e);
            }
            if (out.length() >= 1000) break;
        }
        return out;
    }

    /** Raw favorites replacement from a server snapshot (does not mark dirty). */
    public static void replaceFavorites(@NonNull Context ctx, @NonNull JSONArray items) {
        JSONArray ids = new JSONArray();
        JSONObject metas = new JSONObject();
        try {
            for (int i = 0; i < items.length() && i < 1000; i++) {
                JSONObject o = items.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                String peer = ChatFolder.normPeer(o.optString("peer", ""));
                if (id.isEmpty() || id.length() > 128 || !ChatFolder.isValidPeer(peer)) continue;
                JSONObject m = new JSONObject();
                m.put("peer", peer);
                m.put("title", cleanField(o.optString("title", ""), 200));
                m.put("preview", cleanField(o.optString("preview", ""), 300));
                m.put("ts", Math.max(0L, o.optLong("ts", 0L)));
                ids.put(id);
                metas.put(id, m);
            }
        } catch (org.json.JSONException e) {
            DiagLog.w("FOLDERS", "favorite parse failed: " + e);
        }
        sp(ctx).edit().putString(K_FAVORITES, ids.toString())
                .putString(K_FAV_META, metas.toString()).apply();
    }

    private static String cleanField(String raw, int maxLen) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            sb.append(c < 32 || c == 127 ? ' ' : c);
        }
        return sb.toString().trim();
    }

    private static long parseLong(String v) {
        try { return Long.parseLong(v); } catch (NumberFormatException e) { return 0L; }
    }

    private static List<String> readStringList(String json) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < a.length(); i++) {
                String v = a.optString(i, "");
                if (!v.isEmpty() && !out.contains(v)) out.add(v);
            }
        } catch (org.json.JSONException e) {
            DiagLog.w("FOLDERS", "list parse failed: " + e);
        }
        return out;
    }

    private static void syncDirty(Context ctx) {
        FoldersStore.markDirty(ctx);
        FoldersSync.pushAsync(ctx);
    }

    /** Origin info for a bookmark so the favorites screen can jump back to the chat. */
    public static void saveFavoriteMeta(@NonNull Context ctx, @Nullable String msgId, @Nullable String peer, @Nullable String title,
                                        @Nullable String preview, long ts) {
        if (msgId == null || msgId.isEmpty()) return;
        try {
            JSONObject all = new JSONObject(sp(ctx).getString(K_FAV_META, "{}"));
            JSONObject o = new JSONObject();
            o.put("peer", peer == null ? "" : peer);
            o.put("title", title == null ? "" : title);
            String p = preview == null ? "" : preview;
            if (p.length() > 300) p = p.substring(0, 300) + "…";
            o.put("preview", p);
            o.put("ts", ts);
            all.put(msgId, o);
            sp(ctx).edit().putString(K_FAV_META, all.toString()).apply();
            syncDirty(ctx);
        } catch (Throwable ignored) {}
    }

    public static void removeFavoriteMeta(@NonNull Context ctx, @Nullable String msgId) {
        if (msgId == null || msgId.isEmpty()) return;
        try {
            JSONObject all = new JSONObject(sp(ctx).getString(K_FAV_META, "{}"));
            if (all.has(msgId)) {
                all.remove(msgId);
                sp(ctx).edit().putString(K_FAV_META, all.toString()).apply();
                syncDirty(ctx);
            }
        } catch (Throwable ignored) {}
    }

    /** Returns {peer, title, preview, ts} or null when not stored. */
    @Nullable public static String[] favoriteMeta(@NonNull Context ctx, @Nullable String msgId) {
        if (msgId == null || msgId.isEmpty()) return null;
        try {
            JSONObject all = new JSONObject(sp(ctx).getString(K_FAV_META, "{}"));
            JSONObject o = all.optJSONObject(msgId);
            if (o == null) return null;
            return new String[]{o.optString("peer", ""), o.optString("title", ""),
                    o.optString("preview", ""), Long.toString(o.optLong("ts", 0))};
        } catch (Throwable ignored) { return null; }
    }

    private static boolean setContains(Context ctx, String key, String value) {
        if (value == null) return false;
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) if (value.equals(a.optString(i))) return true;
        } catch (Throwable ignored) {}
        return false;
    }
    private static void setToggle(Context ctx, String key, String value, boolean on) {
        if (value == null) return;
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(key, "[]"));
            ArrayList<String> out = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i);
                if (s != null && !s.isEmpty() && !s.equals(value)) out.add(s);
            }
            if (on) out.add(value);
            JSONArray b = new JSONArray();
            for (String s : out) b.put(s);
            sp(ctx).edit().putString(key, b.toString()).apply();
        } catch (Throwable ignored) {}
    }
}
