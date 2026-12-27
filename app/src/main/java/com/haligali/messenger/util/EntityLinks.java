package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Internal entity deep links (rooms, users, bots) as they appear inside
 * message text: web links on our hosts, hydra:// schemes and the
 * subdomain forms. Used to render entity preview cards in chats,
 * comments and posts/stories that embed message text — the same card
 * shape for every surface, resolved locally (no OG scraping: the
 * landing routes are app deep links, not HTML pages).
 */
public final class EntityLinks {
    private EntityLinks() {}

    public static final class Entity {
        /** c = room (channel or group), join = invite link, u/chat = user, b = bot. */
        public final String section;
        /** Bare localpart (username), lower-case. */
        public final String name;
        /** Room bare JID for c/join, user bare JID for u/b/chat. */
        public final String jid;
        /** Original link text (for opening). */
        public final String link;
        /** Invite token for join links, else "". */
        public final String token;

        public Entity(String section, String name, String link, String token) {
            this.section = section;
            this.name = name;
            this.link = link;
            this.token = token == null ? "" : token;
            boolean room = "c".equals(section) || "join".equals(section);
            this.jid = "space".equals(section) ? ""
                    : room ? name + "@conference.localhost" : name + "@localhost";
        }

        public boolean isRoom() {
            return "c".equals(section) || "join".equals(section);
        }
    }

