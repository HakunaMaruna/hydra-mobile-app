package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Shared search tokenization and tag handling for the bots catalog, the
 * channel/group catalog and the chat list.
 *
 * <p>One normalization contract everywhere (previously each surface had its
 * own): lowercase with {@link Locale#ROOT}, Cyrillic ё folded to е, leading
 * {@code @} stripped from plain tokens, {@code #tag} tokens recognized as
 * tag filters. A query matches an entry iff <em>every</em> token matches
 * (AND semantics), so multi-word queries and "#a #b" behave sanely instead
 * of requiring the literal phrase as one substring.</p>
 *
 * <p>Scoring is field-weighted (exact name &gt; exact username &gt; exact tag
 * &gt; prefix &gt; contains &gt; description), which is the same relevance
 * idea the chat list already used with its 0..3 tiers, generalized. Tag
 * tokens match stored tags exactly or by prefix (prefix keeps search live
 * while the user is still typing "#ne"). Catalogs hold at most a few
 * hundred entries fully in memory, so a linear scan with this scoring is
 * the right-sized "search engine" here — no FTS/index infrastructure.</p>
 *
 * <p>Pure Java (no Android types) so it is unit-testable on the JVM.
 * Deliberately regex-free: the chat list touches this class on every
 * refresh right after login, and Android's ICU regex engine handles
 * {@code \\p{...}} properties differently from the JDK — a static
 * {@code Pattern.compile} here crashed the app on startup on-device
 * while every JVM test stayed green. Manual scanning only.</p>
 */
public final class SearchTokens {
    private SearchTokens() {}

    public static final int MAX_TAGS = 8;
    public static final int MAX_TAG_LEN = 24;

    /** Lowercase (ROOT), fold ё→е, trim. Null-safe. */
    @NonNull public static String fold(@Nullable String s) {
        if (s == null) return "";
        return s.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    /**
     * Canonical form of one stored tag, or "" when invalid: folded, leading
     * '#' stripped, whitespace removed, trailing punctuation stripped, then
     * letters/digits/'_'/'-' only (Cyrillic included), 1..24 chars.
     */
    @NonNull public static String normTag(@NonNull String raw) {
        String t = fold(raw);
        while (t.startsWith("#")) t = t.substring(1);
        t = stripWhitespace(t);
        while (!t.isEmpty() && ".,!?;:".indexOf(t.charAt(t.length() - 1)) >= 0) {
            t = t.substring(0, t.length() - 1);
        }
        if (t.isEmpty() || t.length() > MAX_TAG_LEN) return "";
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '-')) return "";
        }
        return t;
    }

    /** Canonicalize a stored tag list: valid tags only, deduped, capped. */
    @NonNull public static List<String> normalizeTags(@Nullable Iterable<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        for (String item : raw) {
            String t = normTag(item);
            if (!t.isEmpty() && !out.contains(t)) {
                out.add(t);
                if (out.size() >= MAX_TAGS) break;
            }
        }
        return out;
    }

    /** Parse free-form editor input ("#новости, музыка #спорт") into tags. */
    @NonNull public static List<String> parseTagInput(@Nullable String input) {
        List<String> out = new ArrayList<>();
        if (input == null) return out;
        for (String part : splitWords(input, true)) {
            String t = normTag(part);
            if (!t.isEmpty() && !out.contains(t)) {
                out.add(t);
                if (out.size() >= MAX_TAGS) break;
            }
        }
        return out;
    }

    /** Remove every whitespace char (manual replacement for replaceAll). */
    private static String stripWhitespace(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c)) {
                if (sb == null) {
                    sb = new StringBuilder(s.length());
                    sb.append(s, 0, i);
                }
            } else if (sb != null) {
                sb.append(c);
            }
        }
        return sb == null ? s : sb.toString();
    }

    /** Split on whitespace runs (and commas when {@code commas}). */
    private static List<String> splitWords(String s, boolean commas) {
        List<String> parts = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isWhitespace(c) || (commas && c == ',')) {
                if (cur.length() > 0) {
                    parts.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) parts.add(cur.toString());
        return parts;
    }

    /** Editor/storage form: "news, music". */
    @NonNull public static String joinTags(@NonNull List<String> tags) {
        List<String> clean = normalizeTags(tags);
        StringBuilder sb = new StringBuilder();
        for (String t : clean) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(t);
        }
        return sb.toString();
    }

    /** Display form: "#news #music". */
    @NonNull public static String displayTags(@NonNull List<String> tags) {
        List<String> clean = normalizeTags(tags);
        StringBuilder sb = new StringBuilder();
        for (String t : clean) {
            if (sb.length() > 0) sb.append(' ');
            sb.append('#').append(t);
        }
        return sb.toString();
    }

    /** Hashtags embedded in free text (descriptions often carry them).
     *  Manual scan: '#' followed by a run of letters/digits/'_'/'-'. */
    @NonNull public static List<String> extractHashtags(@Nullable String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            if (text.charAt(i) != '#') continue;
            int j = i + 1;
            while (j < n) {
                char c = text.charAt(j);
                if (Character.isLetterOrDigit(c) || c == '_' || c == '-') j++;
                else break;
            }
            if (j > i + 1) {
                String t = normTag(text.substring(i, j));
                if (!t.isEmpty()) out.add(t);
            }
            i = j - 1;
        }
        return out;
    }

    /**
     * Effective searchable tags: stored tags plus hashtags extracted from
     * the given texts (name/description/about). Capped like stored tags.
     */
    @NonNull public static List<String> withExtracted(@NonNull List<String> stored, @Nullable String... texts) {
        Set<String> seen = new LinkedHashSet<>(normalizeTags(stored));
        if (texts != null) {
            for (String text : texts) {
                for (String t : extractHashtags(text)) {
                    if (seen.size() >= MAX_TAGS && !seen.contains(t)) break;
                    seen.add(t);
                }
            }
        }
        return new ArrayList<>(seen);
    }

    /**
     * Query tokens, normalized. Tag tokens keep a leading '#' marker so
     * callers can tell filters from free text; plain tokens lose any
     * leading '@'. Empty query → empty list.
     */
    @NonNull public static List<String> tokenize(@Nullable String query) {
        List<String> out = new ArrayList<>();
        if (query == null) return out;
        String trimmed = query.trim();
        if (trimmed.isEmpty()) return out;
        for (String part : splitWords(trimmed, false)) {
            if (part.isEmpty()) continue;
            if (part.startsWith("#")) {
                String t = normTag(part);
                // A half-typed tag ("#") or invalid token is dropped rather
                // than blanking the whole result list mid-typing.
                if (!t.isEmpty()) out.add("#" + t);
            } else {
                String t = fold(part);
                if (t.startsWith("@")) t = t.substring(1).trim();
                while (!t.isEmpty() && ".,!?;:".indexOf(t.charAt(t.length() - 1)) >= 0) {
                    t = t.substring(0, t.length() - 1);
                }
                if (!t.isEmpty()) out.add(t);
            }
        }
        return out;
    }

    public static boolean isTagToken(@Nullable String token) {
        return token != null && token.startsWith("#");
    }

    /**
     * Score one entry against a raw query; -1 means "does not match".
     * Every token must match (AND). Weights: exact name 100, exact
     * username 90, name prefix 60, exact tag 50, username prefix 45,
     * name contains 40, tag-token prefix 35, tag prefix 30, tag contains
     * 25, description/text contains 10. Tag tokens ("#foo") only ever
     * match tags (exact or prefix) — they are filters, not free text.
     */
    public static int score(@NonNull String query, @NonNull String name, @NonNull String subName,
                            @NonNull List<String> tags, @NonNull String text) {
        List<String> tokens = tokenize(query);
        if (tokens.isEmpty()) return 0;
        String n = fold(name);
        String u = fold(subName);
        String x = fold(text);
        List<String> tg = normalizeTags(tags);
        int total = 0;
        for (String tok : tokens) {
            int s = isTagToken(tok)
                    ? tagTokenScore(tok.substring(1), tg)
                    : textTokenScore(tok, n, u, tg, x);
            if (s < 0) return -1;
            total += s;
        }
        return total;
    }

    public static boolean matches(@NonNull String query, @NonNull String name, @NonNull String subName,
                                  @NonNull List<String> tags, @NonNull String text) {
        return score(query, name, subName, tags, text) >= 0;
    }

    private static int tagTokenScore(String tag, List<String> tags) {
        boolean prefix = false;
        for (String t : tags) {
            if (t.equals(tag)) return 50;
            if (t.startsWith(tag)) prefix = true;
        }
        return prefix ? 35 : -1;
    }

    private static int textTokenScore(String tok, String name, String sub, List<String> tags, String text) {
        if (name.equals(tok)) return 100;
        if (sub.equals(tok)) return 90;
        if (!name.isEmpty() && name.startsWith(tok)) return 60;
        for (String t : tags) {
            if (t.equals(tok)) return 50;
        }
        if (!sub.isEmpty() && sub.startsWith(tok)) return 45;
        if (name.contains(tok)) return 40;
        boolean tagPrefix = false;
        boolean tagContains = false;
        for (String t : tags) {
            if (t.startsWith(tok)) tagPrefix = true;
            else if (t.contains(tok)) tagContains = true;
        }
        if (tagPrefix) return 30;
        if (tagContains) return 25;
        if (text.contains(tok)) return 10;
        return -1;
    }

    /** Shared immutable empty list for call sites without tags. */
    @NonNull public static List<String> noTags() {
        return Collections.emptyList();
    }
}
