package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Channel article inside one plain message body.
 *
 * The transport and the database already carry one HTML string per message, so
 * an article is that string with a small header line:
 *
 * <pre>HGART1
 * Title
 * body html</pre>
 *
 * No schema change and no new stanza type: old clients show the body as text,
 * new ones render the full card.
 */
public final class Article {

    /** First line of an article body. */
    public static final String MARK = "HGART1\n";

    private Article() {}

    @NonNull public static String build(@Nullable String title, @NonNull String bodyHtml) {
        String safeTitle = title == null ? "" : title.replace('\n', ' ').replace('\r', ' ').trim();
        String body = HtmlSanitizer.sanitize(bodyHtml);
        return MARK + safeTitle + "\n" + body;
    }

    public static boolean isArticle(@Nullable String text) {
        return text != null && text.startsWith(MARK);
    }

    /** Title of an article, or {@code null} when the text is not an article. */
    @Nullable public static String title(@NonNull String text) {
        if (!isArticle(text)) return null;
        int start = MARK.length();
        int end = text.indexOf('\n', start);
        if (end < 0) end = text.length();
        return text.substring(start, end).trim();
    }

    /** Body HTML of an article, or an empty string. */
    @NonNull public static String body(@NonNull String text) {
        if (!isArticle(text)) return "";
        int start = text.indexOf('\n', MARK.length());
        if (start < 0) return "";
        return HtmlSanitizer.sanitize(text.substring(start + 1));
    }
}
