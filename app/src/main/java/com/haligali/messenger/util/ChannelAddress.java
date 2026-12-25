package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;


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
    @NonNull public static String username(@Nullable String roomJid) {
        if (roomJid == null) return "";
        String s = roomJid.trim();
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int at = s.indexOf('@');
        return at > 0 ? s.substring(0, at) : s;
    }

    /** Username honouring a locally set deeplink alias override, if any. */
    @NonNull public static String username(@Nullable android.content.Context ctx, @NonNull String roomJid) {
        if (ctx != null) {
            try {
                String alias = ChannelSettings.alias(ctx, roomJid);
                if (alias != null && !alias.isEmpty()) return alias;
            } catch (Throwable ignored) {}
        }
        return username(roomJid);
    }

    private static boolean isGroupRoom(@Nullable android.content.Context ctx, @NonNull String roomJid) {
        try {
            if (ctx != null) com.haligali.messenger.data.ChatStore.init(ctx);
            return com.haligali.messenger.data.ChatStore.typeOf(roomJid)
                    == com.haligali.messenger.model.ChatType.GROUP;
        } catch (Throwable t) {
            return false;
        }
    }

    /** https://hydrachat.online/<name>_channel (or _group) with alias override. */
    @NonNull public static String publicLink(@NonNull android.content.Context ctx, @NonNull String roomJid) {
        String u = username(ctx, roomJid);
        if (u.isEmpty()) return "";
        return BASE + "/" + DeepLinks.channelHandle(u, isGroupRoom(ctx, roomJid));
    }

    /** https://hydrachat.online/<name>_channel, or empty for an unusable JID. */
    @NonNull public static String publicLink(@NonNull String roomJid) {
        String u = username(roomJid);
        if (u.isEmpty()) return "";
        return BASE + "/" + DeepLinks.channelHandle(u, isGroupRoom(null, roomJid));
    }

    /** https://hydrachat.online/<name>_channel?t=<token> */
    @NonNull public static String inviteLink(@NonNull String roomJid, @Nullable String token) {
        String u = username(roomJid);
        if (u.isEmpty() || token == null || token.isEmpty()) return "";
        return BASE + "/" + DeepLinks.channelHandle(u, isGroupRoom(null, roomJid))
                + "?t=" + token;
    }

    /** Canonical in-app deeplink to the room: hydra://@<name>_channel. */
    @NonNull public static String deeplink(@NonNull String roomJid) {
        String u = username(roomJid);
        if (u.isEmpty()) return "";
        return handleDeeplink(DeepLinks.channelHandle(u, isGroupRoom(null, roomJid)));
    }

    /** External (web) link to a bot or user profile: https://hydrachat.online/<username>. */
    @NonNull public static String botLink(@NonNull String jidOrName) {
        String u = username(jidOrName);
        return u.isEmpty() ? "" : BASE + "/" + DeepLinks.botHandle(u);
    }

    /** External (web) link to a Mini App: https://hydrachat.online/<id>_app. */
    @NonNull public static String appLink(@Nullable String appId) {
        if (appId == null || appId.isEmpty()) return "";
        return BASE + "/" + DeepLinks.appHandle(appId);
    }

    /** Canonical @handle deep link accepted by Hydra (hydra://@<handle>). */
    @NonNull public static String handleDeeplink(@Nullable String handle) {
        String h = handle == null ? "" : handle.trim().replaceFirst("^@+", "");
        return h.isEmpty() ? "" : "hydra://@" + h;
    }

    /** Canonical in-app deeplink to a bot/user chat: hydra://@<username>. */
    @NonNull public static String botDeeplink(@NonNull String jidOrName) {
        String u = username(jidOrName);
        return u.isEmpty() ? "" : handleDeeplink(DeepLinks.botHandle(u));
    }

    /** Canonical invite deeplink with token: hydra://@<name>_channel?t=<token>. */
    @NonNull public static String inviteDeeplink(@NonNull String roomJid, @Nullable String token) {
        String u = username(roomJid);
        if (u.isEmpty() || token == null || token.isEmpty()) return "";
        return handleDeeplink(DeepLinks.channelHandle(u, isGroupRoom(null, roomJid))) + "?t=" + token;
    }

    /** In-app deeplink to a sticker pack by name: hydra://sticker/<name>. */
    @NonNull public static String stickerDeeplink(@Nullable String name) {
        if (name == null || name.isEmpty()) return "";
        return "hydra://sticker/" + name;
    }

    /** Canonical in-app deeplink to a Mini App: hydra://@<id>_app. */
    @NonNull public static String appDeeplink(@Nullable String appId) {
        if (appId == null || appId.isEmpty()) return "";
        return handleDeeplink(DeepLinks.appHandle(appId));
    }

    /** In-app deeplink to an emoji pack by name: hydra://emoji/<pack_name>. */
    @NonNull public static String emojiDeeplink(@Nullable String packName) {
        if (packName == null || packName.isEmpty()) return "";
        return "hydra://emoji/" + packName;
    }

    /** Same rules as the account login: 5-32 chars, a-z 0-9 . _ - */
    public static boolean isValidUsername(@Nullable String candidate) {
        if (candidate == null) return false;
        String u = candidate.trim().toLowerCase(java.util.Locale.ROOT);
        if (u.length() < 5 || u.length() > 32) return false;
        if (!u.matches("[a-z0-9._-]+")) return false;
        return !u.startsWith(".") && !u.startsWith("-") && !u.startsWith("_");
    }
}
