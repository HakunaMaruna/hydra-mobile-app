package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.text.Editable;
import android.text.Html;
import android.text.Layout;
import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextWatcher;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.BackgroundColorSpan;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.LineBackgroundSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.SubscriptSpan;
import android.text.style.SuperscriptSpan;
import android.text.style.TypefaceSpan;
import android.text.style.UnderlineSpan;
import android.text.style.URLSpan;
import android.widget.EditText;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * Visual rich-text formatting for the composer.
 *
 * The user never sees markup: every style is a {@link Spanned} span inside the
 * input field. On send the spans are serialized to the small, safe HTML subset
 * the app already transports and renders.
 */
public final class RichText {

    private RichText() {}

    public enum Style { BOLD, ITALIC, UNDERLINE, STRIKE, MONO, CODE_BLOCK, SPOILER, QUOTE, QUOTE_FOLD }

    /** Sentinel colour used only in transit between editor and message list. */
    public static final int SPOILER_COLOR = 0xFF010203;

    private static final int CODE_BG = 0x22808A99;

    // ---------------------------------------------------------------- spans

    /** Inline monospace (telegram "mono"). */
    public static final class Mono extends TypefaceSpan {
        public Mono() { super("monospace"); }
    }

    /** Multi-line code block: monospace with a soft background. */
    public static final class CodeBlock extends CharacterStyle {
        @Override public void updateDrawState(TextPaint tp) {
            tp.setTypeface(Typeface.MONOSPACE);
            tp.bgColor = CODE_BG;
        }
    }

    /** Hidden text that can be revealed with a tap in the message list. */
    public static final class Spoiler extends CharacterStyle {
        private boolean revealed;
        public boolean isRevealed() { return revealed; }
        public void reveal() { revealed = true; }
        @Override public void updateDrawState(TextPaint tp) {
            if (revealed) {
                tp.bgColor = CODE_BG;
            } else {
                tp.setColor(0x00000000);
                tp.bgColor = 0xFF8A8F98;
            }
        }
    }

    /**
     * Paragraph heading used by the article editor. Serialized as h1/h2 so the
     * channel feed shows it as a real heading, not as inline bold text.
     */
    public static final class Heading extends android.text.style.MetricAffectingSpan {
        private final int level;
        public Heading(int level) { this.level = Math.max(1, Math.min(2, level)); }
        public int level() { return level; }
        @Override public void updateDrawState(TextPaint tp) { applyHeading(tp); }
        @Override public void updateMeasureState(TextPaint tp) { applyHeading(tp); }
        private void applyHeading(TextPaint tp) {
            tp.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            float density = Resources.getSystem().getDisplayMetrics().scaledDensity;
            tp.setTextSize(density * (level == 1 ? 23f : 18f));
        }
    }

    /**
     * Quote: a soft grey plate inside the bubble with a multicolour bar on the
     * left. Paragraph style used by the editor, the message list and previews.
     */
    public static final class Quote implements LeadingMarginSpan, LineBackgroundSpan {

        /** Plate colour, translucent so it reads on light and dark bubbles. */
        private static final int PLATE = 0x2E808A99;
        /** Bar gradient: mint, brand blue, violet. */
        private static final int[] BAR_COLORS = {0xFF2EE0BE, 0xFF5A6270, 0xFFA78BFA};

        private final boolean fold;
        /** Editor mode: draw only the accent bar, no filled plate (avoids
         *  plate-edge clipping artifacts while typing/selecting). */
        private final boolean barOnly;
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Shader barShader;
        private int shaderTop = Integer.MIN_VALUE;
        private int shaderBottom = Integer.MIN_VALUE;

        public Quote(boolean fold) { this(fold, false); }
        public Quote(boolean fold, boolean barOnly) { this.fold = fold; this.barOnly = barOnly; }
        public boolean isFold() { return fold; }
        public boolean isBarOnly() { return barOnly; }

        private static int dp(float value) {
            return Math.round(Resources.getSystem().getDisplayMetrics().density * value);
        }

        @Override public int getLeadingMargin(boolean first) { return dp(14); }

        /** Nothing to draw in the margin: the plate and bar come from drawBackground. */
        @Override public void drawLeadingMargin(Canvas c, Paint p, int x, int dir, int top,
                                               int baseline, int bottom, CharSequence text,
                                               int start, int end, boolean first, Layout layout) {
        }

        @Override public void drawBackground(Canvas c, Paint p, int left, int right, int top,
                                            int baseline, int bottom, CharSequence text,
                                            int start, int end, int lineNumber) {
            if (right <= left) return;
            int radius = dp(8);
            int plateLeft = left + dp(2);
            int plateRight = right - dp(2);

            boolean firstLine = start <= 0 || text.charAt(start - 1) == '\n';
            boolean lastLine = end >= text.length() || text.charAt(end) == '\n';
            // Lines sit edge to edge: the plate is translucent, so any overlap
            // between neighbouring lines would show as a darker stripe.
            // No outward extension: it bleeds into the neighbouring line's
            // glyph area and makes adjacent quote blocks look stacked.
            int plateTop = top;
            int plateBottom = bottom;

            if (!barOnly) {
                Paint.Style oldStyle = p.getStyle();
                int oldColor = p.getColor();
                p.setStyle(Paint.Style.FILL);
                p.setColor(PLATE);
                Path plate = new Path();
                plate.addRoundRect(plateLeft, plateTop, plateRight, plateBottom,
                        cornerRadii(firstLine, lastLine, radius), Path.Direction.CW);
                c.drawPath(plate, p);
                p.setStyle(oldStyle);
                p.setColor(oldColor);
            }

            int barLeft = plateLeft + dp(4);
            Rect clip = c.getClipBounds();
            if (barShader == null || shaderTop != clip.top || shaderBottom != clip.bottom) {
                barShader = new LinearGradient(0, clip.top, 0,
                        Math.max(clip.bottom, clip.top + 1), BAR_COLORS, null,
                        Shader.TileMode.CLAMP);
                shaderTop = clip.top;
                shaderBottom = clip.bottom;
            }
            barPaint.setShader(barShader);
            Path bar = new Path();
            bar.addRoundRect(barLeft, plateTop, barLeft + dp(3), plateBottom,
                    cornerRadii(firstLine, lastLine, dp(2)), Path.Direction.CW);
            c.drawPath(bar, barPaint);
        }

