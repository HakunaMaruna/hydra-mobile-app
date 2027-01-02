package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Canonical @username rules for every account kind. The XMPP localpart IS the
 * username (user@domain, bot@domain, room@conference.domain), so display,
 * search, mentions and deep links all derive from it — no extra registry.
 *
 * <ul>
 *   <li>user:   {@code ^[a-z][a-z0-9_]{2,29}$}</li>
 *   <li>bot:    {@code ^[a-z][a-z0-9_]{1,25}_bot$} (mandatory _bot suffix)</li>
 *   <li>room:   same as user (channel/group MUC localpart)</li>
 * </ul>
 * BotFather (server) enforces the same patterns; keep them in sync.
 */
public final class Usernames {
    public static final Pattern USERNAME_RE = Pattern.compile("^[a-z][a-z0-9_]{2,29}$");
    public static final Pattern BOT_RE = Pattern.compile("^[a-z][a-z0-9_]{1,25}_bot$");
    /** Canonical deep-link handle for a space, e.g. auto_space. */
    public static final Pattern SPACE_RE = Pattern.compile("^[a-z][a-z0-9_]{1,21}_space$");
    /** Word-boundary @mention in message text (group 1 = username without @). */
    public static final Pattern MENTION_RE =
            Pattern.compile("(?<![a-z0-9_])@([a-z][a-z0-9_]{2,29})(?![a-z0-9_])", Pattern.CASE_INSENSITIVE);

    public static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "admin", "administrator", "botfather", "botfather_bot", "support", "system", "root", "owner",
            "xmpp", "server", "official", "help", "test", "null", "webmaster", "postmaster",
            "hydra", "haligali", "moderator", "mod", "api", "users", "user", "channels",
            "channel", "groups", "group", "chat", "chats", "search", "catalog", "settings",
            "profile", "news", "info", "about", "login", "register", "home", "welcome",
            "security", "abuse", "service", "staff", "team", "mail", "press", "office"));

    private Usernames() {}

    /** Lowercased bare localpart of a JID/username, leading '@' stripped. */
    @NonNull public static String localpart(@Nullable String jid) {
        if (jid == null) return "";
        String s = jid.trim().toLowerCase(Locale.ROOT);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int at = s.indexOf('@');
        if (at >= 0) s = s.substring(0, at);
        if (s.startsWith("@")) s = s.substring(1);
        return s.trim();
    }

    /** "@alice" for any user/bot/room JID, or "" when unusable. */
    @NonNull public static String atName(@NonNull String jid) {
        String lp = localpart(jid);
        // External email peers store the address XEP-0106-escaped inside the
        // JID localpart (pradamaruna\40yandex.ru). Decode it for display so
        // the user never sees a raw \\40 in an @-handle or profile address.
        // Identity/keys keep the escaped form; only presentation is unescaped.
        if (lp.indexOf('\\') >= 0) lp = unescapeXep106(lp);
        if (lp.isEmpty()) return "";
        String _s = jid == null ? "" : jid.trim().toLowerCase(java.util.Locale.ROOT);
        int _at = _s.indexOf('@');
        String _dom = _at >= 0 ? _s.substring(_at + 1) : "";
        if (_dom.startsWith("email.")) return lp;
        return "@" + lp;
    }

    /** Decode XEP-0106 hex escapes (\\40 -> @, ...) for presentation only. */
    @NonNull private static String unescapeXep106(@NonNull String node) {
        if (node.indexOf('\\') < 0) return node;
        StringBuilder out = new StringBuilder(node.length());
        for (int i = 0; i < node.length(); i++) {
            char ch = node.charAt(i);
            if (ch == '\\' && i + 2 < node.length()) {
                try {
                    int code = Integer.parseInt(node.substring(i + 1, i + 3), 16);
                    out.append((char) code);
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) {
                }
            }
            out.append(ch);
        }
        return out.toString();
    }

    @NonNull public static String normalize(@NonNull String candidate) {
        return localpart(candidate);
    }

    public static boolean isValid(@NonNull String candidate) {
        String u = normalize(candidate);
        return USERNAME_RE.matcher(u).matches() && !RESERVED.contains(u);
    }

    public static boolean isValidBot(@NonNull String candidate) {
        String u = normalize(candidate);
        return BOT_RE.matcher(u).matches() && !RESERVED.contains(u);
    }

    public static boolean isReserved(@NonNull String candidate) {
        return RESERVED.contains(normalize(candidate));
    }

    /** Bot accounts: mandatory _bot suffix (legacy system botfather account exempt). */
    public static boolean isBot(@NonNull String jid) {
        String lp = localpart(jid);
        // "events" is the service peer that delivers room lifecycle notices;
        // it is not a person and must stay out of phonebook/search/forward lists.
        return lp.equals("botfather") || lp.equals("botfather_bot") || lp.equals("tokenbot") || lp.equals("support")
                || lp.equals("events")
                || lp.endsWith("_bot");
    }

    /** True for bot accounts and room JIDs: such entries are not people. */
    public static boolean isBotOrRoom(@Nullable String jid) {
        if (jid == null) return false;
        String s = jid.trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) return false;
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        int at = s.indexOf('@');
        String dom = at >= 0 ? s.substring(at + 1) : "";
        return dom.startsWith("conference.") || isBot(s);
    }

    /** Clean user-visible label: never show an internal address like name@localhost. */
    @NonNull public static String displayLabel(@Nullable String label) {
        if (label == null) return "";
        String s = label.trim();
        while (s.startsWith("@")) s = s.substring(1).trim();
        int at = s.lastIndexOf('@');
        if (at > 0) {
            String dom = s.substring(at + 1).trim();
            if (!dom.isEmpty() && dom.indexOf(' ') < 0
                    && (dom.equals("localhost") || dom.endsWith(".localhost") || dom.indexOf('.') >= 0)) {
                s = s.substring(0, at).trim();
            }
        }
        return s;
    }

    /** Search query normalization: trim, lowercase, drop leading '@'. */
    @NonNull public static String normalizeQuery(@Nullable String q) {
        if (q == null) return "";
        String s = q.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("@")) s = s.substring(1).trim();
        return s;
    }

    /** Slug suggestion for a room username from a human title ("Мой Канал!" -> "мойканал" filtered to [a-z0-9_]). */
    @NonNull public static String suggestSlug(@Nullable String title) {
        if (title == null) return "";
        String s = title.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
        return s;
    }

    /** Convert a human space name or legacy alias to the canonical space handle. */
    @NonNull public static String spaceSlug(@Nullable String value) {
        String raw = value == null ? "" : value.trim();
        while (raw.startsWith("@")) raw = raw.substring(1);
        String slug = normalize(raw).replaceAll("[^a-z0-9_]", "");
        if (slug.isEmpty()) return "";
        if (slug.endsWith("_space")) slug = slug.substring(0, slug.length() - "_space".length());
        if (slug.isEmpty()) return "";
        if (slug.length() > 22) slug = slug.substring(0, 22);
        return slug + "_space";
    }

    public static boolean isValidSpaceSlug(@NonNull String value) {
        String slug = spaceSlug(value);
        return SPACE_RE.matcher(slug).matches() && !RESERVED.contains(slug);
    }
}
