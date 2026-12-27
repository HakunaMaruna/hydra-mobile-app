package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.haligali.messenger.R;

/**
 * Encrypted media upload/download for Hydra.
 *
 * <p>Flow: generate a random AES-256 key per file -> encrypt bytes locally
 * (AES-GCM) -> upload ciphertext to the demo media store -> send the URL+key
 * inside the normal E2EE XMPP message. The media server only stores ciphertext.
 */
public final class MediaStore {
    public static final String KIND_VOICE = "voice";
    public static final String KIND_IMAGE = "image";
    public static final String KIND_VIDEO = "video";
    public static final String KIND_AUDIO = "audio";
    public static final String KIND_FILE = "file";
    /** Telegram-style album limit: one message carries at most five photos. */
    public static final int MAX_ALBUM_PHOTOS = 5;

    // Media endpoint (tiny Python store on the Hydra VPS), reached over
    // HTTPS through Caddy on the public host. Cleartext HTTP is forbidden
    // by the manifest, so the plain :8081 listener is server-side only.
    // Media endpoint is served on the backup/media host. hydrachat.online does
    // not proxy /upload and /files (404), so keep the working host here.
    public static final String UPLOAD_URL = "https://hydra.h2onetwork.pro/upload";
    private static final String MEDIA_PUBLIC = "https://hydra.h2onetwork.pro";

    private static final int GCM_IV = 12;
    private static final int GCM_TAG = 128;
    private static final int GCM_TAG_BYTES = GCM_TAG / 8;

    /**
     * Upper bound for a media download (ciphertext, including IV and GCM tag).
     * Matches the media server's unauthenticated upload cap (100 MB), so a
     * message can never make the client stream an unbounded body into memory
     * or storage.
     */
    public static final long MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024;

    private MediaStore() {}

    public interface ProgressListener { void onProgress(int percent); }

    public static final class UploadResult {
        public final String url;
        public final String keyB64;
        public UploadResult(String url, String keyB64) { this.url = url; this.keyB64 = keyB64; }
    }

    @NonNull public static UploadResult uploadEncrypted(@NonNull Context ctx, @NonNull Uri source) throws Exception {
        return uploadEncrypted(ctx, source, null);
    }

