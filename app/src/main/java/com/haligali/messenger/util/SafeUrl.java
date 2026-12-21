package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Allowlist for URLs opened outside the app.
 *
 * <p>Message content, link previews, article buttons and pasted links are
 * untrusted. Android's ACTION_VIEW accepts many schemes (intent:, file:,
 * content:, javascript:, custom app schemes), so only web and contact links
 * are ever handed to another app. Anything else fails closed.
 */
public final class SafeUrl {
    private SafeUrl() {}

    /**
     * Normalize an external link, or return null when it must not be opened.
     * Allowed schemes: http, https, mailto, tel. A bare host/path is assumed
     * to be https; "www." gets https as well.
     */
    @Nullable public static String normalizeExternal(@Nullable String value) {
        if (value == null) return null;
        String out = value.trim();
        if (out.isEmpty()) return null;
        for (int i = 0; i < out.length(); i++) {
            char c = out.charAt(i);
            if (c <= 0x20 || c == 0x7f) return null; // control chars / whitespace
        }
        String lower = out.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return out.length() > lower.indexOf("://") + 3 ? out : null;
        }
        if (lower.startsWith("mailto:") || lower.startsWith("tel:")) {
            return out.length() > lower.indexOf(':') + 1 ? out : null;
        }
        if (lower.startsWith("www.")) return "https://" + out;
        if (lower.contains(":")) return null; // any other scheme: reject
        if (out.startsWith("/") || out.startsWith(".")) return null;
        return "https://" + out;
    }

    /** True when the scheme is explicitly allowed (no implicit https prefixing). */
    public static boolean isAllowedExternal(@Nullable String value) {
        if (value == null) return false;
        String out = value.trim();
        String lower = out.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://")
                || lower.startsWith("mailto:") || lower.startsWith("tel:"))) {
            return false;
        }
        return normalizeExternal(out) != null;
    }
}
