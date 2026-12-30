package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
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
    // Coalesce simultaneous requests for one URL: a RecyclerView rebind or two
    // bubbles with the same link must not start a second network fetch.
    private static final ConcurrentHashMap<String, java.util.List<Callback>> INFLIGHT =
            new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, java.util.List<ImageCallback>> IMAGES_INFLIGHT =
            new ConcurrentHashMap<>();

    // Read limits: HTML is truncated to 512 KB, images to 5 MB.
    private static final int MAX_HTML_BYTES = 512 * 1024;
    private static final int MAX_IMAGE_BYTES = 5 * 1024 * 1024;
    private static final int MAX_CACHED_PREVIEWS = 40;

    @Nullable public static String firstLink(@Nullable String text) {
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

    public static void fetch(@Nullable String url, @Nullable Callback cb) {
        if (url == null) return;
        Preview cached = PREVIEWS.get(url);
        if (cached != null) { if (cb != null) cb.onPreview(cached); return; }
        final java.util.List<Callback> waiters = new java.util.concurrent.CopyOnWriteArrayList<>();
        if (cb != null) waiters.add(cb);
        java.util.List<Callback> existing = INFLIGHT.putIfAbsent(url, waiters);
        if (existing != null) {
            if (cb != null) existing.add(cb);
            return;
        }
        new Thread(() -> {
            Result<Preview> result = fetchResult(url);
            Preview p = result.getData();
            if (p != null) {
                if (PREVIEWS.size() >= MAX_CACHED_PREVIEWS) PREVIEWS.clear();
                PREVIEWS.put(url, p);
            }
            INFLIGHT.remove(url);
            for (Callback c : waiters) { if (c != null) c.onPreview(p); }
        }, "link-preview").start();
    }

    /**
     * Result-typed variant of {@link #fetchSync(String)} (remediation 2.3.1):
     * failures carry a categorized {@link AppException} instead of a bare null.
     */
    @NonNull public static Result<Preview> fetchResult(@Nullable String url) {
        if (url == null || url.isEmpty()) {
            return Result.failure(new AppException(AppException.Code.NOT_FOUND, "empty url"));
        }
        String normalized = normalizeUrl(url);
        if (normalized == null || !isHttpUrl(normalized) || isLocalAddress(normalized)) {
            return Result.failure(new AppException(AppException.Code.FORBIDDEN, "url blocked or invalid"));
        }
        try {
            Fetched f = fetchBytes(normalized, MAX_HTML_BYTES, "text/html,application/xhtml+xml", false);
            if (f == null) {
                return Result.failure(new AppException(AppException.Code.SERVER, "no preview response"));
            }
            String finalUrl = f.url;
            Preview p = new Preview(); p.url = finalUrl;
            try { p.domain = cleanDomain(new URL(finalUrl).getHost()); } catch (Throwable ignored) {}
            String html = new String(f.body, "UTF-8");
            p.title = clean(meta(html, "og:title"));
            if (p.title == null) p.title = clean(between(html, "<title", "</title>"));
            p.description = clean(meta(html, "og:description"));
            if (p.description == null) p.description = clean(metaName(html, "description"));
            p.image = resolveUrl(finalUrl, clean(meta(html, "og:image")));
            if (p.image == null) p.image = resolveUrl(finalUrl, clean(meta(html, "twitter:image")));
            return Result.success(p);
        } catch (java.net.SocketTimeoutException e) {
            return Result.failure(new AppException(AppException.Code.TIMEOUT, "preview timeout", e));
        } catch (java.io.IOException e) {
            return Result.failure(new AppException(AppException.Code.NETWORK, "preview network error", e));
        } catch (Throwable t) {
            return Result.failure(new AppException(AppException.Code.PARSE, "preview parse error", t));
        }
    }

    @NonNull public static Preview fetchSync(@NonNull String url) throws Exception {
        Result<Preview> result = fetchResult(url);
        if (result.isFailure()) throw result.getError();
        return result.getData();
    }

    /**
     * One HTTP response after manual redirect validation.
     * The final URL is kept so relative og:image links resolve against the
     * page that actually served the HTML.
     */
    private static final class Fetched {
        final byte[] body;
        final String url;
        Fetched(byte[] body, String url) { this.body = body; this.url = url; }
    }

    /**
     * Fetch a URL with SSRF protections: only http(s), every redirect target
     * is re-validated, automatic redirects are disabled, and the host must
     * resolve exclusively to globally routable addresses. The Content-Type is
     * checked and the body is capped at maxBytes.
     */
    private static Fetched fetchBytes(String rawUrl, int maxBytes, String accept,
                                      boolean image) throws Exception {
        int maxRedirects = 5;
        for (int hop = 0; hop <= maxRedirects; hop++) {
            if (!isHttpUrl(rawUrl) || isLocalAddress(rawUrl)) return null;
            HttpURLConnection c = (HttpURLConnection) new URL(rawUrl).openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) Hydra/1.0");
                c.setRequestProperty("Accept", accept);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) return null;
                    String next;
                    try {
                        next = new URL(new URL(rawUrl), loc.trim()).toString();
                    } catch (Throwable t) {
                        return null;
                    }
                    if (!isHttpUrl(next) || isLocalAddress(next)) return null;
                    rawUrl = next;
                    continue;
                }
                if (code < 200 || code >= 300) return null;
                String ct = c.getContentType();
                String ctLower = ct == null ? "" : ct.toLowerCase(Locale.ROOT);
                if (image) {
                    if (!(ctLower.startsWith("image/")
                            || ctLower.startsWith("application/octet-stream"))) return null;
                } else {
                    if (!(ctLower.startsWith("text/html")
                            || ctLower.startsWith("application/xhtml+xml"))) return null;
                }
                long declared = c.getContentLengthLong();
                if (declared > maxBytes) return null;
                byte[] body = readLimited(c.getInputStream(), maxBytes);
                return new Fetched(body, rawUrl);
            } finally {
                c.disconnect();
            }
        }
        return null;
    }

    /** Load an og:image without blocking the caller. Results (even failures) are cached. */
    public static void loadImage(@Nullable String url, int maxPx, @Nullable ImageCallback cb) {
        if (url == null || url.isEmpty()) return;
        // Only cheap syntax validation here: this method is called on the UI
        // thread, so DNS resolution / SSRF checks happen on the worker below.
        if (!isHttpUrl(url)) { if (cb != null) cb.onImage(null); return; }
        Bitmap cached = IMAGES.get(url);
        if (cached != null) { if (cb != null) cb.onImage(cached); return; }
        final java.util.List<ImageCallback> waiters = new java.util.concurrent.CopyOnWriteArrayList<>();
        if (cb != null) waiters.add(cb);
        java.util.List<ImageCallback> existing = IMAGES_INFLIGHT.putIfAbsent(url, waiters);
        if (existing != null) {
            if (cb != null) existing.add(cb);
            return;
        }
        new Thread(() -> {
            Bitmap bmp = null;
            try {
                Fetched f = fetchBytes(url, MAX_IMAGE_BYTES, "image/*", true);
                if (f != null) {
                    byte[] bytes = f.body;
                    BitmapFactory.Options o = new BitmapFactory.Options();
                    o.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                    if (o.outWidth > 0 && o.outHeight > 0) {
                        int sample = 1;
                        while (o.outWidth / sample > maxPx || o.outHeight / sample > maxPx) sample *= 2;
                        BitmapFactory.Options o2 = new BitmapFactory.Options();
                        o2.inSampleSize = Math.max(1, sample);
                        bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o2);
                    }
                }
            } catch (Throwable ignored) {}
            if (bmp != null) {
                if (IMAGES.size() > 40) IMAGES.clear();
                IMAGES.put(url, bmp);
            }
            IMAGES_INFLIGHT.remove(url);
            for (ImageCallback c : waiters) { if (c != null) c.onImage(bmp); }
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

    private static boolean isHttpUrl(String url) {
        if (url == null) return false;
        try {
            URL u = new URL(url);
            String scheme = u.getProtocol();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return false;
            String host = u.getHost();
            return host != null && !host.isEmpty();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * True when the URL points (directly or after DNS resolution) at anything
     * that is not a globally routable public address: localhost, RFC1918,
     * loopback, link-local, CGNAT, multicast, documentation ranges, IPv6 ULA
     * and IPv4-mapped IPv6 forms. Unresolvable or malformed hosts fail closed.
     */
    static boolean isLocalAddress(String url) {
        if (url == null || url.isEmpty()) return true;
        String host;
        try {
            URL u = new URL(url);
            String scheme = u.getProtocol();
            if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) return true;
            host = u.getHost();
        } catch (Throwable t) {
            return true;
        }
        return isLocalHost(host);
    }

    private static boolean isLocalHost(String rawHost) {
        if (rawHost == null) return true;
        String host = rawHost.trim().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        while (host.endsWith(".")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty()) return true;
        if (host.equals("localhost") || host.endsWith(".localhost")
                || host.equals("localhost.localdomain") || host.equals("ip6-localhost")
                || host.equals("ip6-loopback")) return true;
        // A zone id / percent-encoded IPv6 literal is never a normal web host.
        if (host.contains("%")) return true;
        // Numeric/hex host forms must not slip past the check.
        if (host.startsWith("0x") || host.contains("0x")) {
            try {
                InetAddress[] all = InetAddress.getAllByName(host);
                for (InetAddress a : all) if (!isPublicAddress(a)) return true;
                return false;
            } catch (Throwable t) {
                return true;
            }
        }
        try {
            InetAddress[] all = InetAddress.getAllByName(host);
            if (all == null || all.length == 0) return true;
            for (InetAddress a : all) {
                if (a == null || !isPublicAddress(a)) return true;
            }
            return false;
        } catch (Throwable t) {
            // Do not let DNS failures turn into an unchecked request path.
            return true;
        }
    }

    private static boolean isPublicAddress(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) return false;
        byte[] ip = a.getAddress();
        if (ip == null || ip.length != 4 && ip.length != 16) return false;
        if (ip.length == 4) return isPublicIPv4(ip, 0);
        // IPv4-mapped (::ffff:a.b.c.d) and IPv4-compatible (::a.b.c.d) forms.
        boolean first10Zero = true;
        for (int i = 0; i < 10; i++) if (ip[i] != 0) { first10Zero = false; break; }
        if (first10Zero) {
            int b10 = ip[10] & 0xff, b11 = ip[11] & 0xff;
            if (b10 == 0xff && b11 == 0xff) return isPublicIPv4(ip, 12);
            if (b10 == 0 && b11 == 0) {
                boolean last4Zero = ip[12] == 0 && ip[13] == 0 && ip[14] == 0 && ip[15] == 0;
                if (last4Zero) return false; // ::
                if (ip[12] == 0 && ip[13] == 0) {
                    // deprecated IPv4-compatible form ::a.b.c.d
                    return isPublicIPv4(ip, 12);
                }
            }
        }
        int b0 = ip[0] & 0xff, b1 = ip[1] & 0xff;
        if ((b0 & 0xfe) == 0xfc) return false;          // fc00::/7 ULA
        if (b0 == 0xfe && (b1 & 0xc0) == 0x80) return false; // fe80::/10 link-local
        if (b0 == 0xfe && (b1 & 0xc0) == 0xc0) return false; // fec0::/10 site-local
        if (b0 == 0xff) return false;                   // ff00::/8 multicast
        if (b0 == 0x20 && b1 == 0x01 && (ip[2] & 0xff) == 0x0d && (ip[3] & 0xff) == 0xb8) return false; // 2001:db8::/32 doc
        if (b0 == 0x01 && b1 == 0x00 && ip[2] == 0 && ip[3] == 0 && ip[4] == 0 && ip[5] == 0
                && ip[6] == 0 && ip[7] == 0) return false; // 100::/64 discard
        return true;
    }

    private static boolean isPublicIPv4(byte[] ip, int off) {
        int a = ip[off] & 0xff, b = ip[off + 1] & 0xff;
        int c = ip[off + 2] & 0xff, d = ip[off + 3] & 0xff;
        if (a == 0) return false;                       // 0.0.0.0/8
        if (a == 10) return false;                      // 10.0.0.0/8
        if (a == 100 && b >= 64 && b <= 127) return false; // 100.64.0.0/10 CGNAT
        if (a == 127) return false;                     // loopback
        if (a == 169 && b == 254) return false;         // link-local / metadata
        if (a == 172 && b >= 16 && b <= 31) return false; // 172.16.0.0/12
        if (a == 192 && b == 168) return false;         // 192.168.0.0/16
        if (a == 192 && b == 0 && c == 0) return false; // 192.0.0.0/24
        if (a == 192 && b == 0 && c == 2) return false; // 192.0.2.0/24 doc
        if (a == 198 && b >= 18 && b <= 19) return false; // 198.18.0.0/15 benchmark
        if (a == 198 && b == 51 && c == 100) return false; // 198.51.100.0/24 doc
        if (a == 203 && b == 0 && c == 113) return false; // 203.0.113.0/24 doc
        if (a >= 224) return false;                     // multicast + reserved
        return true;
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

    private static byte[] readLimited(InputStream in, int max) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n, total = 0;
        while ((n = in.read(buf)) >= 0) {
            if (n == 0) continue;
            if (total + n > max) throw new IOException("response too large");
            bos.write(buf, 0, n);
            total += n;
        }
        return bos.toByteArray();
    }
}