        /** Round only the outer corners, so joined lines read as one plate. */
        private static float[] cornerRadii(boolean first, boolean last, float radius) {
            float[] radii = new float[8];
            if (first) {
                radii[0] = radius;
                radii[1] = radius;
                radii[2] = radius;
                radii[3] = radius;
            }
            if (last) {
                radii[4] = radius;
                radii[5] = radius;
                radii[6] = radius;
                radii[7] = radius;
            }
            return radii;
        }
    }

    // ---------------------------------------------------------------- headings

    /** Toggle a heading on every selected line (or the line at the caret). */
    public static void toggleHeading(@Nullable EditText input, int level) {
        if (input == null) return;
        Editable text = input.getText();
        if (text == null) return;
        int[] range = actionRange(input);
        int a = range[0];
        int b = range[1];
        int lineStart = 0;
        for (int i = Math.max(0, a - 1); i >= 0 && i < text.length(); i--) {
            if (text.charAt(i) == '\n') { lineStart = i + 1; break; }
        }
        int lineEnd = text.length();
        for (int i = Math.min(b, text.length()); i < text.length(); i++) {
            if (text.charAt(i) == '\n') { lineEnd = i; break; }
        }
        if (lineEnd <= lineStart) return;
        boolean already = false;
        for (Heading h : text.getSpans(lineStart, lineEnd, Heading.class)) {
            if (h.level() == level && text.getSpanStart(h) <= lineStart
                    && text.getSpanEnd(h) >= lineEnd) already = true;
            text.removeSpan(h);
        }
        if (!already) {
            text.setSpan(new Heading(level), lineStart, lineEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        try { input.setSelection(lineEnd); } catch (Throwable ignored) {}
    }

    /** Range of the selection, or the caret when the field has no focus. */
    private static int[] actionRange(EditText input) {
        int s = input.getSelectionStart();
        int e = input.getSelectionEnd();
        if (s < 0) s = 0;
        if (e < 0) e = s;
        return new int[]{Math.min(s, e), Math.max(s, e)};
    }

    // ---------------------------------------------------------------- toggles

    public static boolean isActive(@Nullable EditText input, @NonNull Style style) {
        if (input == null) return false;
        Editable text = input.getText();
        if (text == null) return false;
        int pos = input.getSelectionStart();
        if (pos < 0) pos = 0;
        return isActiveAt(text, pos, style);
    }

    private static boolean isActiveAt(Spanned text, int pos, Style style) {
        int len = text.length();
        int a = Math.max(0, Math.min(len, pos - 1));
        int b = Math.max(0, Math.min(len, pos + 1));
        Object[] spans = text.getSpans(a, b, Object.class);
        for (Object span : spans) {
            int s = text.getSpanStart(span);
            int e = text.getSpanEnd(span);
            if (s > pos || e < pos) continue;
            if (matches(span, style)) return true;
        }
        return false;
    }

    private static boolean matches(Object span, Style style) {
        switch (style) {
            case BOLD:
                return span instanceof StyleSpan
                        && (((StyleSpan) span).getStyle() & Typeface.BOLD) != 0;
            case ITALIC:
                return span instanceof StyleSpan
                        && (((StyleSpan) span).getStyle() & Typeface.ITALIC) != 0;
            case UNDERLINE: return span instanceof UnderlineSpan;
            case STRIKE: return span instanceof StrikethroughSpan;
            case MONO: return span instanceof Mono;
            case CODE_BLOCK: return span instanceof CodeBlock;
            case SPOILER: return span instanceof Spoiler;
            case QUOTE: return span instanceof Quote && !((Quote) span).isFold();
            case QUOTE_FOLD: return span instanceof Quote && ((Quote) span).isFold();
            default: return false;
        }
    }

    /** Apply or remove {@code style} on the given range, or at the caret when the range is empty. */
    public static void toggle(@Nullable EditText input, @NonNull Style style, int start, int end) {
        if (input == null) return;
        Editable text = input.getText();
        if (text == null) return;
        if (start < 0) start = text.length();
        if (end < 0) end = start;
        int a = Math.min(start, end);
        int b = Math.max(start, end);

        if (style == Style.QUOTE || style == Style.QUOTE_FOLD) {
            toggleQuote(input, text, a, b, style == Style.QUOTE_FOLD);
            return;
        }
        if (style == Style.CODE_BLOCK) {
            toggleBlock(input, text, a, b);
            return;
        }

        boolean active = isActiveAt(text, a, style);
        if (b > a) {
            if (active) removeStyle(text, a, b, style);
            else applySpan(text, style, a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            Object[] spans = text.getSpans(a, a, Object.class);
            boolean pending = false;
            for (Object s : spans) {
                if (text.getSpanStart(s) == a && text.getSpanEnd(s) == a && matches(s, style)) {
                    text.removeSpan(s);
                    pending = true;
                }
            }
            if (!pending) applySpan(text, style, a, a, Spanned.SPAN_EXCLUSIVE_INCLUSIVE);
        }
        try { input.setSelection(b > a ? b : a); } catch (Throwable ignored) {}
    }

    private static void toggleQuote(EditText input, Editable text, int a, int b, boolean fold) {
        int lineStart = 0;
        for (int i = Math.max(0, Math.min(a, text.length()) - 1); i >= 0; i--) {
            if (text.charAt(i) == '\n') { lineStart = i + 1; break; }
        }
        int lineEnd = text.length();
        for (int i = Math.min(b, text.length()); i < text.length(); i++) {
            if (text.charAt(i) == '\n') { lineEnd = i; break; }
        }
        Quote[] quotes = text.getSpans(lineStart, lineEnd, Quote.class);
        boolean covered = false;
        for (Quote q : quotes) {
            if (text.getSpanStart(q) <= lineStart && text.getSpanEnd(q) >= lineEnd
                    && q.isFold() == fold) {
                covered = true;
                text.removeSpan(q);
            }
        }
        if (!covered) text.setSpan(new Quote(fold, true), lineStart, lineEnd, Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        try { input.setSelection(b); } catch (Throwable ignored) {}
    }

    /** Convert loaded quote spans to editor bar-only rendering (no plate). */
    public static void makeEditorQuotesBarOnly(@Nullable Editable text) {
        if (text == null) return;
        try {
            for (Quote q : text.getSpans(0, text.length(), Quote.class)) {
                if (q.isBarOnly()) continue;
                int st = text.getSpanStart(q);
                int en = text.getSpanEnd(q);
                int fl = text.getSpanFlags(q);
                boolean fd = q.isFold();
                text.removeSpan(q);
                if (en > st) text.setSpan(new Quote(fd, true), st, en, fl);
            }
        } catch (Throwable ignored) {}
    }

    private static void toggleBlock(EditText input, Editable text, int a, int b) {
        if (b <= a) {
            Object[] spans = text.getSpans(a, a, CodeBlock.class);
            boolean removed = false;
            for (Object s : spans) {
                if (text.getSpanStart(s) == a && text.getSpanEnd(s) == a) {
                    text.removeSpan(s);
                    removed = true;
                }
            }
            if (!removed) text.setSpan(new CodeBlock(), a, a, Spanned.SPAN_EXCLUSIVE_INCLUSIVE);
            return;
        }
        boolean active = false;
        CodeBlock[] spans = text.getSpans(a, b, CodeBlock.class);
        for (CodeBlock s : spans) {
            if (text.getSpanStart(s) <= a && text.getSpanEnd(s) >= b) active = true;
            text.removeSpan(s);
        }
        if (!active) text.setSpan(new CodeBlock(), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        try { input.setSelection(b); } catch (Throwable ignored) {}
    }

    /** Add a link on the given range, or insert the URL as its own label at the caret. */
    public static void applyLink(@Nullable EditText input, @Nullable String url, int start, int end) {
        if (input == null) return;
        url = com.haligali.messenger.util.SafeUrl.normalizeExternal(url);
        if (url == null) return;
        Editable text = input.getText();
        if (text == null) return;
        if (start < 0) start = text.length();
        if (end < 0) end = start;
        int a = Math.min(start, end);
        int b = Math.max(start, end);
        if (b > a) {
            for (URLSpan old : text.getSpans(a, b, URLSpan.class)) text.removeSpan(old);
            text.setSpan(new URLSpan(url), a, b, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        } else {
            String label = url;
            text.insert(a, label);
            text.setSpan(new URLSpan(url), a, a + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            try { input.setSelection(a + label.length()); } catch (Throwable ignored) {}
        }
    }

    /** Reset formatting on the selection, or the whole message when nothing is selected. */
    /** Reset formatting on the given range, or on the whole text when the range is empty. */
    public static void clearFormatting(@Nullable EditText input, int start, int end) {
        if (input == null) return;
        Editable text = input.getText();
        if (text == null) return;
        if (start < 0) start = 0;
        if (end < 0) end = text.length();
        if (end <= start) { start = 0; end = text.length(); }
        for (Object span : text.getSpans(start, end, Object.class)) {
            if (span instanceof StyleSpan || span instanceof UnderlineSpan
                    || span instanceof StrikethroughSpan || span instanceof Mono
                    || span instanceof CodeBlock || span instanceof Spoiler
                    || span instanceof Quote || span instanceof URLSpan
                    || span instanceof Heading) {
                text.removeSpan(span);
            }
        }
    }

    private static void applySpan(Editable text, Style style, int a, int b, int flags) {
        Object span;
        switch (style) {
            case BOLD: span = new StyleSpan(Typeface.BOLD); break;
            case ITALIC: span = new StyleSpan(Typeface.ITALIC); break;
            case UNDERLINE: span = new UnderlineSpan(); break;
            case STRIKE: span = new StrikethroughSpan(); break;
            case MONO: span = new Mono(); break;
            case CODE_BLOCK: span = new CodeBlock(); break;
            case SPOILER: span = new Spoiler(); break;
            default: return;
        }
        text.setSpan(span, a, b, flags);
    }

    private static void removeStyle(Editable text, int a, int b, Style style) {
        if (style == Style.BOLD || style == Style.ITALIC) {
            int bit = style == Style.BOLD ? Typeface.BOLD : Typeface.ITALIC;
            for (StyleSpan span : text.getSpans(a, b, StyleSpan.class)) {
                int st = span.getStyle();
                if ((st & bit) == 0) continue;
                int s = Math.max(a, text.getSpanStart(span));
                int e = Math.min(b, text.getSpanEnd(span));
                int flags = text.getSpanFlags(span);
                text.removeSpan(span);
                int rest = st & ~bit;
                if (rest != 0 && e > s) text.setSpan(new StyleSpan(rest), s, e, flags);
            }
            return;
        }
        Class<?> type = style == Style.UNDERLINE ? UnderlineSpan.class
                : style == Style.STRIKE ? StrikethroughSpan.class
                : style == Style.MONO ? Mono.class
                : style == Style.CODE_BLOCK ? CodeBlock.class
                : style == Style.SPOILER ? Spoiler.class
                : Quote.class;
        for (Object span : text.getSpans(a, b, type)) {
            if (style != Style.SPOILER && span instanceof Quote) {
                if (((Quote) span).isFold()) continue;
            }
            text.removeSpan(span);
        }
    }

    // ---------------------------------------------------------------- serializer

    private static final class Tag {
        final String open;
        Tag(String open) { this.open = open; }
        @Override public boolean equals(Object o) {
            return o instanceof Tag && ((Tag) o).open.equals(open);
        }
        @Override public int hashCode() { return open.hashCode(); }
    }

    /** Spans to the safe HTML subset the transport and the message list know. */
    public static String toHtml(CharSequence source) {
        if (source == null) return "";
        SpannableStringBuilder text = new SpannableStringBuilder(source);
        if (text.length() == 0) return "";

        java.util.TreeSet<Integer> boundSet = new java.util.TreeSet<>();
        boundSet.add(0);
        boundSet.add(text.length());
        for (Object span : text.getSpans(0, text.length(), Object.class)) {
            if (!serializable(span)) continue;
            int s = text.getSpanStart(span);
            int e = text.getSpanEnd(span);
            if (s < 0 || e <= s || e > text.length()) continue;
            boundSet.add(s);
            boundSet.add(e);
        }
        List<Integer> bounds = new ArrayList<>(boundSet);
        List<Tag> prev = new ArrayList<>();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i + 1 < bounds.size(); i++) {
            int a = bounds.get(i);
            int b = bounds.get(i + 1);
            List<Tag> cur = tagsAt(text, a, b);
            int keep = 0;
            while (keep < prev.size() && keep < cur.size() && prev.get(keep).equals(cur.get(keep))) keep++;
            for (int k = prev.size() - 1; k >= keep; k--) out.append(closeOf(prev.get(k).open));
            for (int k = keep; k < cur.size(); k++) out.append(cur.get(k).open);
            out.append(escape(text.subSequence(a, b).toString()));
            prev = cur;
        }
        for (int k = prev.size() - 1; k >= 0; k--) out.append(closeOf(prev.get(k).open));
        return out.toString();
    }

    private static boolean serializable(Object span) {
        return span instanceof StyleSpan || span instanceof UnderlineSpan
                || span instanceof StrikethroughSpan || span instanceof Mono
                || span instanceof CodeBlock || span instanceof Spoiler
                || span instanceof Quote || span instanceof URLSpan
                || span instanceof Heading;
    }

    private static List<Tag> tagsAt(Spanned text, int a, int b) {
        LinkedHashSet<Tag> tags = new LinkedHashSet<>();
        for (Heading h : text.getSpans(a, b, Heading.class)) {
            if (covers(text, h, a, b)) tags.add(new Tag(h.level() == 1 ? "<h1>" : "<h2>"));
        }
        for (Quote q : text.getSpans(a, b, Quote.class)) {
            if (covers(text, q, a, b)) tags.add(new Tag("<blockquote>"));
        }
        for (CodeBlock c : text.getSpans(a, b, CodeBlock.class)) {
            if (covers(text, c, a, b)) tags.add(new Tag("<pre><code>"));
        }
        for (StyleSpan s : text.getSpans(a, b, StyleSpan.class)) {
            if (!covers(text, s, a, b)) continue;
            int style = s.getStyle();
            if ((style & Typeface.BOLD) != 0) tags.add(new Tag("<b>"));
            if ((style & Typeface.ITALIC) != 0) tags.add(new Tag("<i>"));
        }
        for (UnderlineSpan s : text.getSpans(a, b, UnderlineSpan.class)) {
            // The IME marks the word it is still composing with an underline
            // span (SPAN_COMPOSING). That is not user formatting: sending while
            // the keyboard still composes a word must not turn it into <u>.
            if ((text.getSpanFlags(s) & Spanned.SPAN_COMPOSING) != 0) continue;
            if (covers(text, s, a, b)) tags.add(new Tag("<u>"));
        }
        for (StrikethroughSpan s : text.getSpans(a, b, StrikethroughSpan.class)) {
            if (covers(text, s, a, b)) tags.add(new Tag("<s>"));
        }
        for (Mono s : text.getSpans(a, b, Mono.class)) {
            if (covers(text, s, a, b)) tags.add(new Tag("<code>"));
        }
        for (Spoiler s : text.getSpans(a, b, Spoiler.class)) {
            if (covers(text, s, a, b)) tags.add(new Tag("<font color=\"#010203\">"));
        }
        for (URLSpan u : text.getSpans(a, b, URLSpan.class)) {
            if (!covers(text, u, a, b)) continue;
            String href = u.getURL() == null ? "" : u.getURL().trim();
            if (!href.toLowerCase(Locale.ROOT).startsWith("http://")
                    && !href.toLowerCase(Locale.ROOT).startsWith("https://")
                    && !href.toLowerCase(Locale.ROOT).startsWith("mailto:")) continue;
            tags.add(new Tag("<a href=\"" + escapeAttr(href) + "\">"));
        }
        return new ArrayList<>(tags);
    }

    private static boolean covers(Spanned text, Object span, int a, int b) {
        return text.getSpanStart(span) <= a && text.getSpanEnd(span) >= b;
    }

    private static String closeOf(String open) {
        if (open.startsWith("<pre>")) return "</code></pre>";
        if (open.startsWith("<a ")) return "</a>";
        int end = open.indexOf('>');
        if (end > 1) return "</" + open.substring(1, end) + ">";
        return "";
    }

    private static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }

    private static String escapeAttr(String s) {
        return s.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }

    /** Plain text for previews: no tags visible anywhere in the UI. */
    @NonNull public static String toPlain(@Nullable String html) {
        if (html == null || html.isEmpty()) return "";
        // Custom-emoji tokens read as their alt char in previews/search.
        if (html.contains("HGEMO1:")) {
            html = java.util.regex.Pattern.compile("HGEMO1:[^:\\\\s]+:\\\\d+:([^:\\\\s]+?)(?=HGEMO1:|\\s|$)")
                    .matcher(html).replaceAll("$1");
        }
        // Article bodies start with a transport header: previews show the title.
        String title = com.haligali.messenger.util.Article.title(html);
        if (title != null) return title;
        if (html.indexOf('<') < 0 && html.indexOf('&') < 0) return html;
        String safe = com.haligali.messenger.util.HtmlSanitizer.sanitize(html);
        try {
            return Html.fromHtml(safe, Html.FROM_HTML_MODE_LEGACY).toString();
        } catch (Throwable t) {
            return safe;
        }
    }

    /** Load HTML into editable spans (drafts, saved descriptions). */
    @NonNull public static CharSequence fromHtml(@Nullable String html) {
        if (html == null || html.isEmpty()) return "";
        try { PENDING_BUTTONS.remove(); } catch (Throwable ignored) {}
        html = com.haligali.messenger.util.HtmlSanitizer.sanitize(html);
        if (html.isEmpty()) return "";
        html = normalizeArticleBlocks(html);
        html = normalizeParagraphs(html);
        try {
            if (html.indexOf('<') < 0) {
                if (html.indexOf('&') < 0) return html;
                return Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY);
            }
            Spanned parsed = Html.fromHtml(html, Html.FROM_HTML_MODE_LEGACY);
            SpannableStringBuilder out = new SpannableStringBuilder(parsed.toString());
            for (Object span : parsed.getSpans(0, parsed.length(), Object.class)) {
                int s = parsed.getSpanStart(span);
                int e = parsed.getSpanEnd(span);
                if (s < 0 || e <= s || e > out.length()) continue;
                Object replacement = null;
                if (span instanceof StyleSpan) {
                    replacement = new StyleSpan(((StyleSpan) span).getStyle());
                } else if (span instanceof UnderlineSpan) {
                    replacement = new UnderlineSpan();
                } else if (span instanceof StrikethroughSpan) {
                    replacement = new StrikethroughSpan();
                } else if (span instanceof RelativeSizeSpan) {
                    // Html headings arrive as a larger relative size: keep them as
                    // real headings so the article card shows a big title line.
                    float scale = ((RelativeSizeSpan) span).getSizeChange();
                    if (scale >= 1.05f) replacement = new Heading(scale >= 1.45f ? 1 : 2);
                } else if (span instanceof TypefaceSpan) {
                    replacement = new Mono();
                } else if (span instanceof URLSpan) {
                    String safeHref = com.haligali.messenger.util.SafeUrl.normalizeExternal(
                            ((URLSpan) span).getURL());
                    if (safeHref != null) replacement = new URLSpan(safeHref);
                } else if (span instanceof android.text.style.QuoteSpan) {
                    replacement = new Quote(false);
                } else if (span instanceof android.text.style.BulletSpan) {
                    replacement = new android.text.style.BulletSpan(
                            Math.round(Resources.getSystem().getDisplayMetrics().density * 16));
                } else if (span instanceof ForegroundColorSpan) {
                    int color = ((ForegroundColorSpan) span).getForegroundColor();
                    if (color == SPOILER_COLOR) replacement = new Spoiler();
                }
                if (replacement != null) {
                    out.setSpan(replacement, s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
            try { applyButtonTokens(out); } catch (Throwable ignored) {}
            normalizeQuoteSpans(out);
            return out;
        } catch (Throwable t) {
            return html;
        }
    }

    /**
     * Android's Html parser folds the separator newlines it appends after a
     * {@code </blockquote>} INTO the QuoteSpan, so a converted quote covers
     * trailing blank lines. Quote plates are drawn over those blank lines too
     * (and extended a few dp past the first/last line), which made two quotes
     * in one article run into each other. Trim leading/trailing newlines out
     * of every quote span, and guarantee at least one blank line between two
     * neighbouring quote spans.
     */
    public static void normalizeQuoteSpans(@Nullable SpannableStringBuilder out) {
        if (out == null || out.length() == 0) return;
        Quote[] quotes = out.getSpans(0, out.length(), Quote.class);
        if (quotes == null || quotes.length == 0) return;
        for (Quote q : quotes) {
            int s = out.getSpanStart(q);
            int e = out.getSpanEnd(q);
            if (s < 0 || e <= s) continue;
            int ns = s;
            int ne = e;
            while (ns < ne && out.charAt(ns) == '\n') ns++;
            while (ne > ns && out.charAt(ne - 1) == '\n') ne--;
            if (ns == s && ne == e) continue;
            int flags = out.getSpanFlags(q);
            out.removeSpan(q);
            if (ne > ns) out.setSpan(q, ns, ne, flags);
        }
        // A quote must not touch non-quote text on the same line: make sure
        // there is at least one blank line before/after each quote span.
        // (Old bot posts had a <p> glued right after </blockquote>.)
        for (int guard = 0; guard < 16; guard++) {
            Quote[] qs = out.getSpans(0, out.length(), Quote.class);
            if (qs == null || qs.length == 0) break;
            java.util.List<Quote> sorted = new java.util.ArrayList<>(java.util.Arrays.asList(qs));
            sorted.sort(java.util.Comparator.comparingInt(q -> out.getSpanStart(q)));
            boolean changed = false;
            for (Quote q : sorted) {
                int s = out.getSpanStart(q);
                int e = out.getSpanEnd(q);
                if (s < 0 || e <= s) continue;
                // Need "\n\n" before (or start of text).
                int needBefore = 0;
                if (s > 0) {
                    boolean hasNl1 = out.charAt(s - 1) == '\n';
                    boolean hasNl2 = s >= 2 && out.charAt(s - 2) == '\n';
                    if (!hasNl1) needBefore = 2;
                    else if (!hasNl2) needBefore = 1;
                }
                if (needBefore > 0) {
                    StringBuilder ins = new StringBuilder();
                    for (int k = 0; k < needBefore; k++) ins.append('\n');
                    out.insert(s, ins.toString());
                    changed = true;
                    break;
                }
                // Need "\n\n" after (or end of text).
                int needAfter = 0;
                if (e < out.length()) {
                    boolean hasNl1 = out.charAt(e) == '\n';
                    boolean hasNl2 = e + 1 < out.length() && out.charAt(e + 1) == '\n';
                    if (!hasNl1) needAfter = 2;
                    else if (!hasNl2) needAfter = 1;
                }
                if (needAfter > 0) {
                    StringBuilder ins = new StringBuilder();
                    for (int k = 0; k < needAfter; k++) ins.append('\n');
                    out.insert(e, ins.toString());
                    changed = true;
                    break;
                }
            }
            if (!changed) break;
        }
    }

    /**
     * The article editor writes one {@code <p>} per paragraph. The message
     * renderer puts two line breaks around a block, which would leave a wide gap
     * between paragraphs, so the opening tag is dropped and the closing tag
     * becomes exactly one blank line.
     */
    private static String normalizeParagraphs(String html) {
        if (html == null) return "";
        boolean hasP = html.indexOf("<p") >= 0 || html.indexOf("<P") >= 0;
        String out = html;
        if (hasP) {
            out = out.replaceAll("(?i)<p\\b[^>]*>", "");
            out = out.replaceAll("(?i)</p\\s*>", "\n\n");
        }
        // A blockquote followed immediately by inline text (old bot markup)
        // must become its own block, otherwise the text glues to the quote.
        out = out.replaceAll("(?i)</blockquote\\s*>(?=[^<\\s])", "</blockquote><br>");
        return out;
    }

    /**
     * Convert custom article blocks (tables, button rows) into HTML that
     * Android Html.fromHtml can render. Keeps the content readable on clients
     * that only support the legacy HTML subset.
     */
    private static String normalizeArticleBlocks(String html) {
        if (html == null || html.isEmpty()) return html;
        String out = html;
        if (out.toLowerCase(java.util.Locale.ROOT).contains("<table")) {
            out = normalizeTables(out);
        }
        if (out.contains("hg-btn")) {
            out = normalizeButtonBlocks(out);
        }
        return out;
    }

    private static String normalizeTables(String html) {
        // Very small table-to-text converter: preserves rows/cells as readable lines.
        // Handles simple <table>...<tr>...<th|td>...</table> structures.
        StringBuilder sb = new StringBuilder();
        java.util.regex.Matcher tm = java.util.regex.Pattern.compile("(?is)<table[^>]*>(.*?)</table>").matcher(html);
        int last = 0;
        while (tm.find()) {
            sb.append(html, last, tm.start());
            String table = tm.group(1);
            java.util.List<String> rows = new java.util.ArrayList<>();
            java.util.regex.Matcher rm = java.util.regex.Pattern.compile("(?is)<tr[^>]*>(.*?)</tr>").matcher(table);
            while (rm.find()) {
                String rowHtml = rm.group(1);
                java.util.List<String> cells = new java.util.ArrayList<>();
                java.util.regex.Matcher cm = java.util.regex.Pattern.compile("(?is)<t[hd][^>]*>(.*?)</t[hd]>").matcher(rowHtml);
                while (cm.find()) {
                    String cell = cm.group(1).replaceAll("(?is)<br\\s*/?>", " ").replaceAll("(?is)<[^>]+>", "").trim();
                    cell = android.text.Html.fromHtml(cell, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim();
                    cells.add(cell);
                }
                if (!cells.isEmpty()) rows.add(joinCells(cells));
            }
            if (!rows.isEmpty()) {
                sb.append("<p>");
                for (int i = 0; i < rows.size(); i++) {
                    if (i == 0) sb.append("<b>").append(escapeHtmlText(rows.get(i))).append("</b>");
                    else sb.append(escapeHtmlText(rows.get(i)));
                    if (i + 1 < rows.size()) sb.append("<br>");
                }
                sb.append("</p>");
            }
            last = tm.end();
        }
        sb.append(html, last, html.length());
        return sb.toString();
    }

    private static String joinCells(java.util.List<String> cells) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) s.append("  |  ");
            s.append(cells.get(i) == null ? "" : cells.get(i));
        }
        return s.toString();
    }

    /** Button data gathered while normalizing HTML, applied after parsing. */
    public static final class ArticleButton {
        public final String label;
        public final String url;
        public final String color;
        public ArticleButton(String label, String url, String color) {
            this.label = label; this.url = url; this.color = color;
        }
    }

    /** Result of stripping button blocks out of article HTML. */
    public static final class ExtractedButtons {
        public final String html;
        /** Buttons grouped per authored paragraph: 2 in a group render side by side. */
        public final java.util.List<java.util.List<ArticleButton>> groups;
        public ExtractedButtons(String html, java.util.List<java.util.List<ArticleButton>> groups) {
            this.html = html; this.groups = groups;
        }
    }

    /**
     * Pull hg-btn anchors out of article HTML so the caller can render them as
     * native buttons directly under the article card (no bubble around them).
     * Paragraphs that held only buttons are dropped entirely.
     */
    @NonNull public static ExtractedButtons extractButtons(@Nullable String html) {
        if (html == null || html.isEmpty() || !html.contains("hg-btn")) {
            return new ExtractedButtons(html == null ? "" : html, new java.util.ArrayList<>());
        }
        java.util.List<java.util.List<ArticleButton>> groups = new java.util.ArrayList<>();
        StringBuilder sb = new StringBuilder();
        java.util.regex.Matcher pm = java.util.regex.Pattern.compile("(?is)<p[^>]*>(.*?)</p>").matcher(html);
        int last = 0;
        while (pm.find()) {
            String inner = pm.group(1);
            java.util.List<ArticleButton> group = new java.util.ArrayList<>();
            StringBuilder cleaned = new StringBuilder();
            int ilast = 0;
            java.util.regex.Matcher am = java.util.regex.Pattern.compile("(?is)<a\\b([^>]*)>(.*?)</a>").matcher(inner);
            while (am.find()) {
                String attrs = am.group(1);
                if (!attrs.contains("hg-btn")) continue;
                java.util.regex.Matcher hm = java.util.regex.Pattern.compile("href\\s*=\\s*[\"']([^\"']*)[\"']").matcher(attrs);
                if (!hm.find()) continue;
                String href = hm.group(1);
                String label = am.group(2).replaceAll("(?is)<[^>]+>", "").trim();
                label = android.text.Html.fromHtml(label, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim();
                if (label.isEmpty()) label = href;
                java.util.regex.Matcher cm2 = java.util.regex.Pattern.compile("data-color\\s*=\\s*[\"']([^\"']*)[\"']").matcher(attrs);
                String color = cm2.find() ? cm2.group(1) : "";
                if (color.isEmpty()) {
                    java.util.regex.Matcher sm2 = java.util.regex.Pattern.compile("background\\s*:\\s*(#[0-9a-fA-F]{3,8})").matcher(attrs);
                    if (sm2.find()) color = sm2.group(1);
                }
                group.add(new ArticleButton(label, href, color.isEmpty() ? "#5A6270" : color));
                cleaned.append(inner, ilast, am.start());
                ilast = am.end();
            }
            if (group.isEmpty()) continue;
            cleaned.append(inner, ilast, inner.length());
            groups.add(group);
            sb.append(html, last, pm.start());
            String leftover = cleaned.toString().replaceAll("(?is)<[^>]+>", "")
                    .replace("&nbsp;", " ").trim();
            if (!leftover.isEmpty()) {
                sb.append("<p>").append(cleaned).append("</p>");
            }
            last = pm.end();
        }
        if (groups.isEmpty()) return new ExtractedButtons(html, groups);
        sb.append(html, last, html.length());
        return new ExtractedButtons(sb.toString(), groups);
    }

    private static final ThreadLocal<java.util.List<ArticleButton>> PENDING_BUTTONS = new ThreadLocal<>();

    private static String normalizeButtonBlocks(String html) {
        java.util.List<ArticleButton> buttons = new java.util.ArrayList<>();
        StringBuilder sb = new StringBuilder();
        // Walk paragraph by paragraph: buttons sharing a <p> stay on one line
        // (row layouts), buttons alone in a <p> become their own line.
        java.util.regex.Matcher pm = java.util.regex.Pattern.compile("(?is)<p[^>]*>(.*?)</p>").matcher(html);
        int last = 0;
        boolean found = false;
        while (pm.find()) {
            String inner = pm.group(1);
            java.util.List<String> tokens = new java.util.ArrayList<>();
            java.util.regex.Matcher am = java.util.regex.Pattern.compile(
                    "(?is)<a\\b([^>]*)>(.*?)</a>").matcher(inner);
            boolean touched = false;
            while (am.find()) {
                String attrs = am.group(1);
                String label = am.group(2).replaceAll("(?is)<[^>]+>", "").trim();
                label = android.text.Html.fromHtml(label, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim();
                java.util.regex.Matcher hm = java.util.regex.Pattern.compile("href\\s*=\\s*[\"']([^\"']*)[\"']").matcher(attrs);
                if (!hm.find()) continue;
                String href = hm.group(1);
                boolean isBtn = attrs.contains("hg-btn");
                java.util.regex.Matcher cm2 = java.util.regex.Pattern.compile("data-color\\s*=\\s*[\"']([^\"']*)[\"']").matcher(attrs);
                String color = cm2.find() ? cm2.group(1) : "";
                if (color.isEmpty()) {
                    java.util.regex.Matcher sm2 = java.util.regex.Pattern.compile("background\\s*:\\s*(#[0-9a-fA-F]{3,8})").matcher(attrs);
                    if (sm2.find()) color = sm2.group(1);
                }
                if (!isBtn && color.isEmpty()) continue;
                if (label.isEmpty()) label = href;
                int idx = buttons.size();
                buttons.add(new ArticleButton(label, href, color.isEmpty() ? "#5A6270" : color));
                tokens.add("\uFFFCBTN" + idx + "\uFFFC");
                touched = true;
            }
            if (!touched) continue;
            found = true;
            sb.append(html, last, pm.start());
            sb.append("<p>");
            for (int i = 0; i < tokens.size(); i++) {
                if (i > 0) sb.append("  ");
                sb.append(tokens.get(i));
            }
            sb.append("</p>");
            last = pm.end();
        }
        if (!found) return html;
        sb.append(html, last, html.length());
        PENDING_BUTTONS.set(buttons);
        return sb.toString();
    }

    /** Replace button tokens with coloured, clickable labels (pill look). */
    private static void applyButtonTokens(SpannableStringBuilder out) {
        java.util.List<ArticleButton> buttons = PENDING_BUTTONS.get();
        PENDING_BUTTONS.remove();
        if (buttons == null || buttons.isEmpty() || out.length() == 0) return;
        for (int i = buttons.size() - 1; i >= 0; i--) {
            ArticleButton b = buttons.get(i);
            String token = "\uFFFCBTN" + i + "\uFFFC";
            int at = out.toString().indexOf(token);
            if (at < 0) continue;
            String label = "  " + b.label + "  ";
            out.replace(at, at + token.length(), label);
            int bg;
            try { bg = android.graphics.Color.parseColor(b.color); }
            catch (Throwable t) { bg = 0xFF5A6270; }
            int fg = (bg == android.graphics.Color.WHITE) ? 0xFF0E1116 : 0xFFFFFFFF;
            out.setSpan(new android.text.style.BackgroundColorSpan(bg), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new ForegroundColorSpan(fg), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (b.url != null && !b.url.isEmpty()) {
                String safeBtnUrl = com.haligali.messenger.util.SafeUrl.normalizeExternal(b.url);
                if (safeBtnUrl != null) {
                    out.setSpan(new URLSpan(safeBtnUrl), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
            }
        }
    }

    private static String escapeHtmlText(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String escapeHtmlAttr(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }

    // ---------------------------------------------------------------- typing

    /** Watcher: markdown auto-replace, paste cleanup and active-style refresh. */
    public static final class Watcher implements TextWatcher {
        private final EditText input;
        private final Runnable onChanged;
        private boolean busy;

        public Watcher(EditText input, Runnable onChanged) {
            this.input = input;
            this.onChanged = onChanged;
        }

        @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
        @Override public void onTextChanged(CharSequence s, int st, int b, int c) {}

        @Override public void afterTextChanged(Editable s) {
            if (busy) return;
            busy = true;
            try {
                boolean changed = autoReplace(s);
                changed |= cleanSpans(s);
                if (changed && onChanged != null) onChanged.run();
            } finally {
                busy = false;
            }
            if (onChanged != null) onChanged.run();
        }

        private boolean autoReplace(Editable text) {
            int pos = input.getSelectionStart();
            if (pos < 3 || pos > text.length()) return false;
            if (tryPair(text, pos, "**", Style.BOLD)) return true;
            if (tryPair(text, pos, "__", Style.ITALIC)) return true;
            if (tryPair(text, pos, "~~", Style.STRIKE)) return true;
            return tryPair(text, pos, "`", Style.MONO);
        }

        private boolean tryPair(Editable text, int pos, String marker, Style style) {
            int m = marker.length();
            if (pos < m * 2) return false;
            if (!text.subSequence(pos - m, pos).toString().equals(marker)) return false;
            int open = text.toString().lastIndexOf(marker, pos - m - 1);
            if (open < 0) return false;
            int from = open + m;
            int to = pos - m;
            if (to <= from) return false;
            String inner = text.subSequence(from, to).toString();
            if (inner.indexOf('\n') >= 0) return false;
            Object span = style == Style.BOLD ? new StyleSpan(Typeface.BOLD)
                    : style == Style.ITALIC ? new StyleSpan(Typeface.ITALIC)
                    : style == Style.STRIKE ? new StrikethroughSpan()
                    : new Mono();
            text.replace(pos - m, pos, "");
            text.replace(open, open + m, "");
            text.setSpan(span, from, from + inner.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            try { input.setSelection(from + inner.length()); } catch (Throwable ignored) {}
            return true;
        }

        /** Strip foreign styles from pasted rich text, keep the supported ones. */
        private boolean cleanSpans(Editable text) {
            boolean changed = false;
            Object[] spans = text.getSpans(0, text.length(), Object.class);
            for (Object span : spans) {
                if (span instanceof StyleSpan) {
                    int style = ((StyleSpan) span).getStyle();
                    if ((style & (Typeface.BOLD | Typeface.ITALIC)) == 0) {
                        text.removeSpan(span);
                        changed = true;
                    }
                } else if (span instanceof ForegroundColorSpan) {
                    if (((ForegroundColorSpan) span).getForegroundColor() != SPOILER_COLOR) {
                        text.removeSpan(span);
                        changed = true;
                    }
                } else if (span instanceof BackgroundColorSpan || span instanceof RelativeSizeSpan
                        || span instanceof AbsoluteSizeSpan || span instanceof SuperscriptSpan
                        || span instanceof SubscriptSpan) {
                    text.removeSpan(span);
                    changed = true;
                }
            }
            return changed;
        }
    }
}
