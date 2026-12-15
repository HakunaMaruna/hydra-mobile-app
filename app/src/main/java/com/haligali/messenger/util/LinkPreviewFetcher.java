package com.haligali.messenger.util;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Best-effort OpenGraph/HTML preview with a small in-memory cache. No secrets sent. */
public final class LinkPreviewFetcher {
    public static final class Preview {
        public String url, domain, title, description, image, favicon;
    }

    // Explicit web links, www links, and ordinary protocol-less domains such as
    // example.com / example.com/page. Trailing chat punctuation is trimmed by
    // trimUrl() before normalization.
    private static final String PROTOCOLLESS_HOST =
            "(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}";
    private static final String PROTOCOLLESS_TAIL = "(?::[0-9]{1,5})?(?:[/?#][\\S]*)?";
    private static final Pattern LINK = Pattern.compile(
            "(?<![a-z0-9.-])(?:https?://[\\S]+|www\\.[\\S]+|"
                    + PROTOCOLLESS_HOST + PROTOCOLLESS_TAIL + ")",
            Pattern.CASE_INSENSITIVE);
    private static final ConcurrentHashMap<String, Preview> PREVIEWS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Bitmap> IMAGES = new ConcurrentHashMap<>();

    // Read limits: HTML is truncated to 512 KB, images to 5 MB.
    private static final int MAX_HTML_BYTES = 512 * 1024;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_CACHED_PREVIEWS = 40;

    public static String firstLink(String text) {
        if (text == null) return null;
        Matcher m = LINK.matcher(text);
        if (!m.find()) return null;
        return normalizeUrl(m.group());
    }

    /** Trim trailing chat punctuation and normalize scheme-less / www links to https. */
    private static String normalizeUrl(String url) {
        if (url == null) return null;
        String out = url.trim();
        while (out.length() > 0) {
            char c = out.charAt(out.length() - 1);
            if (c == 46 || c == 44 || c == 41 || c == 93 || c == 125 || c == 33) {
                out = out.substring(0, out.length() - 1);
            } else {
                break;
            }
        }
        if (out.isEmpty()) return null;
        if (out.startsWith("www.")) return "https://" + out;
        if (!out.startsWith("http://") && !out.startsWith("https://")
                && !out.startsWith("mailto:") && !out.startsWith("tel:")) {
            return "https://" + out;
        }
        return out;
    }

    /** Links often arrive with trailing punctuation or brackets from chat text. */
    private static String trimUrl(String s) {
        if (s == null) return null;
        String out = s.trim();
        while (!out.isEmpty()) {
            char c = out.charAt(out.length() - 1);
            if (c == '.' || c == ',' || c == ')' || c == ']' || c == '}' || c == '!'
                    || c == '?' || c == ';' || c == ':' || c == '\u00BB' || c == '"' || c == '\'') {
                out = out.substring(0, out.length() - 1);
            } else {
                break;
            }
        }
        return out.isEmpty() ? null : out;
    }

    public interface Callback { void onPreview(Preview p); }
    public interface ImageCallback { void onImage(Bitmap bmp); }

    public static void fetch(String url, Callback cb) {
        if (url == null) return;
        Preview cached = PREVIEWS.get(url);
        if (cached != null) { if (cb != null) cb.onPreview(cached); return; }
        new Thread(() -> {
            try {
                Preview p = fetchSync(url);
                if (p != null) {
                    if (PREVIEWS.size() >= MAX_CACHED_PREVIEWS) PREVIEWS.clear();
                    PREVIEWS.put(url, p);
                }
                if (cb != null) cb.onPreview(p);
            } catch (Throwable ignored) {}
        }, "link-preview").start();
    }

    public static Preview fetchSync(String url) throws Exception {
        if (url == null || url.isEmpty()) return null;
        String normalized = normalizeUrl(url);
        if (normalized == null) return null;
        url = normalized;
        Preview p = new Preview(); p.url = url;
        if (isLocalAddress(url)) return null;
        try { p.domain = cleanDomain(new URL(url).getHost()); } catch (Throwable ignored) {}
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(8000); c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Hydra/1.0");
        c.setRequestProperty("Accept", "text/html,application/xhtml+xml");
        String html = new String(read(c.getInputStream(), MAX_HTML_BYTES), "UTF-8");
        p.title = clean(meta(html, "og:title"));
        if (p.title == null) p.title = clean(between(html, "<title", "</title>"));
        p.description = clean(meta(html, "og:description"));
        if (p.description == null) p.description = clean(metaName(html, "description"));
        p.image = resolveUrl(url, clean(meta(html, "og:image")));
        if (p.image == null) p.image = resolveUrl(url, clean(meta(html, "twitter:image")));
        return p;
    }

