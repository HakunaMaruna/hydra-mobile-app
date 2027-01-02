package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Local store for user chat folders (Telegram-style).
 *
 * Keeps the authoritative local snapshot plus a revision counter used by
 * {@link FoldersSync} for cross-device sync. On first run it migrates the
 * legacy local-only folders from {@link ChatFolders} (SharedPreferences
 * "chat_folders"): each legacy name becomes a folder whose explicit chats are
 * the chats previously assigned to it, so no user data is lost.
 */
public final class FoldersStore {
    private static final String PREF = "chat_folders_v2";
    private static final String K_LIST = "folders_json";
    private static final String K_REV = "rev";
    private static final String K_DIRTY = "dirty";
    private static final String K_ACTIVE = "active_id";
    private static final String K_MIGRATED = "migrated_v1";
    private static final String K_STAMP = "local_stamp";
    private static final String K_CONFLICT = "conflict_pending";
    private static final String K_DELETED = "deleted_ids";

    /** Built-in tab id for the archive. Never stored as a user folder. */
    public static final String ARCHIVE_ID = "__archive__";

    private FoldersStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** Loads folders, performing the one-time legacy migration on first call. */
    @NonNull
    public static List<ChatFolder> list(@NonNull Context ctx) {
        SharedPreferences p = sp(ctx);
        if (!p.getBoolean(K_MIGRATED, false)) {
            migrateLegacy(ctx, p);
        }
        return parse(p.getString(K_LIST, "[]"));
    }

    private static void migrateLegacy(Context ctx, SharedPreferences p) {
        List<ChatFolder> migrated = new ArrayList<>();
        try {
            List<String> names = ChatFolders.folders(ctx);
            for (int i = 0; i < names.size() && i < ChatFolder.MAX_FOLDERS; i++) {
                String legacyName = ChatFolder.cleanName(names.get(i));
                if (legacyName == null) continue;
                List<String> chats = new ArrayList<>();
                // Read the legacy assignment map once instead of parsing it per chat.
                java.util.Map<String, String> assign = ChatFolders.assignments(ctx);
                for (java.util.Map.Entry<String, String> e : assign.entrySet()) {
                    if (names.get(i).equals(e.getValue()) && e.getKey() != null) chats.add(e.getKey());
                }
                String id = "legacy-" + (i + 1);
                migrated.add(new ChatFolder(id, legacyName, "", ChatFolder.DEFAULT_COLOR,
                        null, false, false, chats, null));
            }
        } catch (RuntimeException e) {
            // A corrupt legacy store must not block the new folder system.
            DiagLog.w("FOLDERS", "legacy migration failed: " + e);
        }
        boolean hasLocalData = !migrated.isEmpty();
        if (!hasLocalData) {
            try {
                hasLocalData = !ChatFolders.archivedPeers(ctx).isEmpty()
                        || !ChatFolders.favoriteIds(ctx).isEmpty();
            } catch (RuntimeException e) {
                DiagLog.w("FOLDERS", "legacy archive/favorites check failed: " + e);
            }
        }
        p.edit().putString(K_LIST, toJson(migrated)).putBoolean(K_MIGRATED, true)
                // Migrated local folders/archive/favorites must be uploaded so other devices get them.
                .putBoolean(K_DIRTY, hasLocalData).apply();
    }

    @Nullable
    public static ChatFolder get(@NonNull Context ctx, @Nullable String id) {
        if (id == null) return null;
        for (ChatFolder f : list(ctx)) if (f.id.equals(id)) return f;
        return null;
    }

    /** Saves all folders (replacing the list); marks the store dirty for sync. */
    public static void saveAll(@NonNull Context ctx, @NonNull List<ChatFolder> folders) {
        // Ensure migration already ran so we never overwrite legacy folders.
        list(ctx);
        SharedPreferences p = sp(ctx);
        p.edit().putString(K_LIST, toJson(folders)).putBoolean(K_DIRTY, true)
                .putLong(K_STAMP, p.getLong(K_STAMP, 0L) + 1L).apply();
    }

