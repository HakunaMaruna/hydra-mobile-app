package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class HtmlSanitizerTest {

    @Test public void removesScriptStyleAndFramesWithContent() {
        String in = "<p>a</p><script>alert(1)</script><style>body{display:none}</style>"
                + "<iframe src=\"https://evil.example\"></iframe><p>b</p>";
        String out = HtmlSanitizer.sanitize(in);
        assertEquals("<p>a</p><p>b</p>", out);
        assertFalse(out.contains("alert"));
        assertFalse(out.contains("display"));
        assertFalse(out.contains("iframe"));
    }

    @Test public void removesEventHandlerAttributes() {
        String out = HtmlSanitizer.sanitize(
                "<img src=\"https://example.com/a.png\" onerror=\"alert(1)\">"
                        + "<a href=\"https://example.com\" onclick=\"steal()\">x</a>");
        assertEquals("<img src=\"https://example.com/a.png\"><a href=\"https://example.com\">x</a>", out);
        assertFalse(out.contains("onerror"));
        assertFalse(out.contains("onclick"));
    }

    @Test public void rejectsDangerousUrlSchemes() {
        assertFalse(HtmlSanitizer.sanitize("<a href=\"javascript:alert(1)\">x</a>").contains("javascript"));
        assertFalse(HtmlSanitizer.sanitize("<a href=\"java&#115;cript:alert(1)\">x</a>").contains("javascript"));
        assertFalse(HtmlSanitizer.sanitize("<a href=\"javascript&#58;alert(1)\">x</a>").contains("javascript"));
        assertFalse(HtmlSanitizer.sanitize("<a href=\"data:text/html,<script>alert(1)</script>\">x</a>")
                .contains("data:"));
        assertFalse(HtmlSanitizer.sanitize("<img src=\"file:///etc/passwd\">").contains("file:"));
        assertFalse(HtmlSanitizer.sanitize("<img src=\"javascript:alert(1)\">").contains("javascript"));
        assertFalse(HtmlSanitizer.sanitize("<a href=\"intent://scan/#Intent;end\">x</a>").contains("intent"));
        assertFalse(HtmlSanitizer.sanitize("<a href=\"hydra://c/secret\">x</a>").contains("hydra"));
        assertEquals("<a>x</a>", HtmlSanitizer.sanitize("<a href=\"/relative\">x</a>"));
        assertEquals("<a href=\"https://example.com\">x</a>",
                HtmlSanitizer.sanitize("<a href=\"example.com\">x</a>"));
    }

    @Test public void preservesAllowedArticleMarkup() {
        String in = "<h1>Title</h1><p>Text <strong>bold</strong> <em>it</em> "
                + "<u>u</u> <s>s</s> <code>mono</code></p>"
                + "<blockquote>q</blockquote><ul><li>a</li></ul>"
                + "<table class=\"hg-table\"><tr><th>A</th><td>B</td></tr></table>"
                + "<p class=\"hg-btns\" data-layout=\"row2\">"
                + "<a class=\"hg-btn\" href=\"https://example.com/x\" data-color=\"#5A6270\">Go</a></p>"
                + "<font color=\"#010203\">spoiler</font>";
        String out = HtmlSanitizer.sanitize(in);
        assertTrue(out.contains("<h1>Title</h1>"));
        assertTrue(out.contains("<strong>bold</strong>"));
        assertTrue(out.contains("<code>mono</code>"));
        assertTrue(out.contains("<table class=\"hg-table\">"));
        assertTrue(out.contains("<p class=\"hg-btns\" data-layout=\"row2\">"));
        assertTrue(out.contains("<a class=\"hg-btn\" href=\"https://example.com/x\" data-color=\"#5A6270\">Go</a>"));
        assertTrue(out.contains("<font color=\"#010203\">spoiler</font>"));
    }

    @Test public void stripsDangerousCssButKeepsSafeStyle() {
        String out = HtmlSanitizer.sanitize(
                "<span style=\"color:#ff0000;background:url(javascript:alert(1));"
                        + "text-align:center;position:fixed\">x</span>");
        assertEquals("<span style=\"color:#ff0000;text-align:center\">x</span>", out);
        assertFalse(out.contains("url("));
        assertFalse(out.contains("position"));
    }

    @Test public void escapesInvalidMarkupAndDropsComments() {
        String out = HtmlSanitizer.sanitize("2 < 3 <!-- secret --><svg><script>x()</script></svg>");
        assertTrue(out.contains("2 &lt; 3"));
        assertFalse(out.contains("secret"));
        assertFalse(out.contains("script"));
        assertFalse(out.contains("<svg"));
    }

    @Test public void dropsUnclosedScriptToEnd() {
        assertEquals("<p>ok</p>", HtmlSanitizer.sanitize("<p>ok</p><script>alert(1)"));
    }

    @Test public void sanitizeIsIdempotent() {
        String in = "<p class=\"hg-btns\" data-layout=\"col2\" style=\"color:red\">"
                + "<a class=\"hg-btn\" href=\"https://example.com/?a=1&amp;b=2\" data-color=\"#fff\">Go</a>"
                + "</p><img src=\"https://example.com/i.png\" onerror=\"x()\">";
        String once = HtmlSanitizer.sanitize(in);
        assertEquals(once, HtmlSanitizer.sanitize(once));
        assertTrue(once.contains("href=\"https://example.com/?a=1&amp;b=2\""));
    }

    @Test public void articleBuildAndBodySanitizeHtml() {
        String text = Article.build("T", "<p>ok</p><script>alert(1)</script>");
        assertTrue(Article.isArticle(text));
        String body = Article.body(text);
        assertEquals("<p>ok</p>", body);
        assertEquals("T", Article.title(text));
    }
}
