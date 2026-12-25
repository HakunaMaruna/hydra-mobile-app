package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Registry of deep-link schemes and canonical public handles used by Hydra.
 * Legacy haligali:// and path-prefixed links are still accepted.
 *
 * <p>Canonical public address is {@code https://hydrachat.online/<handle>}
 * (and {@code @<handle>} in chats), where the type is encoded by the suffix:
 * channel — {@code <name>_channel}, group — {@code <name>_group}, bot —
 * {@code <name>_bot}, mini app — {@code <name>_app}, space —
 * {@code <name>_space}, user — {@code <name>}.</p>
 */
public final class DeepLinks {
    private DeepLinks() {}

    /** Scheme used by all in-app deep links. */
    public static final String SCHEME = "hydra";
    public static final String WEB_BASE = "https://hydrachat.online";

    /** Sticker pack install link: {@code hydra://stickerpack?d=<base64-json>}. */
    public static final String STICKER_PACK_HOST = "stickerpack";
    public static final String STICKER_PACK = SCHEME + "://" + STICKER_PACK_HOST;

    /** Sticker pack by name: {@code hydra://sticker/<name>}. */
    public static final String STICKER_HOST = "sticker";

    /** Mini App: {@code hydra://app/<app_id>}. */
    public static final String APP_HOST = "app";

    /** Emoji pack: {@code hydra://emoji/<pack_name>}. */
    public static final String EMOJI_HOST = "emoji";

    /** Shared space: {@code hydra://my_space/<slug>[?t=<private-invite-token>]}. */
    public static final String MY_SPACE_HOST = "my_space";

    /** Legacy scheme kept for backward compatibility with old links. */
    public static final String LEGACY_SCHEME = "haligali";

    public static final String SUFFIX_CHANNEL = "_channel";
    public static final String SUFFIX_GROUP = "_group";
    public static final String SUFFIX_BOT = "_bot";
    public static final String SUFFIX_APP = "_app";
    public static final String SUFFIX_SPACE = "_space";
    public static final String SUFFIX_STICKER = "_sticker";
    public static final String SUFFIX_EMOJI = "_emoji";

    /** Parsed public handle: section matches EntityLinks sections (c/u/b/a/s/e/space). */
    public static final class Handle {
        public final String section;
        /** Full handle without '@' (usually already has the type suffix). */
        public final String name;
        /** The original normalized handle, useful for display/share links. */
        public final String raw;

        Handle(String section, String name, String raw) {
            this.section = section;
            this.name = name;
            this.raw = raw;
        }

        public boolean isRoom() { return "c".equals(section); }
    }

    private static String norm(@Nullable String value) {
        if (value == null) return "";
        String s = value.trim().toLowerCase(Locale.ROOT);
        while (s.startsWith("@")) s = s.substring(1);
        return s;
    }

    @NonNull public static String channelHandle(@Nullable String roomName, boolean group) {
        String n = norm(roomName);
        if (n.isEmpty()) return "";
        String suffix = group ? SUFFIX_GROUP : SUFFIX_CHANNEL;
        // Always append: a room literally named foo_channel gets
        // foo_channel_channel, which parses back unambiguously.
        return n + suffix;
    }

    @NonNull public static String botHandle(@Nullable String botName) {
        return norm(botName);
    }

    @NonNull public static String appHandle(@Nullable String appId) {
        String n = norm(appId);
        if (n.isEmpty()) return "";
        return n.endsWith(SUFFIX_APP) ? n : n + SUFFIX_APP;
    }

    @NonNull public static String spaceHandle(@Nullable String slug) {
        return Usernames.spaceSlug(slug);
    }

    @NonNull public static String userHandle(@Nullable String name) {
        return norm(name);
    }

    /** Candidate names for a room handle: exact first, then suffix-stripped. */
    @NonNull public static String[] roomCandidates(@NonNull String handle) {
        String h = norm(handle);
        if (h.endsWith(SUFFIX_CHANNEL)) {
            return new String[]{h, h.substring(0, h.length() - SUFFIX_CHANNEL.length())};
        }
        if (h.endsWith(SUFFIX_GROUP)) {
            return new String[]{h, h.substring(0, h.length() - SUFFIX_GROUP.length())};
        }
        return new String[]{h, h + SUFFIX_CHANNEL};
    }

    /** Candidate app ids for a handle: exact id first, then without _app. */
    @NonNull public static String[] appCandidates(@NonNull String handle) {
        String h = norm(handle);
        if (h.endsWith(SUFFIX_APP)) {
            return new String[]{h, h.substring(0, h.length() - SUFFIX_APP.length())};
        }
        return new String[]{h, h + SUFFIX_APP};
    }

    /** Parse a public handle / @mention into a typed section + name. */
    @Nullable
    public static Handle parseHandle(@Nullable String raw) {
        String h = norm(raw);
        if (h.isEmpty() || h.length() > 64) return null;
        int q = h.indexOf('?');
        if (q >= 0) h = h.substring(0, q);
        while (h.endsWith("/")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return null;
        if ("stickerpack".equals(h) || "download".equals(h) || "share".equals(h)) return null;
        if ("docs".equals(h) || "miniapps".equals(h) || "bots".equals(h) || "updates".equals(h)
                || "apk".equals(h) || "files".equals(h) || "upload".equals(h) || "api".equals(h)
                || "index".equals(h) || "privacy".equals(h) || "support".equals(h)
                || "styles".equals(h) || "tokens".equals(h) || "link".equals(h)) return null;
        if (h.endsWith(SUFFIX_CHANNEL) || h.endsWith(SUFFIX_GROUP)) {
            return new Handle("c", h, h);
        }
        if (h.endsWith(SUFFIX_BOT)) return new Handle("b", h, h);
        if (h.endsWith(SUFFIX_APP)) return new Handle("a", h, h);
        if (h.endsWith(SUFFIX_SPACE)) return new Handle("space", Usernames.spaceSlug(h), h);
        if (h.endsWith(SUFFIX_STICKER)) {
            String pack = h.substring(0, h.length() - SUFFIX_STICKER.length());
            return pack.isEmpty() ? null : new Handle("s", pack, h);
        }
        if (h.endsWith(SUFFIX_EMOJI)) {
            String pack = h.substring(0, h.length() - SUFFIX_EMOJI.length());
            return pack.isEmpty() ? null : new Handle("e", pack, h);
        }
        if (h.startsWith("sticker_") && h.length() > 8) {
            return new Handle("s", h.substring(8), h);
        }
        if (h.startsWith("emoji_") && h.length() > 6) {
            return new Handle("e", h.substring(6), h);
        }
        return new Handle("u", h, h);
    }

    /** Canonical public web link for a parsed handle. */
    @NonNull public static String publicLink(@Nullable String rawHandle) {
        String h = norm(rawHandle);
        if (h.isEmpty()) return "";
        return WEB_BASE + "/" + h;
    }

    /** Canonical public web link for a typed entity. */
    @NonNull public static String publicLink(@Nullable String section, @Nullable String name) {
        if (section == null || name == null) return "";
        String s = section.toLowerCase(Locale.ROOT);
        String n = norm(name);
        if (n.isEmpty()) return "";
        if ("c".equals(s)) return publicLink(channelHandle(n, false));
        if ("b".equals(s)) return publicLink(botHandle(n));
        if ("a".equals(s) || "app".equals(s)) return publicLink(appHandle(n));
        if ("space".equals(s) || "my_space".equals(s)) return publicLink(spaceHandle(n));
        if ("s".equals(s) || "sticker".equals(s)) return publicLink(n + SUFFIX_STICKER);
        if ("e".equals(s) || "emoji".equals(s)) return publicLink(n + SUFFIX_EMOJI);
        return publicLink(userHandle(n));
    }
}