    @NonNull public static UploadResult uploadEncrypted(@NonNull Context ctx, @NonNull Uri source, @Nullable ProgressListener progress) throws Exception {
        if (progress != null) progress.onProgress(1);
        // Stream AES-GCM ciphertext (iv || ct || tag) through a temp file so
        // large videos/files never need several full copies in heap (OOM).
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        byte[] iv = new byte[GCM_IV];
        new SecureRandom().nextBytes(iv);
        File tmp = new File(ctx.getCacheDir(), "upload_enc_" + System.currentTimeMillis() + ".bin");
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG, iv));
            try (InputStream in = ctx.getContentResolver().openInputStream(source);
                 FileOutputStream fos = openTempFile(tmp)) {
                if (in == null) throw new IllegalArgumentException("cannot open " + source);
                fos.write(iv);
                try (CipherOutputStream cos = new CipherOutputStream(fos, cipher)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) >= 0) cos.write(buf, 0, n);
                }
            }
            if (progress != null) progress.onProgress(10);
            String url;
            try (InputStream fin = new FileInputStream(tmp)) {
                url = httpPutStream(fin, tmp.length(), progress);
            }
            if (progress != null) progress.onProgress(100);
            return new UploadResult(url, Base64.encodeToString(key, Base64.NO_WRAP));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    /** Exact byte size of a picker Uri, or -1 when the provider cannot report it. */
    public static long sourceSize(@NonNull Context ctx, @NonNull Uri uri) {
        return querySize(ctx, uri);
    }

    /**
     * Upload WITHOUT encryption (article media: channel posts are plain
     * text, so embedded images/files are addressed by a plain URL).
     * Streams the source so multi-gigabyte files never load into memory.
     */
    @NonNull public static String uploadPlain(@NonNull Context ctx, @NonNull Uri source, @Nullable ProgressListener progress) throws Exception {
        // Fast path: a real file on disk — stream it with its exact length.
        if ("file".equals(source.getScheme())) {
            File f = new File(source.getPath());
            if (f.isFile()) {
                try (InputStream in = new FileInputStream(f)) {
                    return httpPutStream(in, f.length(), progress);
                }
            }
        }
        long length = querySize(ctx, source);
        // Spool to a temp file first: provider-reported sizes are not always
        // exact, and a fixed-length POST must match the real byte count
        // precisely (the media server rejects short or chunked bodies).
        // The streaming copy keeps memory flat for multi-gigabyte files.
        File tmp = new File(ctx.getCacheDir(), "upload_plain_" + System.currentTimeMillis() + ".bin");
        try {
            try (InputStream in = ctx.getContentResolver().openInputStream(source);
                 OutputStream os = new FileOutputStream(tmp)) {
                if (in == null) throw new IllegalArgumentException("cannot open " + source);
                byte[] buf = new byte[65536];
                long done = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    os.write(buf, 0, n);
                    done += n;
                    if (progress != null && length > 0) {
                        progress.onProgress(Math.min(49, (int) (50L * done / length)));
                    }
                }
                os.flush();
            }
            try (InputStream in = new FileInputStream(tmp)) {
                return httpPutStream(in, tmp.length(), progress);
            }
        } finally {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static long querySize(Context ctx, Uri uri) {
        try {
            android.database.Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.SIZE}, null, null, null);
            if (c != null) {
                try { if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0); }
                finally { c.close(); }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MediaStore", "size query failed: " + t);
        }
        return -1;
    }

    private static String httpPutStream(InputStream in, long length, ProgressListener progress) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(UPLOAD_URL).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(300000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        if (length <= Integer.MAX_VALUE) c.setFixedLengthStreamingMode((int) length);
        else c.setChunkedStreamingMode(65536);
        try (OutputStream os = c.getOutputStream()) {
            byte[] buf = new byte[65536];
            long done = 0;
            int n;
            while ((n = in.read(buf)) >= 0) {
                os.write(buf, 0, n);
                done += n;
                if (progress != null && length > 0) {
                    progress.onProgress(Math.min(99, (int) (100L * done / length)));
                }
            }
            os.flush();
        }
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
        String body = new String(readStream(is), "UTF-8").trim();
        if (code < 200 || code >= 300) throw new RuntimeException("upload " + code + ": " + body);
        if (!body.startsWith("http")) throw new RuntimeException("bad upload response: " + body);
        return normalizeDownloadUrl(body);
    }

    /**
     * Copies a picked content:// Uri into app-private storage and returns a
     * file:// Uri. GetContent only grants a transient read permission, so the
     * raw content Uri becomes unreadable after the process dies or the app is
     * reinstalled (video posters/playback then stay black).
     */
    @NonNull
    public static Uri ensureLocalCopy(@NonNull Context ctx, @Nullable Uri uri) {
        if (uri == null) return null;
        if ("file".equals(uri.getScheme())) return uri;
        try {
            File dir = new File(ctx.getFilesDir(), "outgoing");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String name = guessName(ctx, uri, KIND_FILE);
            String ext = "";
            int dot = name == null ? -1 : name.lastIndexOf('.');
            if (dot > 0 && dot < name.length() - 1) ext = name.substring(dot);
            String fn = "m_" + Integer.toHexString(uri.toString().hashCode()) + ext;
            File out = new File(dir, fn);
            if (out.exists() && out.length() > 0) return Uri.fromFile(out);
            File tmp = new File(dir, fn + ".tmp");
            try (InputStream in = ctx.getContentResolver().openInputStream(uri);
                 FileOutputStream fos = new FileOutputStream(tmp)) {
                if (in == null) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    return uri;
                }
                copy(in, fos);
            }
            if (!tmp.renameTo(out)) {
                try (FileInputStream fin = new FileInputStream(tmp); FileOutputStream fos = new FileOutputStream(out)) {
                    copy(fin, fos);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            if (out.exists() && out.length() > 0) return Uri.fromFile(out);
        } catch (Throwable t) {
            DiagLog.w("MEDIA", "ensureLocalCopy failed: " + t);
        }
        return uri;
    }

    /** Compress image to JPEG for "normal" send; returns a temp file Uri. */
    @NonNull public static Uri compressImage(@NonNull Context ctx, @NonNull Uri source, int maxPx, int quality) {
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = ctx.getContentResolver().openInputStream(source)) { android.graphics.BitmapFactory.decodeStream(in, null, o); }
            int w = o.outWidth, h = o.outHeight;
            if (w <= 0 || h <= 0) return source;
            int sample = 1;
            while (w / sample > maxPx || h / sample > maxPx) sample *= 2;
            android.graphics.BitmapFactory.Options o2 = new android.graphics.BitmapFactory.Options();
            o2.inSampleSize = Math.max(1, sample);
            android.graphics.Bitmap bmp;
            try (InputStream in = ctx.getContentResolver().openInputStream(source)) { bmp = android.graphics.BitmapFactory.decodeStream(in, null, o2); }
            if (bmp == null) return source;
            File dir = new File(ctx.getCacheDir(), "upload");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File out = new File(dir, "img_" + System.currentTimeMillis() + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, fos);
            }
            bmp.recycle();
            return Uri.fromFile(out);
        } catch (Throwable t) {
            return source;
        }
    }

    @NonNull public static File downloadDecrypted(@NonNull Context ctx, @NonNull String url, @NonNull String keyB64, @Nullable String nameHint) throws Exception {
        File dir = new File(ctx.getCacheDir(), "media");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        String safe = (nameHint == null ? "media" : nameHint).replaceAll("[^a-zA-Z0-9._-]", "_");
        String fn = Math.abs(url.hashCode()) + "_" + safe;
        File out = new File(dir, fn);
        if (out.exists() && out.length() > 0) return out;
        byte[] key = Base64.decode(keyB64, Base64.NO_WRAP);
        File tmp = new File(dir, fn + ".tmp");
        try {
            decryptStream(url, key, tmp, null, 0, MAX_DOWNLOAD_BYTES);
            if (!tmp.renameTo(out)) {
                // fallback copy
                try (FileInputStream in = new FileInputStream(tmp); FileOutputStream fos = new FileOutputStream(out)) {
                    copy(in, fos);
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return out;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
    }

    public static byte[] encrypt(byte[] key, byte[] plain) throws Exception {
        byte[] iv = new byte[GCM_IV];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG, iv));
        byte[] ct = c.doFinal(plain);
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return out;
    }

    public static byte[] decrypt(byte[] key, byte[] blob) throws Exception {
        if (blob.length < GCM_IV + 1) throw new IllegalArgumentException("bad blob");
        byte[] iv = new byte[GCM_IV];
        System.arraycopy(blob, 0, iv, 0, GCM_IV);
        byte[] ct = new byte[blob.length - GCM_IV];
        System.arraycopy(blob, GCM_IV, ct, 0, ct.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG, iv));
        return c.doFinal(ct);
    }

    public interface Progress { void onProgress(int percent); }

    /** Download+decrypt to a specific target file (for user-visible downloads). */
    @NonNull public static File downloadDecryptedTo(@NonNull Context ctx, @NonNull String url, @NonNull String keyB64, @Nullable String displayName, @Nullable File targetDir, @Nullable Progress progress) throws Exception {
        if (targetDir == null) targetDir = new File(ctx.getCacheDir(), "media");
        //noinspection ResultOfMethodCallIgnored
        targetDir.mkdirs();
        String safe = (displayName == null || displayName.trim().isEmpty() ? "file" : displayName)
                .replaceAll("[\\/:*?\"<>|]", "_");
        File out = uniqueFile(targetDir, safe);
        byte[] key = Base64.decode(keyB64, Base64.NO_WRAP);
        File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
        try {
            decryptStream(url, key, tmp, progress, 85, MAX_DOWNLOAD_BYTES);
            if (progress != null) progress.onProgress(90);
            if (!tmp.renameTo(out)) {
                try (FileInputStream in = new FileInputStream(tmp); FileOutputStream fos = new FileOutputStream(out)) { copy(in, fos); }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            if (progress != null) progress.onProgress(100);
            return out;
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
    }

    /**
     * Stream an encrypted media response over HTTP(S), decrypt it on the fly
     * with AES-GCM and write plaintext to {@code tmp}. Nothing is buffered
     * whole in memory; the body is capped at {@code maxBytes} (both via the
     * Content-Length header and while reading), and the temporary file is only
     * valid if GCM tag verification succeeds in {@link Cipher#doFinal()}.
     *
     * @return total number of bytes downloaded (IV + ciphertext + tag)
     */
    /**
     * Opens the temporary output file, recreating its folder first.
     *
     * <p>The system trims the app cache while it runs, so the media folder can be
     * gone even though it existed a moment ago; without the retry the whole
     * download failed with {@code open failed: ENOENT}.</p>
     */
    @NonNull private static FileOutputStream openTempFile(@NonNull File tmp) throws IOException {
        File parent = tmp.getParentFile();
        if (parent != null && !parent.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        try {
            return new FileOutputStream(tmp);
        } catch (java.io.FileNotFoundException first) {
            if (parent == null) throw first;
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
            return new FileOutputStream(tmp);
        }
    }

    static long decryptStream(String urlStr, byte[] key, File tmp, Progress progress,
                              int progressMax, long maxBytes) throws Exception {
        if (urlStr == null || urlStr.trim().isEmpty()) throw new IOException("missing media url");
        if (key == null || key.length != 32) throw new IllegalArgumentException("bad media key");
        if (tmp == null) throw new IOException("missing output file");
        URL url = new URL(normalizeDownloadUrl(urlStr));
        String scheme = url.getProtocol();
        if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))) {
            throw new IOException("unsupported media URL scheme: " + scheme);
        }
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(120000);
        c.setRequestMethod("GET");
        try {
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("GET HTTP " + code);
            long total = c.getContentLengthLong();
            if (total > maxBytes) throw new IOException("media too large: " + total);
            long totalCipher = total > GCM_IV ? total - GCM_IV : -1;
            try (InputStream in = c.getInputStream();
                 FileOutputStream fos = openTempFile(tmp)) {
                byte[] iv = readFully(in, GCM_IV);
                if (iv == null) throw new IOException("empty media");
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                        new GCMParameterSpec(GCM_TAG, iv));
                byte[] buf = new byte[65536];
                long got = 0;
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (n == 0) continue;
                    got += n;
                    if (GCM_IV + got > maxBytes) {
                        throw new IOException("media exceeds limit of " + maxBytes + " bytes");
                    }
                    byte[] plainChunk = cipher.update(buf, 0, n);
                    if (plainChunk != null && plainChunk.length > 0) fos.write(plainChunk);
                    // Report progress from the number of bytes downloaded, not
                    // from the decrypted chunk: AES-GCM holds the whole body
                    // back until the tag is verified, so update() may return
                    // nothing for the entire stream and the bar would never move.
                    if (progress != null && totalCipher > 0) {
                        progress.onProgress((int) Math.min(progressMax,
                                (got * progressMax) / totalCipher));
                    }
                }
                if (got < GCM_TAG_BYTES) throw new IOException("media too short");
                byte[] tail = cipher.doFinal();
                if (tail != null && tail.length > 0) fos.write(tail);
                fos.flush();
                return GCM_IV + got;
            }
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) {
                if (off == 0) return null;
                throw new IOException("truncated media");
            }
            off += n;
        }
        return b;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 1; i < 1000; i++) {
            File c = new File(dir, base + " (" + i + ")" + ext);
            if (!c.exists()) return c;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    /**
     * Legacy media URLs embedded in old messages point at the plain-HTTP
     * store (bare IP or host:8081). The store is now served over HTTPS on
     * the public host with the same paths, so rewrite at the transport
     * layer and old voice/photos/files keep downloading.
     */
    @Nullable public static String normalizeDownloadUrl(@Nullable String urlStr) {
        if (urlStr == null) return null;
        if (urlStr.startsWith("http://201.8.90.241:8081/")) {
            return MEDIA_PUBLIC + urlStr.substring("http://201.8.90.241:8081".length());
        }
        if (urlStr.startsWith("http://hydra.h2onetwork.pro:8081/")) {
            return MEDIA_PUBLIC + urlStr.substring("http://hydra.h2onetwork.pro:8081".length());
        }
        return urlStr;
    }


    @NonNull public static String buildMediaBody(@NonNull String kind, @NonNull UploadResult up, @NonNull String mime, @NonNull String name,
                                        long durationMs, @NonNull String waveform, @NonNull String caption) {
        return buildMediaBody(kind, up, mime, name, durationMs, waveform, caption, false);
    }

    @NonNull public static String buildMediaBody(@NonNull String kind, @NonNull UploadResult up, @NonNull String mime, @NonNull String name,
                                        long durationMs, @NonNull String waveform, @NonNull String caption,
                                        boolean original) {
        return buildMediaBody(kind, up, mime, name, durationMs, waveform, caption, original, null, null);
    }

    @NonNull public static String buildMediaBody(@NonNull String kind, @NonNull UploadResult up, @NonNull String mime, @NonNull String name,
                                        long durationMs, @NonNull String waveform, @NonNull String caption,
                                        boolean original, @NonNull String replyToId, @NonNull String replyPreview) {
        return buildMediaBody(kind, up, mime, name, durationMs, waveform, caption, original, replyToId, replyPreview, 0, 0);
    }

    @NonNull public static String buildMediaBody(@NonNull String kind, @NonNull UploadResult up, @Nullable String mime, @Nullable String name,
                                        long durationMs, @Nullable String waveform, @Nullable String caption,
                                        boolean original, @Nullable String replyToId, @Nullable String replyPreview,
                                        int width, int height) {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("kind", kind);
            o.put("url", up.url);
            o.put("key", up.keyB64);
            if (mime != null) o.put("mime", mime);
            if (name != null) o.put("name", name);
            if (durationMs > 0) o.put("dur", durationMs);
            if (width > 0) o.put("w", width);
            if (height > 0) o.put("h", height);
            if (waveform != null) o.put("wave", waveform);
            if (caption != null) o.put("caption", caption);
            // The sender chose "Не сжимать": the receiver keeps the original quality.
            if (original) o.put("orig", true);
            if (replyToId != null && !replyToId.isEmpty()) {
                o.put("reply", replyToId);
                if (replyPreview != null && !replyPreview.isEmpty()) o.put("replyPreview", replyPreview);
            }
            return "HGMEDIA1:" + o.toString();
        } catch (Throwable t) {
            DiagLog.w("MEDIA", "buildMediaBody failed, url-only descriptor: " + t);
            return "HGMEDIA1:{\"url\":\"" + up.url + "\"}";
        }
    }

    /** Build a media descriptor carrying several images (an album) in one message. */
    @NonNull public static String buildAlbumBody(@NonNull java.util.List<UploadResult> ups,
                                        @NonNull java.util.List<String> mimes,
                                        @NonNull java.util.List<String> names,
                                        @NonNull String caption, boolean original) {
        return buildAlbumBody(ups, mimes, names, caption, original, null, null);
    }

    @Nullable public static String buildAlbumBody(@Nullable java.util.List<UploadResult> ups,
                                        @Nullable java.util.List<String> mimes,
                                        @Nullable java.util.List<String> names,
                                        @Nullable String caption, boolean original,
                                        @Nullable String replyToId, @Nullable String replyPreview) {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("kind", KIND_IMAGE);
            org.json.JSONArray items = new org.json.JSONArray();
            String firstUrl = null, firstKey = null;
            int limit = ups == null ? 0 : Math.min(ups.size(), MAX_ALBUM_PHOTOS);
            for (int i = 0; i < limit; i++) {
                UploadResult up = ups.get(i);
                if (up == null) continue;
                JSONObject it = new JSONObject();
                it.put("url", up.url);
                it.put("key", up.keyB64);
                String mime = (mimes != null && i < mimes.size()) ? mimes.get(i) : null;
                String name = (names != null && i < names.size()) ? names.get(i) : null;
                if (mime != null) it.put("mime", mime);
                if (name != null) it.put("name", name);
                items.put(it);
                if (firstUrl == null) { firstUrl = up.url; firstKey = up.keyB64; }
            }
            o.put("items", items);
            // Back-compat single fields (first item).
            if (firstUrl != null) { o.put("url", firstUrl); o.put("key", firstKey); }
            if (caption != null) o.put("caption", caption);
            if (original) o.put("orig", true);
            if (replyToId != null && !replyToId.isEmpty()) {
                o.put("reply", replyToId);
                if (replyPreview != null && !replyPreview.isEmpty()) o.put("replyPreview", replyPreview);
            }
            return "HGMEDIA1:" + o.toString();
        } catch (Throwable t) {
            DiagLog.w("MEDIA", "buildAlbumBody failed, fallback descriptor: " + t);
            // Fallback: send first image only.
            if (ups != null && !ups.isEmpty() && ups.get(0) != null) {
                return buildMediaBody(KIND_IMAGE, ups.get(0), null, null, 0, null, caption, original);
            }
            return "HGMEDIA1:{}";
        }
    }

    public static boolean isMediaBody(@Nullable String body) {
        return body != null && body.startsWith("HGMEDIA1:");
    }

    public static void applyMediaBody(@Nullable com.haligali.messenger.model.Msg m, @Nullable String body) {
        if (m == null || body == null || !body.startsWith("HGMEDIA1:")) return;
        try {
            JSONObject o = new JSONObject(body.substring("HGMEDIA1:".length()));
            m.mediaKind = o.optString("kind", null);
            m.mediaUrl = o.optString("url", null);
            m.mediaKey = o.optString("key", null);
            m.mime = o.optString("mime", null);
            m.fileName = o.optString("name", null);
            m.durationMs = o.optLong("dur", 0);
            m.mediaWidth = o.optInt("w", 0);
            m.mediaHeight = o.optInt("h", 0);
            m.waveform = o.optString("wave", null);
            String caption = o.optString("caption", "");
            m.text = caption;
            m.original = o.optBoolean("orig", false);
            String replyId = o.optString("reply", "");
            if (!replyId.isEmpty()) {
                m.replyToId = replyId;
                String rp = o.optString("replyPreview", "");
                if (!rp.isEmpty()) m.replyPreview = rp;
            }
            // Album (multiple images) support.
            if (o.has("items")) {
                org.json.JSONArray items = o.optJSONArray("items");
                if (items != null && items.length() > 0) {
                    java.util.ArrayList<String> urls = new java.util.ArrayList<>();
                    java.util.ArrayList<String> keys = new java.util.ArrayList<>();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String u = it.optString("url", null);
                        String k = it.optString("key", "");
                        if (u != null && !u.isEmpty()) {
                            urls.add(u);
                            // Keep keys aligned with urls: an item without a key
                            // gets an empty placeholder instead of shifting the rest.
                            keys.add(k == null ? "" : k);
                        }
                    }
                    if (urls.isEmpty()) {
                        // malformed items: fall back to the legacy single fields
                        if (m.mediaUrl == null) m.mediaUrl = o.optString("url", null);
                        if (m.mediaKey == null) m.mediaKey = o.optString("key", null);
                    } else {
                        if (urls.size() > 1) {
                            // One item is a normal single photo, not an album.
                            m.albumMediaUrls = urls;
                            m.albumMediaKeys = keys;
                        }
                        if (m.mediaUrl == null || m.mediaUrl.isEmpty()) m.mediaUrl = urls.get(0);
                        if ((m.mediaKey == null || m.mediaKey.isEmpty()) && !keys.isEmpty() && !keys.get(0).isEmpty())
                            m.mediaKey = keys.get(0);
                    }
                }
            }
            // legacy field for image rendering in existing UI
            if (KIND_IMAGE.equals(m.mediaKind) && m.mediaLocalPath != null) m.imageUri = Uri.fromFile(new File(m.mediaLocalPath)).toString();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MediaStore", "media load failed: " + t);
        }
    }

    private static final java.util.Set<String> ALBUM_DOWNLOADING =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    /** True when the local album entry still points at a usable file/content URI. */
    public static boolean albumLocalValid(@Nullable String local) {
        return albumLocalValid(null, local);
    }

    /** Same as above, but probes content:// URIs (dead picker grants must self-heal). */
    public static boolean albumLocalValid(@Nullable Context ctx, @Nullable String local) {
        if (local == null || local.trim().isEmpty()) return false;
        if (local.startsWith("content://")) {
            if (ctx == null) return true;
            try (android.content.res.AssetFileDescriptor afd =
                         ctx.getContentResolver().openAssetFileDescriptor(android.net.Uri.parse(local), "r")) {
                return afd != null;
            } catch (Exception e) {
                return false;
            }
        }
        if (local.startsWith("file://")) {
            try {
                File f = new File(android.net.Uri.parse(local).getPath());
                return f.exists() && f.length() > 0;
            } catch (Throwable t) { return false; }
        }
        File f = new File(local);
        return f.exists() && f.length() > 0;
    }

    /** Usable local source (path or URI) for album item {@code index}, or null. */
    @Nullable public static String albumLocalSource(@Nullable com.haligali.messenger.model.Msg m, int index) {
        return albumLocalSource(null, m, index);
    }

    @Nullable public static String albumLocalSource(@Nullable Context ctx, @Nullable com.haligali.messenger.model.Msg m, int index) {
        if (m == null || m.albumMediaLocals == null || index < 0 || index >= m.albumMediaLocals.size()) return null;
        String p = m.albumMediaLocals.get(index);
        return albumLocalValid(ctx, p) ? p : null;
    }

    /**
     * Download + decrypt every missing album item in the background, persisting
     * each cached file through {@link com.haligali.messenger.data.ChatStore#updateAlbumLocal}.
     * Safe to call repeatedly (one worker per message id).
     */
    public static void downloadAlbumAsync(@Nullable Context ctx,
                                          @Nullable com.haligali.messenger.model.Msg msg) {
        if (ctx == null || msg == null || msg.id == null) return;
        final java.util.List<String> urls = msg.albumMediaUrls;
        if (urls == null || urls.isEmpty()) return;
        final String msgId = msg.id;
        if (!ALBUM_DOWNLOADING.add(msgId)) return;
        final Context app = ctx.getApplicationContext();
        final java.util.List<String> keys = msg.albumMediaKeys == null
                ? new java.util.ArrayList<String>() : new java.util.ArrayList<>(msg.albumMediaKeys);
        final java.util.List<String> locals = msg.albumMediaLocals == null
                ? new java.util.ArrayList<String>() : new java.util.ArrayList<>(msg.albumMediaLocals);
        new Thread(() -> {
            try {
                for (int i = 0; i < urls.size(); i++) {
                    String existing = i < locals.size() ? locals.get(i) : null;
                    if (albumLocalValid(app, existing)) continue;
                    String url = urls.get(i);
                    String key = i < keys.size() ? keys.get(i) : null;
                    if (url == null || url.isEmpty() || key == null || key.isEmpty()) continue;
                    try {
                        File f = downloadDecrypted(app, url, key, "album_" + msgId + "_" + i);
                        if (f != null && f.length() > 0) {
                            if (locals.size() <= i) {
                                while (locals.size() <= i) locals.add("");
                            }
                            locals.set(i, f.getAbsolutePath());
                            com.haligali.messenger.data.ChatStore.updateAlbumLocal(msgId, i, f.getAbsolutePath());
                        }
                    } catch (Throwable t) {
                        DiagLog.w("MEDIA", "album item " + i + " download failed msg=" + msgId + ": " + t);
                    }
                }
            } finally {
                ALBUM_DOWNLOADING.remove(msgId);
            }
        }, "album-dl-" + msgId).start();
    }

    /** Download a single non-album media item in the background. */
    public static void downloadSingleAsync(@Nullable Context ctx, @Nullable com.haligali.messenger.model.Msg msg) {
        if (ctx == null || msg == null || msg.mediaUrl == null || msg.mediaKey == null) return;
        final Context app = ctx.getApplicationContext();
        final String msgId = msg.id;
        final String url = msg.mediaUrl;
        final String key = msg.mediaKey;
        final String name = msg.fileName != null ? msg.fileName : msg.mediaKind;
        final String kind = msg.mediaKind;
        new Thread(() -> {
            try {
                File f = downloadDecrypted(app, url, key, name);
                if (f == null || !f.exists()) return;
                String img = KIND_IMAGE.equals(kind) ? Uri.fromFile(f).toString() : null;
                com.haligali.messenger.data.ChatStore.updateMediaLocal(msgId, f.getAbsolutePath(), img);
            } catch (Throwable t) {
                DiagLog.w("MEDIA", "download failed: " + t);
            }
        }, "media-dl").start();
    }

    /** Dispatch download for a message: all album items or its single media blob. */
    public static void downloadMediaAsync(@Nullable Context ctx, @Nullable com.haligali.messenger.model.Msg msg) {
        if (ctx == null || msg == null) return;
        if (msg.albumMediaUrls != null && !msg.albumMediaUrls.isEmpty()) downloadAlbumAsync(ctx, msg);
        else downloadSingleAsync(ctx, msg);
    }

    /**
     * Duplicate delivery repair: find the stored copy by its first media URL and
     * download whatever is still missing locally (single item or full album).
     */
    public static void repairMediaAsync(@Nullable Context ctx, @Nullable String peer,
                                        @Nullable com.haligali.messenger.model.Msg incoming) {
        if (ctx == null || incoming == null || incoming.mediaUrl == null) return;
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                com.haligali.messenger.model.Msg existing =
                        com.haligali.messenger.data.ChatStore.findByMediaUrl(peer, incoming.mediaUrl);
                if (existing == null) return;
                if (existing.albumMediaUrls != null && !existing.albumMediaUrls.isEmpty()) {
                    downloadAlbumAsync(app, existing);
                } else if (albumLocalValid(app, existing.mediaLocalPath)) {
                    return;
                } else {
                    downloadSingleAsync(app, existing);
                }
            } catch (Throwable t) {
                DiagLog.w("MEDIA", "repair download failed: " + t);
            }
        }, "media-dl-repair").start();
    }

    public static boolean isSticker(@Nullable com.haligali.messenger.model.Msg m) {
        return m != null && KIND_IMAGE.equals(m.mediaKind)
                && m.fileName != null && m.fileName.startsWith("hgstk_");
    }

    @NonNull public static String displayLabel(@Nullable com.haligali.messenger.model.Msg m) {
        if (m == null || m.mediaKind == null) return m == null ? "" : m.text;
        if (isSticker(m)) return Str.get(R.string.att_sticker);
        switch (m.mediaKind) {
            case KIND_VOICE: return "🎤 " + Str.get(R.string.att_voice);
            case KIND_IMAGE: return "📷 " + Str.get(R.string.att_photo);
            case KIND_VIDEO: return "🎬 " + Str.get(R.string.att_video);
            case KIND_AUDIO: return "🎵 " + Str.get(R.string.att_audio);
            case KIND_FILE: return "📎 " + (m.fileName == null ? Str.get(R.string.att_file) : m.fileName);
            default: return "📎 " + Str.get(R.string.att_attachment);
        }
    }

    @Nullable public static String guessMime(@NonNull Context ctx, @Nullable Uri uri, @Nullable String fallback) {
        try {
            String t = ctx.getContentResolver().getType(uri);
            if (t != null) return t;
        } catch (Throwable ex) {
            com.haligali.messenger.util.DiagLog.w("MediaStore", "mime lookup failed: " + ex);
        }
        String s = uri == null ? null : uri.toString();
        if (s != null) {
            String l = s.toLowerCase();
            if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
            if (l.endsWith(".png")) return "image/png";
            if (l.endsWith(".mp4")) return "video/mp4";
            if (l.endsWith(".m4a")) return "audio/mp4";
            if (l.endsWith(".ogg") || l.endsWith(".opus")) return "audio/ogg";
            if (l.endsWith(".mp3")) return "audio/mpeg";
            if (l.endsWith(".pdf")) return "application/pdf";
        }
        return fallback != null ? fallback : "application/octet-stream";
    }

    @NonNull public static String guessName(@NonNull Context ctx, @NonNull Uri uri, @NonNull String kind) {
        try {
            android.database.Cursor c = ctx.getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null);
            if (c != null) {
                try { if (c.moveToFirst()) { String n = c.getString(0); if (n != null && !n.isEmpty()) return n; } }
                finally { c.close(); }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MediaStore", "name query failed: " + t);
        }
        String ext = ".bin";
        if (KIND_IMAGE.equals(kind)) ext = ".jpg";
        else if (KIND_VOICE.equals(kind)) ext = ".m4a";
        else if (KIND_VIDEO.equals(kind)) ext = ".mp4";
        else if (KIND_AUDIO.equals(kind)) ext = ".audio";
        return kind + "_" + System.currentTimeMillis() + ext;
    }

    private static String httpPut(byte[] data) throws Exception { return httpPut(data, null); }

    private static String httpPut(byte[] data, ProgressListener progress) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(UPLOAD_URL).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream os = c.getOutputStream()) {
            int off = 0;
            int chunk = 8192;
            while (off < data.length) {
                int n = Math.min(chunk, data.length - off);
                os.write(data, off, n);
                off += n;
                if (progress != null) {
                    // Report the real percentage (capped just below completion so the
                    // 100% tick stays with the server acknowledgement).
                    int pct = 25 + (int) (74L * off / Math.max(1, data.length));
                    progress.onProgress(Math.min(99, pct));
                }
            }
            os.flush();
        }
        int code = c.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? c.getInputStream() : c.getErrorStream();
        String body = new String(readStream(is), "UTF-8").trim();
        if (code < 200 || code >= 300) throw new RuntimeException("upload " + code + ": " + body);
        if (!body.startsWith("http")) throw new RuntimeException("bad upload response: " + body);
        return normalizeDownloadUrl(body);
    }

    private static byte[] readAll(Context ctx, Uri uri) throws Exception {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalArgumentException("cannot open " + uri);
            return readStream(in);
        }
    }

    private static byte[] readStream(InputStream in) throws Exception {
        if (in == null) return new byte[0];
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        copy(in, bos);
        return bos.toByteArray();
    }

    private static void copy(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
    }
}
