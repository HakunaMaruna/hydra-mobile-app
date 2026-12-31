package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/** Per-channel optional settings kept in HG preferences; server enforces permissions. */
public final class ChannelSettings {
    private static final String PREFS = "hg_channels";
    private ChannelSettings() {}

    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static String k(String peer, String key) { return (peer == null ? "" : peer) + "|" + key; }

    /** Last catalog sync point for the delta request {@code ?since=} (0 = never). */
    public static long catalogSince(@NonNull Context ctx) { return sp(ctx).getLong("catalog_since", 0L); }

    public static void setCatalogSince(@NonNull Context ctx, long ms) {
        if (ms <= 0L) return;
        if (ms > sp(ctx).getLong("catalog_since", 0L)) {
            sp(ctx).edit().putLong("catalog_since", ms).apply();
        }
    }

    /** Server version of a catalog room; empty when the room was never seen. */
    @NonNull public static String catalogVersion(@NonNull Context ctx, @Nullable String peer) {
        return sp(ctx).getString("catalog_v|" + (peer == null ? "" : peer), "");
    }

    public static void setCatalogVersion(@NonNull Context ctx, @Nullable String peer, @Nullable String version) {
        if (peer == null || version == null || version.isEmpty()) return;
        sp(ctx).edit().putString("catalog_v|" + peer, version).apply();
    }

    /** Public deeplink alias (@name) overriding the room localpart. Empty = localpart. */
    @NonNull public static String alias(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getString(k(peer, "alias"), ""); }
    public static long aliasChangedAt(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getLong(k(peer, "alias_ts"), 0L); }
    public static void setAlias(@NonNull Context ctx, @NonNull String peer, @Nullable String alias, long changedAtMs) {
        sp(ctx).edit()
                .putString(k(peer, "alias"), alias == null ? "" : alias)
                .putLong(k(peer, "alias_ts"), changedAtMs)
                .apply();
    }
    /** True if the user dismissed the OMEMO warning overlay for this channel. */
    public static boolean isWarningOverlayDismissed(@NonNull Context ctx, @NonNull String peer) {
        return sp(ctx).getBoolean(k(peer, "omemo_warning_overlay_dismissed"), false);
    }

    public static void setWarningOverlayDismissed(@NonNull Context ctx, @NonNull String peer, boolean dismissed) {
        sp(ctx).edit().putBoolean(k(peer, "omemo_warning_overlay_dismissed"), dismissed).apply();
    }

    /** True if another room already claims this alias locally. */
    public static boolean aliasTakenByOther(@NonNull Context ctx, @Nullable String candidate, @Nullable String exceptPeer) {
        if (candidate == null || candidate.isEmpty()) return false;
        for (java.util.Map.Entry<String, ?> e : sp(ctx).getAll().entrySet()) {
            if (!e.getKey().endsWith("|alias")) continue;
            String owner = e.getKey().substring(0, e.getKey().length() - "|alias".length());
            if (exceptPeer != null && exceptPeer.equals(owner)) continue;
            if (candidate.equalsIgnoreCase(String.valueOf(e.getValue()))) return true;
        }
        return false;
    }

