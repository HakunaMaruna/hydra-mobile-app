package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Strict allowlist sanitizer for article HTML before it reaches a WebView or
 * the native card renderer.
 *
 * <p>Article bodies come from other users/channels and are stored as one HTML
 * string. Rendering them through Android's {@code Html.fromHtml} does not run
 * scripts, but the editor runs a JavaScript-enabled WebView with a bridge and
 * the card extracts images/buttons with regexes. A single sanitizer keeps both
 * paths on the small markup subset the editor actually produces:
 * headings, paragraphs, emphasis, links, images, quotes, lists, tables and
 * button rows. Everything else (script/style/iframe/svg/math/forms, event
 * handlers, javascript:/data:/file: URLs and dangerous CSS) is removed or
 * escaped, fail closed.
 */
public final class HtmlSanitizer {

    /** Upper bound for an article body accepted for sanitizing. */
    public static final int MAX_INPUT_CHARS = 512 * 1024;

    private static final Set<String> ALLOWED_TAGS = new HashSet<>(Arrays.asList(
            "a", "b", "strong", "i", "em", "u", "s", "strike", "del",
            "code", "tt", "pre", "blockquote", "p", "br", "hr",
            "h1", "h2", "h3", "h4", "h5", "h6",
            "ul", "ol", "li", "table", "thead", "tbody", "tfoot", "tr", "th", "td",
            "img", "font", "span", "div", "sub", "sup"));

    private static final Set<String> VOID_TAGS = new HashSet<>(Arrays.asList(
            "br", "hr", "img"));

    /** Tags whose whole content is dropped, not just the tag itself. */
    private static final Set<String> DROP_CONTENT_TAGS = new HashSet<>(Arrays.asList(
            "script", "style", "iframe", "object", "embed", "svg", "math",
            "template", "noscript", "textarea", "title", "xmp", "plaintext",
            "form", "select", "option", "button", "canvas", "audio", "video",
            "source", "track", "applet", "frame", "frameset"));

    private static final Set<String> SAFE_LAYOUTS = new HashSet<>(Arrays.asList(
            "1", "row2", "col2", "col3", "row2col1"));

    private static final Set<String> SAFE_STYLE_TAGS = new HashSet<>(Arrays.asList(
            "p", "h1", "h2", "h3", "h4", "h5", "h6",
            "blockquote", "li", "td", "th", "span", "div", "font"));

    private static final Pattern HEX_COLOR = Pattern.compile("#[0-9A-Fa-f]{3,8}");
    private static final Pattern RGB_COLOR = Pattern.compile(
            "rgba?\\(\\s*\\d{1,3}\\s*,\\s*\\d{1,3}\\s*,\\s*\\d{1,3}"
                    + "(?:\\s*,\\s*(?:0|1|0?\\.\\d{1,3}))?\\s*\\)");
    private static final Pattern NAMED_COLOR = Pattern.compile("[a-z]{3,20}");

    private HtmlSanitizer() {}