    /**
     * Monotonic counter of local mutations. Sync remembers it before a network
     * round-trip and skips applying the server snapshot when it changed in the
     * meantime, so an edit made during an in-flight push is never overwritten.
     */
    public static long stamp(@NonNull Context ctx) {
        return sp(ctx).getLong(K_STAMP, 0L);
    }

    /** Schedules a user-visible "folders changed on another device" notice. */
    public static void markConflict(@NonNull Context ctx) {
        sp(ctx).edit().putBoolean(K_CONFLICT, true).apply();
    }

    /** True once after a sync rebase resolved a concurrent-edit conflict. */
    public static boolean consumeConflict(@NonNull Context ctx) {
        SharedPreferences p = sp(ctx);
        boolean had = p.getBoolean(K_CONFLICT, false);
        if (had) p.edit().putBoolean(K_CONFLICT, false).apply();
        return had;
    }

    /**
     * Rebase result: store the merged list and the fresh server base revision,
     * keeping the store dirty so the merged snapshot is pushed on the next pass.
     */
    public static void applyRebased(@NonNull Context ctx, @NonNull List<ChatFolder> folders, int rev) {
        list(ctx);
        SharedPreferences p = sp(ctx);
        p.edit().putString(K_LIST, toJson(folders)).putInt(K_REV, Math.max(0, rev))
                .putBoolean(K_DIRTY, true)
                .putLong(K_STAMP, p.getLong(K_STAMP, 0L) + 1L).apply();
    }