    /** Load an og:image without blocking the caller. Results (even failures) are cached. */
    public static void loadImage(String url, int maxPx, ImageCallback cb) {
        if (url == null || url.isEmpty()) return;
        if (isLocalAddress(url)) { if (cb != null) cb.onImage(null); return; }
        Bitmap cached = IMAGES.get(url);
        if (cached != null) { if (cb != null) cb.onImage(cached); return; }
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                if (isLocalAddress(url)) { if (cb != null) cb.onImage(null); return; }
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(8000); c.setReadTimeout(8000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Hydra/1.0");
                byte[] bytes = read(c.getInputStream(), MAX_IMAGE_BYTES);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                int sample = 1;
                while (o.outWidth / sample > maxPx || o.outHeight / sample > maxPx) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = Math.max(1, sample);
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
            } catch (Throwable ignored) {}
            if (bmp != null) {
                if (IMAGES.size() > 40) IMAGES.clear();
                IMAGES.put(url, bmp);
            }
            if (cb != null) cb.onImage(bmp);
        }, "link-image").start();
    }

    private static String clean(String s) {
        if (s == null) return null;
        String out = s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
                .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace("&#x27;", "'").replace("&#x2F;", "/");
        out = out.replaceAll("\\s{2,}", " ").trim();
        return out.isEmpty() ? null : out;
    }

    /**
     * True for localhost and RFC1918 / link-local / loopback addresses, so a
     * fetched link cannot target the device itself or the local network.
     */
    private static boolean isLocalAddress(String url) {
        if (url == null || url.isEmpty()) return false;
        String host;
        try {
            host = new URL(url).getHost();
        } catch (Throwable t) {
            return false;
        }
        if (host == null || host.isEmpty()) return false;
        if (host.equals("localhost") || host.equals("[::1]") || host.equals("::1")) return true;
        if (host.startsWith("[")) {
            // IPv6 literal: block loopback and link-local.
            return host.contains("::1") || host.contains("fe80:");
        }
        if (!host.matches("[0-9.]+")) return false;
        String[] parts = host.split("\\.");
        if (parts.length != 4) return false;
        int[] v = new int[4];
        try {
            for (int i = 0; i < 4; i++) {
                v[i] = Integer.parseInt(parts[i]);
                if (v[i] < 0 || v[i] > 255) return false;
            }
        } catch (NumberFormatException nfe) {
            return false;
        }
        return v[0] == 10 || v[0] == 127 || v[0] == 169
                || (v[0] == 172 && v[1] >= 16 && v[1] <= 31)
                || (v[0] == 192 && v[1] == 168)
                || v[0] == 0;
    }

    private static String cleanDomain(String host) {
        if (host == null) return null;
        String h = host.toLowerCase();
        if (h.startsWith("www.")) h = h.substring(4);
        return h;
    }

    private static String resolveUrl(String base, String maybeRelative) {
        if (maybeRelative == null) return null;
        try {
            if (maybeRelative.startsWith("//")) return "https:" + maybeRelative;
            if (maybeRelative.startsWith("/")) {
                URL b = new URL(base);
                return b.getProtocol() + "://" + b.getHost() + maybeRelative;
            }
            if (maybeRelative.startsWith("http")) return maybeRelative;
            return new URL(new URL(base), maybeRelative).toString();
        } catch (Throwable t) {
            return maybeRelative.startsWith("http") ? maybeRelative : null;
        }
    }

    private static String meta(String html, String prop) {
        Pattern p = Pattern.compile("<meta[^>]+property=[\"']" + prop + "[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html); if (m.find()) return m.group(1);
        p = Pattern.compile("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']" + prop + "[\"']", Pattern.CASE_INSENSITIVE);
        m = p.matcher(html); if (m.find()) return m.group(1);
        return null;
    }

    private static String metaName(String html, String name) {
        Pattern p = Pattern.compile("<meta[^>]+name=[\"']" + name + "[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
        Matcher m = p.matcher(html); if (m.find()) return m.group(1);
        p = Pattern.compile("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+name=[\"']" + name + "[\"']", Pattern.CASE_INSENSITIVE);
        m = p.matcher(html); return m.find() ? m.group(1) : null;
    }

    private static String between(String html, String open, String close) {
        int i = html.indexOf(open); if (i < 0) return null; int j = html.indexOf(">", i); if (j < 0) return null;
        int k = html.indexOf(close, j); if (k < 0) return null; return html.substring(j + 1, k).trim();
    }

    private static byte[] read(InputStream in) throws Exception {
        return read(in, MAX_HTML_BYTES);
    }

    private static byte[] read(InputStream in, int max) throws Exception {
        if (in == null) return new byte[0]; ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) >= 0 && bos.size() < max) bos.write(buf, 0, n); return bos.toByteArray();
    }
}
