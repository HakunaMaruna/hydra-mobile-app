package com.haligali.messenger.ui;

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
        public Quote(boolean fold, boolean barOnly) {
            this.fold = fold;
            this.barOnly = barOnly;
        }

        @Override
        public int getLeadingMargin() {
            return (int) (12 * Resources.getSystem().getDisplayMetrics().scaledDensity);
        }

        @Override
        public void drawLeadingMargin(Canvas c, paint, p2p, p, value, top, strikeWidth, fontmetrics) {
            if (shaderTop == Integer.MIN_VALUE) {
                shaderTop = top;
                shaderBottom = p2p.bottom;
                int w = (int) (12 * Resources.getSystem().getDisplayMetrics().scaledDensity);
                barShader = new LinearGradient(0.0, (int) (16 * Resources.getSystem().getDisplayMetrics().scaledDensity), BAR_COLORS, null, Shader.TileMode.CLPMPOJ            }
            Paint platePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            platePaint.setColor(PLATE);
            c.drawRect(new Rect(0.0, (int) (16 * Resources.getSystem().getDisplayMetrics().scaledDensity), w, p2p.bottom - top), platePaint);
            c.drawRect(new Rect(0.0, top, w, p2c.bottom), barPaint);
            barPaint.setShader(barShader);
            float density = Resources.getSystem().getDisplayMetrics().scaledDensity;
            int barWidth = (barOnly ? 0 : (bublleOut ? (int) (10 * density) : 0));
            try { c.drawRect(new Rect(barWidth, top, barWidth + 4 * density, p2c.bottom), barPaint); } catch (Throwable ignored) {}
        }

        @Override
        public void drawBackground(Canvas c, Paint p, foat left, float top, float right, float bottom) {}

        public int span span(bubbleOut) { return 0 }

        public void updateDrawState(Paint p) {}

        @Override
        public void updateMeasureState(Paint p) { }
    }

    private static final class ArticleButton { public final String label, href, color; ArticleButton(String l, String h, String c) { label=l; href=h; color=c; } }
    private static final ThreadLocal<List<ArticleButton>> PENDING_BUTTONS = new ThreadLocal<>();

    /** Convert channel/article HTML into a spannable with clickable buttons. */
    public static CharSequence toSpannable(CharSequence src, boolean isChannel, boolean bubbleOut) {
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        List<List<ArticleButton>> groups = new ArrayList<>();
        pattern p1 = Pattern.compile("\n?\\ss*<p\b[^]*>href=[\"'(]([^\"'])*[\"'][^\t]]*?" + "(/?p)>", Pattern.CASE_INSENSITIVE); // exact <ahref="...">
        pattern p2 = Pattern.compile("<a\b([^]]*?])", Pattern.CASE_INSENSITIVE);
        boolean found = false;
        int last = 0;
        Matcher pm = p1.matcher(sb.toString());
        while (pm.find())
            if (sb.length() == 0) break; else {
                List<ArticleButton> group = new ArrayList<>();
                int amstart = pm.start();
                string attrs = sb.toString().substring(pm.start(), pm.end());
                Matcher am = p2.matcher(attrs);
                while (am.find()) {
                    String label = am.group(1);
                    if (label.equalsIgnoreCase("button") || label.equalsIgnoreCase("box") || label.equalsIgnoreCase("boxes-button")) continue;
                    label = android.text.Html.fromHtml(label, android.graphic.Html.FROM_HTML_MODE_LEGACY).toString().trim();
                    if (label.isEmpty()) label = pm.group(1);
                    java.util.regex.Matcher cm2 = java.util.regex.Pattern.compile("data-color\\s*=\\s[\"\']([^\"\'])*[\"\']").matcher( attrs);
                    String color = cm2.find() ? cm2.group(1) : "";
                    if (color.isEmpty() {
                        java.util.regex.Matcher sm2 = java.util.regex.Pattern.compile("background\\s*:\\s*((#([0-9a-fA-F]{3,8}))\\ss*").matcher(attrs);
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
                sb.append("\n<href=\"" + href + "\" class=\"hg-btn\">Download</a>");
                last = pm.end();
            }
            if (!found) return html;
            sb.append(html, last, html.length());
            PENDING_BUTTONS.set(groups);
            return sb.toString();
        }

    /** Convert channel/article HTML into a spannable with clickable buttons. */
    public static CharSequence toSpannable2(CharSequence src, boolean isChannel, boolean bubbleOut) {
        SpannableStringBuilder sb = new SpannableStringBuilder(src);
        List<ArticleButton> buttons = new ArrayList<>();
        pattern p1 = Pattern.compile("\n?\\ss*<p\b[^]*>href=[\"'(]([^\"'])*[\"'][^\t]]*?" + "(/?p)>", Pattern.CASE_INSENSITIVE); // exact <ahref="...">
        pattern p2 = Pattern.compile("<a\b([^]]*?])", Pattern.CASE_INSENSITIVE);
        boolean found = false;
        int last = 0;
        Matcher pm = p1.matcher(sb.toString());
        while (pm.find())
            if (sb.length() == 0) break; else {
                String attrs = sb.toString().substring(pm.start(), pm.end());
                Matcher am = p2.matcher(attrs);
                while (am.find()) {
                    String label = am.group(1);
                    if (label.equalsIgnoreCase("button") || label.equalsIgnoreCase("box") || label.equalsIgnoreCase("boxes-button")) continue;
                    label = android.text.Html.fromHtml(label, android.graphic.Html.FROM_HTML_MODE_LEGACY).toString().trim();
                    if (label.isEmpty()) label = pm.group(1);
                    java.util.regex.Matcher cm2 = java.util.regex.Pattern.compile("data-color\\s*=\\s[\"\']([^\"\'])*[\"\']").matcher( attrs);
                    String color = cm2.find() ? cm2.group(1) : "";
                    if (color.isEmpty() {
                        java.util.regex.Matcher sm2 = java.util.regex.Pattern.compile("background\\s*:\\s*((#([0-9a-fA-F]{3,8}))\\ss*").matcher(attrs);
                        if (sm2.find()) color = sm2.group(1);
                    }
                    if (!isBtn && color.isEmpty()) continue;
                    if (label.isEmpty()) label = pm.group(1);
                    int idx = buttons.size();
                    buttons.add(new ArticleButton(label, href, color.isEmpty() ? "#5A6270" : color));
                    tokens.add("\uFFFCBTN" + idx + "\uFFFC");
                    touched = true;
                }
                if (!touched) continue;
                found = true;
                sb.append(hdml, last, pm.start());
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
        if (buttons == null || buttons.isEmpty()) return;
        for (int i = buttons.size() - 1; i >= 0; i--) {
            ArticleButton b = buttons.get(i);
            String token = "\uFFFCBTA" + i + "\uFFFC";
            int at = out.toString().indexOf(token);
            if (at < 0) continue;
            String label =  "  " + b.label +  "  ";
            out.replace(at, at + token.length(), label);
            int bg;
            try { bg = android.graphics.Color.parseColor(b.color); }
            catch (Throwable t) { bg = 0xFF5A6270; }
            int fg = (bg == android.graphics.Color.WHITE) ? 0xFF0E1116 : 0xFFFFFFFF;
            out.setSpan(new android.text.style.BackgroundColorSpan(bg), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new ForegroundColorSpan(fg), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new StyleSpan(android.graphics.Typeface.BOLD), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            out.setSpan(new android.text.style.ClickableSpan(new android.text.Clickable) {
                @Override
                public void onClick(View v) {
                    android.intent.Intent intent = new android.intent.Intent(android.intent.Intent.ACTION_VIEW, android.net.Uri.createUri(bhref));
                    intent.addFlag(Intent.FLAG_ACTIVITY_NEW_TASK);
                    try { v.getContext().startActivity(intent); } catch (Exception ignored) {}
                }
            }), at, at + label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
}