    /**
     * Return a safe HTML string built only from the allowlisted subset.
     * Never returns {@code null}; malformed markup is escaped or removed.
     */
    @NonNull public static String sanitize(@Nullable String html) {
        if (html == null || html.isEmpty()) return "";
        String input = html.length() > MAX_INPUT_CHARS
                ? html.substring(0, MAX_INPUT_CHARS) : html;
        StringBuilder out = new StringBuilder(input.length());
        int n = input.length();
        int i = 0;
        while (i < n) {
            char c = input.charAt(i);
            if (c != '<') {
                if (c == 0) { i++; continue; }
                out.append(c);
                i++;
                continue;
            }
            // Comments: drop the whole comment, including its body.
            if (input.startsWith("<!--", i)) {
                int end = input.indexOf("-->", i + 4);
                i = end < 0 ? n : end + 3;
                continue;
            }
            // Doctype / XML processing instruction / CDATA: drop.
            if (i + 1 < n) {
                char nx = input.charAt(i + 1);
                if (nx == '!' || nx == '?') {
                    if (input.regionMatches(true, i, "<![CDATA[", 0, 9)) {
                        int end = input.indexOf("]]>", i + 9);
                        i = end < 0 ? n : end + 3;
                    } else {
                        int end = input.indexOf('>', i + 2);
                        i = end < 0 ? n : end + 1;
                    }
                    continue;
                }
            }
            int j = i + 1;
            boolean closing = false;
            if (j < n && input.charAt(j) == '/') {
                closing = true;
                j++;
            }
            int nameStart = j;
            while (j < n && isTagNameChar(input.charAt(j))) j++;
            if (j == nameStart) {
                // Not a tag after all: render the '<' as text.
                out.append("&lt;");
                i++;
                continue;
            }
            String name = input.substring(nameStart, j).toLowerCase(Locale.ROOT);
            int attrStart = j;
            boolean foundEnd = false;
            char quote = 0;
            for (; j < n; j++) {
                char ch = input.charAt(j);
                if (quote != 0) {
                    if (ch == quote) quote = 0;
                } else if (ch == '"' || ch == '\'') {
                    quote = ch;
                } else if (ch == '>') {
                    foundEnd = true;
                    break;
                } else if (ch == '<') {
                    // A '<' inside an unfinished tag: treat the current one as text.
                    break;
                }
            }
            if (!foundEnd) {
                out.append("&lt;");
                i++;
                continue;
            }
            String attrText = input.substring(attrStart, j);
            i = j + 1;

            if (closing) {
                if (ALLOWED_TAGS.contains(name) && !VOID_TAGS.contains(name)) {
                    out.append("</").append(name).append('>');
                }
                continue;
            }
            if (DROP_CONTENT_TAGS.contains(name)) {
                i = skipUntilClosingTag(input, i, name);
                continue;
            }
            if (!ALLOWED_TAGS.contains(name)) {
                // Unknown/unsupported tag: drop the tag, keep its text children.
                continue;
            }

            List<String[]> attrs = parseAttributes(attrText);
            StringBuilder attrOut = new StringBuilder();
            if ("a".equals(name)) {
                if (hasClassToken(firstAttribute(attrs, "class"), "hg-btn")) {
                    appendAttribute(attrOut, "class", "hg-btn");
                }
                String href = firstAttribute(attrs, "href");
                String safeHref = safeHref(href);
                if (safeHref != null) appendAttribute(attrOut, "href", safeHref);
                String color = cleanHexColor(firstAttribute(attrs, "data-color"));
                if (color != null) appendAttribute(attrOut, "data-color", color);
            } else if ("p".equals(name)) {
                if (hasClassToken(firstAttribute(attrs, "class"), "hg-btns")) {
                    appendAttribute(attrOut, "class", "hg-btns");
                }
                String layout = decodeEntities(firstAttribute(attrs, "data-layout"));
                if (layout != null) {
                    layout = layout.trim();
                    if (SAFE_LAYOUTS.contains(layout)) {
                        appendAttribute(attrOut, "data-layout", layout);
                    }
                }
            } else if ("table".equals(name)) {
                if (hasClassToken(firstAttribute(attrs, "class"), "hg-table")) {
                    appendAttribute(attrOut, "class", "hg-table");
                }
            } else if ("img".equals(name)) {
                String src = safeImageSrc(firstAttribute(attrs, "src"));
                if (src != null) appendAttribute(attrOut, "src", src);
                String alt = firstAttribute(attrs, "alt");
                if (alt != null) {
                    String cleanAlt = stripControls(decodeEntities(alt));
                    if (cleanAlt.length() > 500) cleanAlt = cleanAlt.substring(0, 500);
                    appendAttribute(attrOut, "alt", cleanAlt);
                }
            } else if ("font".equals(name)) {
                String color = cleanHexColor(firstAttribute(attrs, "color"));
                if (color != null) appendAttribute(attrOut, "color", color);
            }
            if (SAFE_STYLE_TAGS.contains(name)) {
                String style = sanitizeStyle(decodeEntities(firstAttribute(attrs, "style")));
                if (style != null) appendAttribute(attrOut, "style", style);
            }

            out.append('<').append(name).append(attrOut).append('>');
        }
        return out.toString();
    }