    /** Comments are opt-in per channel: the owner/admin enables them in channel settings. */
    public static boolean commentsEnabled(@NonNull Context ctx, @Nullable String peer) {
        // Imported Telegram bridge rooms are ordinary groups, not channels.
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) return false;
        return sp(ctx).getBoolean(k(peer, "comments"), false);
    }
    /**
     * True when comments may be shown for this channel.
     * Locally enabled comments always win. For an open channel comments may exist
     * on the server even when the local flag is still unknown, so discovery can
     * confirm them. For a private (invite-only) channel only a member may see
     * comments.
     */
    public static boolean commentsMayShow(@Nullable Context ctx, @Nullable String peer) {
        if (peer == null || ctx == null) return false;
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) return false;
        if (commentsEnabled(ctx, peer)) return true;
        if (commentsExplicitlyDisabled(ctx, peer)) return false;
        // Private channel: comments are for members only.
        if (inviteOnly(ctx, peer) && !isMember(ctx, peer)) return false;
        // Open channel: the discussion room may exist server-side; probe it.
        return true;
    }
    /** True when the toggle was ever set on this device (distinguishes explicit OFF from no record). */
    public static boolean hasCommentsSetting(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).contains(k(peer, "comments")); }
    /** Server/event time of the latest comments observation (0 = legacy/unknown). */
    public static long commentsChangedAt(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getLong(k(peer, "comments_ts"), 0L); }
    /** Timestamp of an actual owner/admin comments switch (not an old channel post's metadata). */
    public static long commentsConfigChangedAt(@NonNull Context ctx, @NonNull String peer) {
        return sp(ctx).getLong(k(peer, "comments_config_ts"), 0L);
    }
    /** True when the latest authoritative switch is OFF and no newer post metadata supersedes it. */
    public static boolean commentsExplicitlyDisabled(@NonNull Context ctx, @NonNull String peer) {
        SharedPreferences p = sp(ctx);
        long configTs = p.getLong(k(peer, "comments_config_ts"), 0L);
        long stateTs = p.getLong(k(peer, "comments_ts"), 0L);
        return configTs > 0L && configTs >= stateTs
                && !p.getBoolean(k(peer, "comments_config_on"), false);
    }
    public static void setCommentsEnabled(@NonNull Context ctx, @NonNull String peer, boolean on) { setCommentsEnabled(ctx, peer, on, 0L); }
    /**
     * Apply a comments switch only when it is newer than the stored one.
     * Posts and COMMENTCFG events can arrive out of order (live vs MAM archive):
     * an old post carrying enabled=0 must never override a later toggle.
     * changedAtMs &lt;= 0 marks an untimestamped observation (legacy probe) that
     * only fills state when no timestamped switch is stored yet.
     */
    public static synchronized void setCommentsEnabled(@Nullable Context ctx, @Nullable String peer, boolean on, long changedAtMs) {
        if (ctx == null || peer == null) return;
        SharedPreferences p = sp(ctx);
        long prev = p.getLong(k(peer, "comments_ts"), 0L);
        if (changedAtMs <= 0L) {
            if (prev > 0L) return;
            p.edit().putBoolean(k(peer, "comments"), on).apply();
            return;
        }
        if (prev > 0L && changedAtMs < prev) return;
        p.edit()
                .putBoolean(k(peer, "comments"), on)
                .putLong(k(peer, "comments_ts"), changedAtMs)
                .apply();
    }

    /** Record a server-confirmed owner/admin comments switch separately from per-post metadata. */
    public static synchronized void setCommentsEnabledFromConfig(@Nullable Context ctx, @Nullable String peer,
                                                                  boolean on, long changedAtMs) {
        if (ctx == null || peer == null) return;
        setCommentsEnabled(ctx, peer, on, changedAtMs);
        if (changedAtMs <= 0L) return;
        SharedPreferences p = sp(ctx);
        long previous = p.getLong(k(peer, "comments_config_ts"), 0L);
        if (changedAtMs < previous) return;
        p.edit()
                .putBoolean(k(peer, "comments_config_on"), on)
                .putLong(k(peer, "comments_config_ts"), changedAtMs)
                .apply();
    }

    /**
     * Deterministic discussion room for a channel: the moderated channel room is
     * read-only for subscribers, so comments live in an unmoderated sibling room
     * whose localpart is {@code <channel>_comments}. Pure string helper (no prefs).
     */
    @NonNull public static String discussionJid(@Nullable String peer) {
        if (peer == null) return "";
        String bare = peer.trim();
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        int at = bare.indexOf('@');
        if (at <= 0 || at >= bare.length() - 1) return bare;
        String local = bare.substring(0, at);
        String domain = bare.substring(at + 1);
        if (local.endsWith("_comments")) return bare;
        return local + "_comments@" + domain;
    }

    public static boolean isDiscussionJid(@Nullable String peer) {
        if (peer == null) return false;
        String bare = peer.trim();
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        int at = bare.indexOf('@');
        if (at <= 0) return false;
        String local = bare.substring(0, at);
        String domain = bare.substring(at + 1).toLowerCase(java.util.Locale.ROOT);
        return local.endsWith("_comments") && domain.startsWith("conference.");
    }

    public static boolean viewsEnabled(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "views"), true); }
    public static void setViewsEnabled(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "views"), on).apply(); }

    public static boolean encrypted(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "encrypted"), false); }
    public static void setEncrypted(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "encrypted"), on).apply(); }

    /** Direct-chat end-to-end encryption. Always on: a chat is always protected. */
    public static boolean chatEncryption(@NonNull Context ctx, @NonNull String peer) { return true; }
    public static void setChatEncryption(@NonNull Context ctx, @NonNull String peer, boolean on) { /* no-op: encryption cannot be turned off */ }

    public static boolean inviteOnly(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "inviteOnly"), false); }
    public static void setInviteOnly(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "inviteOnly"), on).apply(); }

    /** Published in the catalog (default on). Maps to muc publicroom server-side. */
    public static boolean published(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "published"), true); }
    public static void setPublished(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "published"), on).apply(); }

    /** True when this account has joined the room (member, admin or owner). */
    public static boolean isMember(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "member"), false); }
    public static void setMember(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "member"), on).apply(); }

    /** Group chats: only admins may post (room moderation on). Bridge groups are always open. */
    public static boolean adminsOnly(@NonNull Context ctx, @NonNull String peer) {
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) return false;
        return sp(ctx).getBoolean(k(peer, "adminsOnly"), false);
    }
    public static void setAdminsOnly(@NonNull Context ctx, @NonNull String peer, boolean on) {
        boolean effective = on && !com.haligali.messenger.data.ChatStore.isBridgePeer(peer);
        sp(ctx).edit().putBoolean(k(peer, "adminsOnly"), effective).apply();
    }

    public static boolean muted(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "muted"), false); }
    public static void setMuted(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "muted"), on).apply(); }

    @NonNull public static String username(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getString(k(peer, "username"), ""); }
    public static void setUsername(@NonNull Context ctx, @NonNull String peer, @Nullable String username) { sp(ctx).edit().putString(k(peer, "username"), username == null ? "" : username).apply(); }

    @NonNull public static String description(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getString(k(peer, "description"), ""); }
    public static void setDescription(@NonNull Context ctx, @NonNull String peer, @Nullable String description) { sp(ctx).edit().putString(k(peer, "description"), description == null ? "" : description).apply(); }

    /**
     * Discovery tags for a channel/group, mirrored locally so search works
     * offline and for rooms the panel does not list. The panel copy (see
     * RoomTagsSync) is authoritative for other users' catalogs; this local
     * mirror is the fallback and the editor's working copy.
     */
    @NonNull public static java.util.List<String> tags(@NonNull Context ctx, @NonNull String peer) {
        return SearchTokens.parseTagInput(sp(ctx).getString(k(peer, "tags"), ""));
    }
    public static void setTags(@NonNull Context ctx, @NonNull String peer, @Nullable java.util.List<String> tags) {
        sp(ctx).edit().putString(k(peer, "tags"),
                SearchTokens.joinTags(tags == null ? java.util.Collections.<String>emptyList() : tags)).apply();
    }

    // ---- panel catalog cache (tags + subscriber counts) ----
    // public_rooms is delta-synced (?since=), so a room the user has not
    // changed may not come back in later responses. Cache per room JID and
    // re-apply it to every catalog render instead of relying on one response.
    private static final String PANEL_CACHE_KEY = "panel_rooms_cache";
    private static final Object PANEL_CACHE_LOCK = new Object();

    private static String panelKey(@Nullable String peer) {
        String v = peer == null ? "" : peer.trim().toLowerCase(java.util.Locale.ROOT);
        int slash = v.indexOf('/');
        return slash >= 0 ? v.substring(0, slash) : v;
    }

    private static org.json.JSONObject loadPanelCache(Context ctx) {
        try {
            String raw = sp(ctx).getString(PANEL_CACHE_KEY, "");
            if (raw == null || raw.isEmpty()) return new org.json.JSONObject();
            return new org.json.JSONObject(raw);
        } catch (Throwable t) {
            return new org.json.JSONObject();
        }
    }

    public static boolean panelCacheSeeded(@NonNull Context ctx) {
        return sp(ctx).getBoolean("panel_cache_seeded", false);
    }

    public static void setPanelCacheSeeded(@NonNull Context ctx, boolean seeded) {
        sp(ctx).edit().putBoolean("panel_cache_seeded", seeded).apply();
    }

    @NonNull public static java.util.List<String> panelTags(@NonNull Context ctx, @Nullable String peer) {
        synchronized (PANEL_CACHE_LOCK) {
            try {
                org.json.JSONObject e = loadPanelCache(ctx).optJSONObject(panelKey(peer));
                if (e == null) return java.util.Collections.emptyList();
                org.json.JSONArray arr = e.optJSONArray("tags");
                if (arr == null) return java.util.Collections.emptyList();
                java.util.List<String> raw = new java.util.ArrayList<>();
                for (int i = 0; i < arr.length(); i++) raw.add(arr.optString(i, ""));
                return SearchTokens.normalizeTags(raw);
            } catch (Throwable t) {
                return java.util.Collections.emptyList();
            }
        }
    }

    /** Cached subscriber count, or -1 when the panel has not reported one. */
    public static int panelSubscribers(@NonNull Context ctx, @Nullable String peer) {
        synchronized (PANEL_CACHE_LOCK) {
            try {
                org.json.JSONObject e = loadPanelCache(ctx).optJSONObject(panelKey(peer));
                if (e == null || !e.has("subscribers")) return -1;
                return Math.max(0, e.optInt("subscribers", -1));
            } catch (Throwable t) {
                return -1;
            }
        }
    }

    /** Merge one room from a panel response into the local catalog cache. */
    public static void mergePanelRoom(@NonNull Context ctx, @Nullable String peer,
                                      @Nullable java.util.List<String> tags, boolean hasTags,
                                      int subscribers, boolean hasSubscribers) {
        String key = panelKey(peer);
        if (key.isEmpty()) return;
        synchronized (PANEL_CACHE_LOCK) {
            try {
                org.json.JSONObject all = loadPanelCache(ctx);
                org.json.JSONObject e = all.optJSONObject(key);
                if (e == null) e = new org.json.JSONObject();
                if (hasTags) {
                    org.json.JSONArray arr = new org.json.JSONArray();
                    for (String tag : SearchTokens.normalizeTags(tags)) arr.put(tag);
                    e.put("tags", arr);
                }
                if (hasSubscribers) e.put("subscribers", Math.max(0, subscribers));
                e.put("updatedAt", System.currentTimeMillis());
                all.put(key, e);
                sp(ctx).edit().putString(PANEL_CACHE_KEY, all.toString()).commit();
            } catch (Throwable t) {}
        }
    }

    @NonNull public static String inviteLink(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getString(k(peer, "invite"), ""); }
    public static void setInviteLink(@NonNull Context ctx, @NonNull String peer, @Nullable String invite) { sp(ctx).edit().putString(k(peer, "invite"), invite == null ? "" : invite).apply(); }

    public static boolean signatureEnabled(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "signature"), false); }
    public static void setSignatureEnabled(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "signature"), on).apply(); }

    public static boolean protectedChannel(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getBoolean(k(peer, "protected"), false); }
    public static void setProtectedChannel(@NonNull Context ctx, @NonNull String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "protected"), on).apply(); }

    public static int autoDeleteSeconds(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getInt(k(peer, "autoDelete"), 0); }
    public static void setAutoDeleteSeconds(@NonNull Context ctx, @NonNull String peer, int seconds) { sp(ctx).edit().putInt(k(peer, "autoDelete"), seconds).apply(); }

    @NonNull public static String avatar(@NonNull Context ctx, @NonNull String peer) { return sp(ctx).getString(k(peer, "avatar"), ""); }
    public static void setAvatar(@NonNull Context ctx, @NonNull String peer, @Nullable String avatarUri) { sp(ctx).edit().putString(k(peer, "avatar"), avatarUri == null ? "" : avatarUri).apply(); }

    // ---- Slow mode (groups) ----
    /** Seconds a non-admin member must wait between messages; 0 = off. */
    public static int slowModeSeconds(@NonNull Context ctx, @NonNull String peer) {
        return sp(ctx).getInt(k(peer, "slow_mode"), 0);
    }

    public static void setSlowModeSeconds(@NonNull Context ctx, @NonNull String peer, int seconds) {
        sp(ctx).edit().putInt(k(peer, "slow_mode"), Math.max(0, seconds)).apply();
    }

    // ---- Per-group member permissions (Telegram-style, default allowed) ----
    public static final String PERM_SEND_MESSAGES = "send_messages";
    public static final String PERM_SEND_MEDIA = "send_media";
    public static final String PERM_SEND_VOICE = "send_voice";
    public static final String PERM_SEND_FILES = "send_files";
    public static final String PERM_SEND_STICKERS = "send_stickers";
    public static final String PERM_SEND_POLLS = "send_polls";
    public static final String PERM_SEND_LINKS = "send_links";
    public static final String PERM_ADD_MEMBERS = "add_members";
    public static final String PERM_PIN_MESSAGES = "pin_messages";
    public static final String PERM_CHANGE_INFO = "change_info";

    public static boolean permission(@NonNull Context ctx, @NonNull String peer, @NonNull String key) {
        return sp(ctx).getBoolean(k(peer, "perm_" + key), true);
    }

    public static void setPermission(@NonNull Context ctx, @NonNull String peer,
                                     @NonNull String key, boolean allowed) {
        sp(ctx).edit().putBoolean(k(peer, "perm_" + key), allowed).apply();
    }

    // ---- Client-side slow-mode clock (per room, process lifetime is enough) ----
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> LAST_SENT =
            new java.util.concurrent.ConcurrentHashMap<>();

    public static long lastSentAt(@NonNull String peer) {
        Long t = LAST_SENT.get(peer);
        return t == null ? 0L : t;
    }

    public static void setLastSentAt(@NonNull String peer, long ms) {
        LAST_SENT.put(peer, ms);
    }
}
