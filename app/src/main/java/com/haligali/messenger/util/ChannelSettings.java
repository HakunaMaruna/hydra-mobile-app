package com.haligali.messenger.util;

import android.content.Context;
import android.content.SharedPreferences;

/** Per-channel optional settings kept in HG preferences; server enforces permissions. */
public final class ChannelSettings {
    private static final String PREFS = "hg_channels";
    private ChannelSettings() {}

    private static SharedPreferences sp(Context ctx) { return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static String k(String peer, String key) { return (peer == null ? "" : peer) + "|" + key; }

    /** Last catalog sync point for the delta request {@code ?since=} (0 = never). */
    public static long catalogSince(Context ctx) { return sp(ctx).getLong("catalog_since", 0L); }

    public static void setCatalogSince(Context ctx, long ms) {
        if (ms <= 0L) return;
        if (ms > sp(ctx).getLong("catalog_since", 0L)) {
            sp(ctx).edit().putLong("catalog_since", ms).apply();
        }
    }

    /** Server version of a catalog room; empty when the room was never seen. */
    public static String catalogVersion(Context ctx, String peer) {
        return sp(ctx).getString("catalog_v|" + (peer == null ? "" : peer), "");
    }

    public static void setCatalogVersion(Context ctx, String peer, String version) {
        if (peer == null || version == null || version.isEmpty()) return;
        sp(ctx).edit().putString("catalog_v|" + peer, version).apply();
    }

    /** Public deeplink alias (@name) overriding the room localpart. Empty = localpart. */
    public static String alias(Context ctx, String peer) { return sp(ctx).getString(k(peer, "alias"), ""); }
    public static long aliasChangedAt(Context ctx, String peer) { return sp(ctx).getLong(k(peer, "alias_ts"), 0L); }
    public static void setAlias(Context ctx, String peer, String alias, long changedAtMs) {
        sp(ctx).edit()
                .putString(k(peer, "alias"), alias == null ? "" : alias)
                .putLong(k(peer, "alias_ts"), changedAtMs)
                .apply();
    }
    /** True if the user dismissed the OMEMO warning overlay for this channel. */
    public static boolean isWarningOverlayDismissed(Context ctx, String peer) {
        return sp(ctx).getBoolean(k(peer, "omemo_warning_overlay_dismissed"), false);
    }

    public static void setWarningOverlayDismissed(Context ctx, String peer, boolean dismissed) {
        sp(ctx).edit().putBoolean(k(peer, "omemo_warning_overlay_dismissed"), dismissed).apply();
    }

    /** True if another room already claims this alias locally. */
    public static boolean aliasTakenByOther(Context ctx, String candidate, String exceptPeer) {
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
    public static boolean commentsEnabled(Context ctx, String peer) {
        // Hydra News always has comments enabled.
        if (peer != null && peer.toLowerCase().contains("hydranews")) return true;
        return sp(ctx).getBoolean(k(peer, "comments"), false);
    }
    /**
     * True when comments may be shown for this channel.
     * Locally enabled comments always win. For an open channel comments may exist
     * on the server even when the local flag is still unknown, so discovery can
     * confirm them. For a private (invite-only) channel only a member may see
     * comments.
     */
    public static boolean commentsMayShow(Context ctx, String peer) {
        if (peer == null || ctx == null) return false;
        if (commentsEnabled(ctx, peer)) return true;
        if (commentsExplicitlyDisabled(ctx, peer)) return false;
        // Private channel: comments are for members only.
        if (inviteOnly(ctx, peer) && !isMember(ctx, peer)) return false;
        // Open channel: the discussion room may exist server-side; probe it.
        return true;
    }
    /** True when the toggle was ever set on this device (distinguishes explicit OFF from no record). */
    public static boolean hasCommentsSetting(Context ctx, String peer) { return sp(ctx).contains(k(peer, "comments")); }
    /** Server/event time of the latest comments observation (0 = legacy/unknown). */
    public static long commentsChangedAt(Context ctx, String peer) { return sp(ctx).getLong(k(peer, "comments_ts"), 0L); }
    /** Timestamp of an actual owner/admin comments switch (not an old channel post's metadata). */
    public static long commentsConfigChangedAt(Context ctx, String peer) {
        return sp(ctx).getLong(k(peer, "comments_config_ts"), 0L);
    }
    /** True when the latest authoritative switch is OFF and no newer post metadata supersedes it. */
    public static boolean commentsExplicitlyDisabled(Context ctx, String peer) {
        SharedPreferences p = sp(ctx);
        long configTs = p.getLong(k(peer, "comments_config_ts"), 0L);
        long stateTs = p.getLong(k(peer, "comments_ts"), 0L);
        return configTs > 0L && configTs >= stateTs
                && !p.getBoolean(k(peer, "comments_config_on"), false);
    }
    public static void setCommentsEnabled(Context ctx, String peer, boolean on) { setCommentsEnabled(ctx, peer, on, 0L); }
    /**
     * Apply a comments switch only when it is newer than the stored one.
     * Posts and COMMENTCFG events can arrive out of order (live vs MAM archive):
     * an old post carrying enabled=0 must never override a later toggle.
     * changedAtMs &lt;= 0 marks an untimestamped observation (legacy probe) that
     * only fills state when no timestamped switch is stored yet.
     */
    public static synchronized void setCommentsEnabled(Context ctx, String peer, boolean on, long changedAtMs) {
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
    public static synchronized void setCommentsEnabledFromConfig(Context ctx, String peer,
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
    public static String discussionJid(String peer) {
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

    public static boolean isDiscussionJid(String peer) {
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

    public static boolean viewsEnabled(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "views"), true); }
    public static void setViewsEnabled(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "views"), on).apply(); }

    public static boolean encrypted(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "encrypted"), false); }
    public static void setEncrypted(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "encrypted"), on).apply(); }

    /** Direct-chat end-to-end encryption. Always on: a chat is always protected. */
    public static boolean chatEncryption(Context ctx, String peer) { return true; }
    public static void setChatEncryption(Context ctx, String peer, boolean on) { /* no-op: encryption cannot be turned off */ }

    public static boolean inviteOnly(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "inviteOnly"), false); }
    public static void setInviteOnly(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "inviteOnly"), on).apply(); }

    /** Published in the catalog (default on). Maps to muc publicroom server-side. */
    public static boolean published(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "published"), true); }
    public static void setPublished(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "published"), on).apply(); }

    /** True when this account has joined the room (member, admin or owner). */
    public static boolean isMember(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "member"), false); }
    public static void setMember(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "member"), on).apply(); }

    /** Group chats: only admins may post (room moderation on). */
    public static boolean adminsOnly(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "adminsOnly"), false); }
    public static void setAdminsOnly(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "adminsOnly"), on).apply(); }

    public static boolean muted(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "muted"), false); }
    public static void setMuted(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "muted"), on).apply(); }

    public static String username(Context ctx, String peer) { return sp(ctx).getString(k(peer, "username"), ""); }
    public static void setUsername(Context ctx, String peer, String username) { sp(ctx).edit().putString(k(peer, "username"), username == null ? "" : username).apply(); }

    public static String description(Context ctx, String peer) { return sp(ctx).getString(k(peer, "description"), ""); }
    public static void setDescription(Context ctx, String peer, String description) { sp(ctx).edit().putString(k(peer, "description"), description == null ? "" : description).apply(); }

    /**
     * Discovery tags for a channel/group, mirrored locally so search works
     * offline and for rooms the panel does not list. The panel copy (see
     * RoomTagsSync) is authoritative for other users' catalogs; this local
     * mirror is the fallback and the editor's working copy.
     */
    public static java.util.List<String> tags(Context ctx, String peer) {
        return SearchTokens.parseTagInput(sp(ctx).getString(k(peer, "tags"), ""));
    }
    public static void setTags(Context ctx, String peer, java.util.List<String> tags) {
        sp(ctx).edit().putString(k(peer, "tags"),
                SearchTokens.joinTags(tags == null ? java.util.Collections.<String>emptyList() : tags)).apply();
    }

    public static String inviteLink(Context ctx, String peer) { return sp(ctx).getString(k(peer, "invite"), ""); }
    public static void setInviteLink(Context ctx, String peer, String invite) { sp(ctx).edit().putString(k(peer, "invite"), invite == null ? "" : invite).apply(); }

    public static boolean signatureEnabled(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "signature"), false); }
    public static void setSignatureEnabled(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "signature"), on).apply(); }

    public static boolean protectedChannel(Context ctx, String peer) { return sp(ctx).getBoolean(k(peer, "protected"), false); }
    public static void setProtectedChannel(Context ctx, String peer, boolean on) { sp(ctx).edit().putBoolean(k(peer, "protected"), on).apply(); }

    public static int autoDeleteSeconds(Context ctx, String peer) { return sp(ctx).getInt(k(peer, "autoDelete"), 0); }
    public static void setAutoDeleteSeconds(Context ctx, String peer, int seconds) { sp(ctx).edit().putInt(k(peer, "autoDelete"), seconds).apply(); }

    public static String avatar(Context ctx, String peer) { return sp(ctx).getString(k(peer, "avatar"), ""); }
    public static void setAvatar(Context ctx, String peer, String avatarUri) { sp(ctx).edit().putString(k(peer, "avatar"), avatarUri == null ? "" : avatarUri).apply(); }
}