    private static boolean isTagNameChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9');
    }

    private static int skipUntilClosingTag(String html, int from, String name) {
        int n = html.length();
        int i = from;
        while (i < n) {
            int lt = html.indexOf('<', i);
            if (lt < 0) return n;
            if (lt + 2 + name.length() <= n && html.charAt(lt + 1) == '/'
                    && html.regionMatches(true, lt + 2, name, 0, name.length())) {
                int after = lt + 2 + name.length();
                if (after >= n) return n;
                char c = html.charAt(after);
                if (c == '>' || Character.isWhitespace(c) || c == '/') {
                    int gt = html.indexOf('>', after);
                    return gt < 0 ? n : gt + 1;
                }
            }
            i = lt + 1;
        }
        return n;
    }

    private static List<String[]> parseAttributes(String text) {
        List<String[]> attrs = new ArrayList<>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '\0') {
                i++;
                continue;
            }
            int ns = i;
            while (i < n) {
                char ch = text.charAt(i);
                if (Character.isWhitespace(ch) || ch == '=' || ch == '/'
                        || ch == '>' || ch == '<' || ch == '"' || ch == '\'') {
                    break;
                }
                i++;
            }
            if (i == ns) {
                i++;
                continue;
            }
            String name = text.substring(ns, i).toLowerCase(Locale.ROOT);
            while (i < n && Character.isWhitespace(text.charAt(i))) i++;
            String value = null;
            if (i < n && text.charAt(i) == '=') {
                i++;
                while (i < n && Character.isWhitespace(text.charAt(i))) i++;
                if (i < n && (text.charAt(i) == '"' || text.charAt(i) == '\'')) {
                    char q = text.charAt(i++);
                    int vs = i;
                    while (i < n && text.charAt(i) != q) i++;
                    value = text.substring(vs, i);
                    if (i < n) i++;
                } else {
                    int vs = i;
                    while (i < n && !Character.isWhitespace(text.charAt(i))
                            && text.charAt(i) != '>') {
                        i++;
                    }
                    value = text.substring(vs, i);
                    if (value.endsWith("/")) value = value.substring(0, value.length() - 1);
                }
            }
            attrs.add(new String[]{name, value});
        }
        return attrs;
    }

    private static String firstAttribute(List<String[]> attrs, String name) {
        for (String[] attr : attrs) {
            if (name.equals(attr[0])) return attr[1];
        }
        return null;
    }

    private static String safeHref(String raw) {
        if (raw == null) return null;
        String value = decodeEntities(raw).trim();
        if (value.isEmpty()) return null;
        if (value.startsWith("#") || value.startsWith("?")
                || value.startsWith("/") || value.startsWith(".")) return null;
        return SafeUrl.normalizeExternal(value);
    }

    private static String safeImageSrc(String raw) {
        if (raw == null) return null;
        String value = decodeEntities(raw).trim();
        if (!SafeUrl.isAllowedExternal(value)) return null;
        String safe = SafeUrl.normalizeExternal(value);
        if (safe == null) return null;
        String lower = safe.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return null;
        return safe;
    }

    private static String cleanHexColor(String raw) {
        if (raw == null) return null;
        String value = decodeEntities(raw).trim();
        return HEX_COLOR.matcher(value).matches() ? value : null;
    }

    private static boolean hasClassToken(String raw, String token) {
        if (raw == null) return false;
        String value = decodeEntities(raw);
        String[] parts = value.trim().split("\\s+");
        for (String part : parts) {
            if (token.equals(part)) return true;
        }
        return false;
    }

    private static String sanitizeStyle(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        StringBuilder out = new StringBuilder();
        String[] declarations = raw.split(";");
        for (String declaration : declarations) {
            int colon = declaration.indexOf(':');
            if (colon <= 0) continue;
            String prop = declaration.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = declaration.substring(colon + 1).trim();
            if (value.isEmpty() || value.length() > 64) continue;
            String lowerVal = value.toLowerCase(Locale.ROOT);
            boolean ok;
            if ("color".equals(prop) || "background-color".equals(prop)
                    || "background".equals(prop)) {
                ok = isSafeCssColor(value, lowerVal);
            } else if ("text-align".equals(prop)) {
                ok = "left".equals(lowerVal) || "center".equals(lowerVal)
                        || "right".equals(lowerVal) || "justify".equals(lowerVal);
            } else if ("font-weight".equals(prop)) {
                ok = "bold".equals(lowerVal) || "normal".equals(lowerVal)
                        || "600".equals(lowerVal) || "700".equals(lowerVal);
            } else if ("font-style".equals(prop)) {
                ok = "italic".equals(lowerVal) || "normal".equals(lowerVal);
            } else if ("text-decoration".equals(prop)) {
                ok = "underline".equals(lowerVal) || "line-through".equals(lowerVal)
                        || "none".equals(lowerVal);
            } else {
                ok = false;
            }
            if (!ok) continue;
            if (out.length() > 0) out.append(';');
            out.append(prop).append(':').append(value);
        }
        return out.length() == 0 ? null : out.toString();
    }

    private static boolean isSafeCssColor(String value, String lower) {
        if (HEX_COLOR.matcher(value).matches()) return true;
        if (RGB_COLOR.matcher(lower).matches()) return true;
        return NAMED_COLOR.matcher(lower).matches();
    }

    private static String stripControls(String value) {
        if (value == null) return "";
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\0' || c == '\n' || c == '\r' || c == '\t') out.append(' ');
            else if (c >= 0x20 && c != 0x7f) out.append(c);
        }
        return out.toString();
    }

    private static void appendAttribute(StringBuilder out, String name, String value) {
        out.append(' ').append(name).append("=\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '"': out.append("&quot;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                default: out.append(c);
            }
        }
        out.append('"');
    }

    /**
     * Decode numeric and the few named entities that matter for URL/scheme
     * checks. Unknown entities are kept literally; {@link #appendAttribute}
     * escapes the ampersand again, so they cannot become markup.
     */
    private static String decodeEntities(String raw) {
        if (raw == null) return null;
        if (raw.indexOf('&') < 0) return raw;
        StringBuilder out = new StringBuilder(raw.length());
        int i = 0;
        int n = raw.length();
        while (i < n) {
            char c = raw.charAt(i);
            if (c != '&') {
                out.append(c);
                i++;
                continue;
            }
            int semi = raw.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 12) {
                out.append(c);
                i++;
                continue;
            }
            String ent = raw.substring(i + 1, semi);
            boolean consumed = true;
            try {
                if (ent.startsWith("#x") || ent.startsWith("#X")) {
                    int cp = Integer.parseInt(ent.substring(2), 16);
                    appendCodePoint(out, cp, raw, i, semi);
                } else if (ent.startsWith("#")) {
                    int cp = Integer.parseInt(ent.substring(1), 10);
                    appendCodePoint(out, cp, raw, i, semi);
                } else if ("amp".equals(ent)) {
                    out.append('&');
                } else if ("lt".equals(ent)) {
                    out.append('<');
                } else if ("gt".equals(ent)) {
                    out.append('>');
                } else if ("quot".equals(ent)) {
                    out.append('"');
                } else if ("apos".equals(ent)) {
                    out.append('\'');
                } else if ("colon".equals(ent)) {
                    out.append(':');
                } else if ("sol".equals(ent)) {
                    out.append('/');
                } else if ("bsol".equals(ent)) {
                    out.append('\\');
                } else if ("Tab".equals(ent)) {
                    out.append('\t');
                } else if ("NewLine".equals(ent)) {
                    out.append('\n');
                } else if ("nbsp".equals(ent)) {
                    out.append(' ');
                } else {
                    consumed = false;
                }
            } catch (Throwable ignored) {
                consumed = false;
            }
            if (consumed) {
                i = semi + 1;
            } else {
                out.append('&');
                i++;
            }
        }
        return out.toString();
    }

    private static void appendCodePoint(StringBuilder out, int cp, String raw, int start, int semi) {
        if (cp > 0 && cp <= 0x10FFFF && !(cp >= 0xD800 && cp <= 0xDFFF)) {
            out.appendCodePoint(cp);
        } else {
            out.append(raw, start, semi + 1);
        }
    }
}
