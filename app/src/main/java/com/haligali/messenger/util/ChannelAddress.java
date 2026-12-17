package com.haligali.messenger.util;


/**
 * Public address of a channel. A channel is a MUC room, so its address is the
 * room's localpart: {@code room@conference.<domain>} is {@code @room}. The
 * public link is built on the same server the app talks to, so it never points
 * at a host this build does not know about.
 */
public final class ChannelAddress {
    /** Base for public links — the landing domain (valid TLS + App Links). */
    private static final String BASE = "https://hydrachat.online";

    private ChannelAddress() {}

    /** Channel name without '@': localpart of the room JID. */
    public static String username(String roomJid) {
        if (roomJid == null) return "";
        String s = roomJid.trim();
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int at = s.indexOf('@');
        return at > 0 ? s.substring(0, at) : s;
    }

    /** Username honouring a locally set deeplink alias override, if any. */
    public static String username(android.content.Context ctx, String roomJid) {
        if (ctx != null) {
            try {
                String alias = ChannelSettings.alias(ctx, roomJid);
                if (alias != null && !alias.isEmpty()) return alias;
            } catch (Throwable ignored) {}
        }
        return username(roomJid);
    }

    /** https://host/c/<username> with alias override, or empty if unusable. */
    public static String publicLink(android.content.Context ctx, String roomJid) {
        String u = username(ctx, roomJid);
        return u.isEmpty() ? "" : BASE + "/c/" + u;
    }

    /** https://host/c/<username>, or an empty string for an unusable JID. */
    public static String publicLink(String roomJid) {
        String u = username(roomJid);
        return u.isEmpty() ? "" : BASE + "/c/" + u;
    }

    /** https://host/join/<username>?t=<token> */
    public static String inviteLink(String roomJid, String token) {
        String u = username(roomJid);
        if (u.isEmpty() || token == null || token.isEmpty()) return "";
        return BASE + "/join/" + u + "?t=" + token;
    }

    /** In-app deeplink to the room (second variant for shares). */
    public static String deeplink(String roomJid) {
        String u = username(roomJid);
        return u.isEmpty() ? "" : "hydra://c/" + u;
    }

    /** External (web) link to a bot or user profile: https://host/b/<username>. */
    public static String botLink(String jidOrName) {
        String u = username(jidOrName);
        return u.isEmpty() ? "" : BASE + "/b/" + u;
    }

    /** In-app deeplink to a bot/user chat: hydra://b/<username>. */
    public static String botDeeplink(String jidOrName) {
        String u = username(jidOrName);
        return u.isEmpty() ? "" : "hydra://b/" + u;
    }

    /** In-app invite deeplink with token (second variant for shares). */
    public static String inviteDeeplink(String roomJid, String token) {
        String u = username(roomJid);
        if (u.isEmpty() || token == null || token.isEmpty()) return "";
        return "hydra://join/" + u + "?t=" + token;
    }

    /** In-app deeplink to a sticker pack by name: hydra://sticker/<name>. */
    public static String stickerDeeplink(String name) {
        if (name == null || name.isEmpty()) return "";
        return "hydra://sticker/" + name;
    }

    /** In-app deeplink to a Mini App by ID: hydra://app/<app_id>. */
    public static String appDeeplink(String appId) {
        if (appId == null || appId.isEmpty()) return "";
        return "hydra://app/" + appId;
    }

    /** In-app deeplink to an emoji pack by name: hydra://emoji/<pack_name>. */
    public static String emojiDeeplink(String packName) {
        if (packName == null || packName.isEmpty()) return "";
        return "hydra://emoji/" + packName;
    }

    /** Same rules as the account login: 5-32 chars, a-z 0-9 . _ - */
    public static boolean isValidUsername(String candidate) {
        if (candidate == null) return false;
        String u = candidate.trim().toLowerCase(java.util.Locale.ROOT);
        if (u.length() < 5 || u.length() > 32) return false;
        if (!u.matches("[a-z0-9._-]+")) return false;
        return !u.startsWith(".") && !u.startsWith("-") && !u.startsWith("_");
    }
}