    /** Inserts or replaces one folder by id, keeping its position when present. */
    public static boolean upsert(@NonNull Context ctx, @NonNull ChatFolder folder) {
        List<ChatFolder> all = new ArrayList<>(list(ctx));
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).id.equals(folder.id)) {
                all.set(i, folder);
                saveAll(ctx, all);
                return true;
            }
        }
        if (all.size() >= ChatFolder.MAX_FOLDERS) return false;
        all.add(folder);
        saveAll(ctx, all);
        return true;
    }

    public static void remove(@NonNull Context ctx, @NonNull String id) {
        List<ChatFolder> all = new ArrayList<>(list(ctx));
        boolean changed = false;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).id.equals(id)) { all.remove(i); changed = true; }
        }
        if (changed) {
            addPendingDeleted(ctx, id);
            saveAll(ctx, all);
        }
        if (id.equals(activeId(ctx))) setActive(ctx, null);
    }

    /** Ids deleted locally since the last successful sync (tombstones sent to the server). */
    @NonNull
    public static List<String> pendingDeleted(@NonNull Context ctx) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(K_DELETED, "[]"));
            for (int i = 0; i < a.length() && out.size() < 100; i++) {
                String id = a.optString(i, "");
                if (!id.isEmpty() && !out.contains(id)) out.add(id);
            }
        } catch (org.json.JSONException e) {
            DiagLog.w("FOLDERS", "pending deleted parse failed: " + e);
        }
        return out;
    }

    private static void addPendingDeleted(@NonNull Context ctx, @NonNull String id) {
        List<String> cur = pendingDeleted(ctx);
        if (!cur.contains(id)) cur.add(id);
        while (cur.size() > 100) cur.remove(0);
        sp(ctx).edit().putString(K_DELETED, new JSONArray(cur).toString()).apply();
    }

    public static void clearPendingDeleted(@NonNull Context ctx) {
        sp(ctx).edit().putString(K_DELETED, "[]").apply();
    }

    /** Moves a folder one position up (-1) or down (+1). Returns true when moved. */
    public static boolean move(@NonNull Context ctx, @NonNull String id, int delta) {
        List<ChatFolder> all = new ArrayList<>(list(ctx));
        int idx = -1;
        for (int i = 0; i < all.size(); i++) if (all.get(i).id.equals(id)) { idx = i; break; }
        int to = idx + delta;
        if (idx < 0 || to < 0 || to >= all.size()) return false;
        ChatFolder f = all.remove(idx);
        all.add(to, f);
        saveAll(ctx, all);
        return true;
    }

    /** True when a folder with this name already exists (case-insensitive, ignoring {@code exceptId}). */
    public static boolean nameTaken(@NonNull Context ctx, @NonNull String name, @Nullable String exceptId) {
        String n = name.trim().toLowerCase(java.util.Locale.ROOT);
        for (ChatFolder f : list(ctx)) {
            if (exceptId != null && f.id.equals(exceptId)) continue;
            if (f.name.toLowerCase(java.util.Locale.ROOT).equals(n)) return true;
        }
        return false;
    }

    @Nullable
    public static String activeId(@NonNull Context ctx) {
        String v = sp(ctx).getString(K_ACTIVE, null);
        return v == null || v.isEmpty() ? null : v;
    }

    public static void setActive(@NonNull Context ctx, @Nullable String id) {
        sp(ctx).edit().putString(K_ACTIVE, id == null ? "" : id).apply();
    }

    /** Folders where this chat is explicitly included. */
    @NonNull
    public static List<ChatFolder> foldersContaining(@NonNull Context ctx, @Nullable String peer) {
        List<ChatFolder> out = new ArrayList<>();
        for (ChatFolder f : list(ctx)) if (f.includesExplicitly(peer)) out.add(f);
        return out;
    }

    /** Toggles explicit membership of a chat in a folder. Returns updated folder or null. */
    @Nullable
    public static ChatFolder setChatIncluded(@NonNull Context ctx, @NonNull String folderId,
                                             @Nullable String peer, boolean included) {
        ChatFolder f = get(ctx, folderId);
        if (f == null) return null;
        ChatFolder updated = f.withChatIncluded(peer == null ? "" : peer, included);
        upsert(ctx, updated);
        return updated;
    }

    public static boolean isDirty(@NonNull Context ctx) {
        list(ctx);
        return sp(ctx).getBoolean(K_DIRTY, false);
    }

    public static void markDirty(@NonNull Context ctx) {
        sp(ctx).edit().putBoolean(K_DIRTY, true).apply();
    }

    public static void clearDirty(@NonNull Context ctx) {
        sp(ctx).edit().putBoolean(K_DIRTY, false).apply();
    }

    public static int rev(@NonNull Context ctx) {
        list(ctx);
        return sp(ctx).getInt(K_REV, 0);
    }

    public static void setRev(@NonNull Context ctx, int rev) {
        sp(ctx).edit().putInt(K_REV, Math.max(0, rev)).apply();
    }

    /** Applies a server snapshot (server is the source of truth on sync). */
    public static void applyServer(@NonNull Context ctx, @NonNull List<ChatFolder> folders, int rev) {
        // Mark migrated first so apply never triggers a legacy re-import.
        list(ctx);
        sp(ctx).edit().putString(K_LIST, toJson(folders)).putInt(K_REV, Math.max(0, rev))
                .putBoolean(K_DIRTY, false).putString(K_DELETED, "[]").apply();
        String active = activeId(ctx);
        if (active != null) {
            boolean found = false;
            for (ChatFolder f : folders) if (f.id.equals(active)) { found = true; break; }
            if (!found) setActive(ctx, null);
        }
    }

    @NonNull
    public static String toJson(@NonNull List<ChatFolder> folders) {
        JSONArray a = new JSONArray();
        for (ChatFolder f : folders) a.put(f.toJson());
        return a.toString();
    }

    @NonNull
    public static List<ChatFolder> parse(@Nullable String json) {
        List<ChatFolder> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(json == null ? "[]" : json);
            for (int i = 0; i < a.length() && out.size() < ChatFolder.MAX_FOLDERS; i++) {
                ChatFolder f = ChatFolder.fromJson(a.optJSONObject(i));
                if (f == null) continue;
                boolean dup = false;
                for (ChatFolder e : out) if (e.id.equals(f.id)) { dup = true; break; }
                if (!dup) out.add(f);
            }
        } catch (org.json.JSONException | RuntimeException e) {
            DiagLog.w("FOLDERS", "parse failed: " + e);
        }
        return out;
    }
}