    private static final String NAME = "([a-z0-9_]{2,64})";
    private static final Pattern WEB = Pattern.compile(
            "https?://(?:hydrachat\\.online|panel\\.hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)"
                    + "/(c|chat|u|b|join|s|sticker|app|emoji|my_space)/" + NAME + "(?:\\?t=([0-9a-zA-Z_-]+))?",
            Pattern.CASE_INSENSITIVE);
    /** Short root links: https://hydrachat.online/<handle>[_channel|_group|_bot|_app] */
    private static final Pattern SHORT_WEB = Pattern.compile(
            "https?://(?:hydrachat\\.online|panel\\.hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)"
                    + "/([a-z0-9][a-z0-9._-]{1,63})(?:\\?t=([0-9a-zA-Z_-]+))?"
                    + "(?=$|[\\s)\\]\"'<>])",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MINIAPP_WEB = Pattern.compile(
            "https?://(?:hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)/miniapps/" + NAME + "(?:/[^\\s]*)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HYDRA = Pattern.compile(
            "(?:hydra|haligali)://(c|u|b|chat|join|sticker|app|emoji|my_space)/" + NAME + "(?:\\?t=([0-9a-zA-Z_-]+))?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SUBDOMAIN = Pattern.compile(
            "https?://" + NAME + "\\.(channel|member|bot|sticker|app|emoji)\\.hydrachat\\.online\\b",
            Pattern.CASE_INSENSITIVE);

    /** First entity link in the text, or null. */
    @Nullable public static Entity find(@Nullable String text) {
        if (text == null || text.isEmpty()) return null;
        Matcher m = MINIAPP_WEB.matcher(text);
        if (m.find()) return fromParts("a", m.group(1), m.group(), "");
        m = WEB.matcher(text);
        if (m.find()) return fromParts(m.group(1), m.group(2), m.group(), m.group(3));
        m = SHORT_WEB.matcher(text);
        while (m.find()) {
            Entity e = fromShortHandle(m.group(1), m.group(), m.group(2));
            if (e != null) return e;
        }
        m = HYDRA.matcher(text);
        if (m.find()) return fromParts(m.group(1), m.group(2), m.group(), m.group(3));
        m = SUBDOMAIN.matcher(text);
        if (m.find()) return fromParts(sectionForSuffix(m.group(2)), m.group(1), m.group(), "");
        return null;
    }

    /** Parse a link already extracted by the generic link finder. */
    @Nullable public static Entity fromLink(@Nullable String link) {
        if (link == null || link.isEmpty()) return null;
        return find(link);
    }

    private static String sectionForSuffix(String suffix) {
        if ("channel".equalsIgnoreCase(suffix)) return "c";
        if ("bot".equalsIgnoreCase(suffix)) return "b";
        if ("sticker".equalsIgnoreCase(suffix)) return "s";
        if ("app".equalsIgnoreCase(suffix)) return "a";
        if ("emoji".equalsIgnoreCase(suffix)) return "e";
        return "u"; // member
    }

    private static boolean isReservedShortHandle(String h) {
        if (h.equals("api") || h.equals("bots") || h.equals("docs") || h.equals("miniapps")
                || h.equals("updates") || h.equals("share") || h.equals("index.html")
                || h.equals("privacy.html") || h.equals("support.html") || h.equals("styles.css")
                || h.equals("favicon.ico") || h.equals("robots.txt") || h.equals("c") || h.equals("join")
                || h.equals("chat") || h.equals("u") || h.equals("b") || h.equals("s")
                || h.equals("app") || h.equals("sticker") || h.equals("emoji")
                || h.equals("my_space")) return true;
        return h.endsWith(".html") || h.endsWith(".css") || h.endsWith(".ico")
                || h.endsWith(".txt") || h.endsWith(".json") || h.endsWith(".png")
                || h.endsWith(".svg") || h.endsWith(".xml");
    }

    /** Parse short root handle (with optional _channel/_group/_bot/_app/_wiget suffix). */
    @Nullable
    private static Entity fromShortHandle(@Nullable String handle, String link, String token) {
        if (handle == null || handle.isEmpty()) return null;
        String h = handle.toLowerCase(Locale.ROOT);
        if (isReservedShortHandle(h)) return null;
        if (h.endsWith("_channel") && h.length() > 8) {
            return fromParts("c", h.substring(0, h.length() - 8), link, token);
        }
        if (h.endsWith("_group") && h.length() > 6) {
            return fromParts("c", h.substring(0, h.length() - 6), link, token);
        }
        if (h.endsWith("_bot") && h.length() > 4) {
            // Новые боты так и называются (echo_bot). Слаг сохраняем целиком:
            // JID бота — <slug>@localhost, снимать суффикс нельзя.
            return fromParts("b", h, link, token);
        }
        if (h.endsWith("_app") && h.length() > 4) {
            // Catalog mini-app IDs may already end in _app (e.g. weather_app).
            return fromParts("app", h, link, token);
        }
        if (h.endsWith("_wiget") && h.length() > 6) {
            return fromParts("app", h, link, token);
        }
        if (h.length() < 2) return null;
        return fromParts("u", h, link, token);
    }

    private static Entity fromParts(String section, String name, String link, String token) {
        if (name == null || name.isEmpty()) return null;
        String s = section == null ? "" : section.toLowerCase(Locale.ROOT);
        if ("my_space".equals(s)) s = "space";
        else if ("sticker".equals(s)) s = "s";
        else if ("emoji".equals(s)) s = "e";
        else if ("app".equals(s)) s = "a";
        if (!(s.equals("c") || s.equals("u") || s.equals("b") || s.equals("chat")
                || s.equals("join") || s.equals("sticker") || s.equals("app") || s.equals("emoji")
                || s.equals("space"))) {
            return null;
        }
        String canonicalName = "space".equals(s)
                ? Usernames.spaceSlug(name)
                : name.toLowerCase(Locale.ROOT);
        if (canonicalName.isEmpty()) return null;
        return new Entity(s, canonicalName, link, token);
    }

    /** Synthetic public link for a bare @mention (tap target + card identity). */
    @NonNull public static String mentionLink(@NonNull String section, @Nullable String name) {
        if (name == null || name.isEmpty()) return "";
        if ("b".equals(section)) return ChannelAddress.botLink(name);
        if ("c".equals(section)) return ChannelAddress.publicLink(name + "@conference.localhost");
        if ("s".equals(section)) return "hydra://sticker/" + name;
        if ("a".equals(section)) return "hydra://app/" + name;
        if ("e".equals(section)) return "hydra://emoji/" + name;
        if ("space".equals(section)) return com.haligali.messenger.util.SpaceCloudSync.deeplink(name, null);
        return ChannelAddress.userLink(name);
    }
}
