package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;

/** Local cache of downloaded contact avatars, keyed by full bare JID.
 *  The old key used only the localpart, so e.g. pradamarunas@localhost (user)
 *  and pradamarunas@conference.localhost (room) shared one cache file. */
public final class AvatarStore {
    private AvatarStore() {}

    private static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "avatars");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String bare(String jid) {
        if (jid == null) return "unknown";
        int slash = jid.indexOf('/');
        return slash >= 0 ? jid.substring(0, slash) : jid;
    }

    private static String key(String jid) {
        return bare(jid).replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /** Pre-fix cache key (localpart only); kept so stale files can be purged. */
    private static String legacyKey(String jid) {
        if (jid == null) return "unknown";
        int at = jid.indexOf('@');
        String s = at >= 0 ? jid.substring(0, at) : jid;
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        return s.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /** True for GIF87a/GIF89a header bytes. */
    public static boolean isGifBytes(@Nullable byte[] data) {
        if (data == null || data.length < 6) return false;
        return data[0] == 'G' && data[1] == 'I' && data[2] == 'F' && data[3] == '8'
                && (data[4] == '7' || data[4] == '9') && data[5] == 'a';
    }

    public static void save(@NonNull Context ctx, @NonNull String jid, byte[] bytes) {
        try {
            if (bytes == null || bytes.length == 0) return;
            boolean gif = isGifBytes(bytes);
            File f = new File(dir(ctx), key(jid) + (gif ? ".gif" : ".jpg"));
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(bytes);
                os.flush();
            }
            // Only one format is current: a new static photo replaces an old
            // GIF avatar and vice versa.
            new File(dir(ctx), key(jid) + (gif ? ".jpg" : ".gif")).delete();
            // Purge any stale pre-fix cache entry for this JID.
            new File(dir(ctx), legacyKey(jid) + ".jpg").delete();
            // A changed photo appends to the profile history instead of
            // replacing the only copy (Telegram-style photo history).
            recordHistory(ctx, jid, bytes);
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "cache save failed for " + jid + ": " + t);
        }
    }

    /** Saves an animated GIF avatar (keeps animation; replaces any static photo). */
    public static void saveGif(@NonNull Context ctx, @NonNull String jid, byte[] gif) {
        if (isGifBytes(gif)) save(ctx, jid, gif);
    }

    /** @return bytes of the cached animated GIF avatar, or null. */
    @Nullable public static byte[] loadGifBytes(@NonNull Context ctx, @NonNull String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".gif");
            if (!f.exists()) return null;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[16 * 1024];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                return buf.toByteArray();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean hasGif(@NonNull Context ctx, @NonNull String jid) {
        try { return new File(dir(ctx), key(jid) + ".gif").exists(); }
        catch (Throwable t) { return false; }
    }

    /** True when any cached avatar file (static or animated) exists. */
    public static boolean has(@NonNull Context ctx, @NonNull String jid) {
        try {
            return new File(dir(ctx), key(jid) + ".jpg").exists()
                    || new File(dir(ctx), key(jid) + ".gif").exists();
        } catch (Throwable t) { return false; }
    }

    /**
     * Binds an avatar ImageView: animated GIF when the peer/entity has one,
     * otherwise the cached bitmap. Returns true when an image was set.
     */
    public static boolean setImage(@NonNull android.widget.ImageView view,
                                   @NonNull Context ctx, @NonNull String jid) {
        try {
            byte[] gif = loadGifBytes(ctx, jid);
            if (gif != null) {
                try {
                    view.setImageDrawable(new GifDrawable(gif));
                    return true;
                } catch (Throwable t) {
                    DiagLog.w("AVATAR", "gif bind failed", t);
                }
            }
            Bitmap bmp = load(ctx, jid);
            if (bmp != null) { view.setImageBitmap(bmp); return true; }
        } catch (Throwable t) {
            // A failed avatar bind must never take the calling screen down
            // (large GIF/photo decode can fail with an Error, not an Exception).
            DiagLog.w("AVATAR", "avatar bind failed", t);
        }
        return false;
    }

    // ---- profile photo history (all photos this client has seen) ----

    private static final int HISTORY_MAX_PER_JID = 50;

    private static File historyDir(Context ctx, String jid) {
        File d = new File(ctx.getFilesDir(), "avatar_history/" + key(jid));
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String sha256Hex(byte[] data) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Append a photo to the JID's history (deduped by content hash, so
     * repeated downloads of the current photo never spam the gallery).
     * Order is by file mtime, newest first; capped at {@link #HISTORY_MAX_PER_JID}.
     */
    public static void recordHistory(@Nullable Context ctx, @Nullable String jid, byte[] bytes) {
        if (ctx == null || jid == null || bytes == null || bytes.length == 0) return;
        try {
            String sha = sha256Hex(bytes);
            if (sha == null) return;
            File d = historyDir(ctx, jid);
            // Keep the real format so animated GIF avatars replay in the
            // gallery instead of being stored with a misleading .jpg suffix.
            String ext = isGifBytes(bytes) ? ".gif" : ".jpg";
            File target = new File(d, sha + ext);
            if (!target.exists()) {
                try (FileOutputStream os = new FileOutputStream(target)) {
                    os.write(bytes);
                    os.flush();
                }
                target.setLastModified(System.currentTimeMillis());
            }
            pruneHistory(d);
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "history record failed for " + jid + ": " + t);
        }
    }

    private static boolean isHistoryFile(String name) {
        return name != null && (name.endsWith(".jpg") || name.endsWith(".gif"));
    }

    private static void pruneHistory(File dir) {
        try {
            File[] files = dir.listFiles((d, name) -> isHistoryFile(name));
            if (files == null || files.length <= HISTORY_MAX_PER_JID) return;
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < files.length - HISTORY_MAX_PER_JID; i++) {
                //noinspection ResultOfMethodCallIgnored
                files[i].delete();
            }
        } catch (Throwable ignored) {}
    }

    /** All photos ever seen for the JID, newest first. Seeds from the
     *  current cache file on first use so pre-history installs still show
     *  their current photo. */
    @NonNull public static java.util.List<File> history(@Nullable Context ctx, @Nullable String jid) {
        java.util.List<File> out = new java.util.ArrayList<>();
        if (ctx == null || jid == null) return out;
        try {
            File d = historyDir(ctx, jid);
            File[] files = d.listFiles((dir, name) -> isHistoryFile(name));
            if ((files == null || files.length == 0)) {
                byte[] current = loadBytes(ctx, jid);
                if (current != null) {
                    recordHistory(ctx, jid, current);
                    files = d.listFiles((dir, name) -> isHistoryFile(name));
                }
            }
            if (files != null) {
                java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                out.addAll(java.util.Arrays.asList(files));
            }
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "history list failed for " + jid + ": " + t);
        }
        return out;
    }

    /** Remove cached avatar(s) for the peer (current + legacy keys). */
    public static void delete(@NonNull Context ctx, @NonNull String jid) {
        try {
            new File(dir(ctx), key(jid) + ".jpg").delete();
            new File(dir(ctx), key(jid) + ".gif").delete();
            new File(dir(ctx), legacyKey(jid) + ".jpg").delete();
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "cache delete failed for " + jid + ": " + t);
        }
    }

    private static final java.util.Map<String, android.graphics.Bitmap> INITIAL_CACHE =
            new java.util.HashMap<>();

    /** Drop decoded/initial bitmaps so a different account never sees old avatars. */
    public static void clearMemoryCache() {
        synchronized (INITIAL_CACHE) { INITIAL_CACHE.clear(); }
        try { LOAD_CACHE.evictAll(); } catch (Throwable ignored) {}
    }

    /** Cached photo if present, else a generated round initial avatar. Never null. */
    /** Bundled avatar drawable for official system bots, or 0. */
    public static int systemBotAvatarRes(@Nullable String jid) {
        String lp = "";
        if (jid != null) {
            int at = jid.indexOf('@');
            lp = (at >= 0 ? jid.substring(0, at) : jid).trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (lp.equals("botfather") || lp.equals("botfather_bot") || lp.equals("botfather_app")) return com.haligali.messenger.R.drawable.bot_avatar_botfather;
        if (lp.equals("tokenbot")) return com.haligali.messenger.R.drawable.bot_avatar_tokenbot;
        if (lp.equals("support")) return com.haligali.messenger.R.drawable.bot_avatar_support;
        if (lp.equals("hgmonitor_bot")) return com.haligali.messenger.R.drawable.bot_avatar_monitor;
        return 0;
    }

    @NonNull public static android.graphics.Bitmap loadOrInitial(@NonNull Context ctx, @NonNull String jid, @Nullable String name) {
        android.graphics.Bitmap bmp = load(ctx, jid);
        if (bmp != null) return bmp;
        int sysRes = systemBotAvatarRes(jid);
        if (sysRes != 0) {
            try {
                android.graphics.Bitmap sysBmp = android.graphics.BitmapFactory.decodeResource(
                        ctx.getResources(), sysRes);
                if (sysBmp != null) return sysBmp;
            } catch (Throwable ignored) {}
        }
        String key = bare(jid);
        synchronized (INITIAL_CACHE) {
            android.graphics.Bitmap cached = INITIAL_CACHE.get(key);
            if (cached != null) return cached;
        }
        String letter = "?";
        if (name != null) {
            String t = name.trim();
            if (!t.isEmpty()) letter = t.substring(0, 1).toUpperCase(java.util.Locale.ROOT);
        }
        int size = 144;
        android.graphics.Bitmap out = android.graphics.Bitmap.createBitmap(
                size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(out);
        android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        int color;
        try {
            color = androidx.core.content.ContextCompat.getColor(ctx, com.haligali.messenger.R.color.hg_primary);
        } catch (Throwable t) {
            color = 0xFF5A6270;
        }
        paint.setColor(color);
        canvas.drawOval(0, 0, size, size, paint);
        paint.setColor(0xFFFFFFFF);
        paint.setTypeface(android.graphics.Typeface.create(
                android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD));
        paint.setTextSize(size * 0.45f);
        paint.setTextAlign(android.graphics.Paint.Align.CENTER);
        float baseline = size * 0.5f - (paint.descent() + paint.ascent()) / 2f;
        canvas.drawText(letter, size / 2f, baseline, paint);
        synchronized (INITIAL_CACHE) {
            if (INITIAL_CACHE.size() > 64) INITIAL_CACHE.clear();
            INITIAL_CACHE.put(key, out);
        }
        return out;
    }

    /** @return last modified time of the cached avatar, or 0. */
    public static long lastModified(@NonNull Context ctx, @NonNull String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            File g = new File(dir(ctx), key(jid) + ".gif");
            return Math.max(f.exists() ? f.lastModified() : 0L, g.exists() ? g.lastModified() : 0L);
        } catch (Throwable t) { return 0L; }
    }

    /** Bounded cache for decoded avatars: list rebinds and full list rebuilds
     *  would otherwise decode the same JPEG files repeatedly. Bounded by
     *  bytes, so low-memory devices evict instead of growing without limit. */
    private static final android.util.LruCache<String, Bitmap> LOAD_CACHE =
            new android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
                @Override
                protected int sizeOf(String k, Bitmap value) {
                    return value.getByteCount();
                }
            };

    /** @return cached avatar for the peer, or null. Legacy localpart files are
     *  intentionally ignored: they may hold stale/collided images. */
    @Nullable public static Bitmap load(@NonNull Context ctx, @NonNull String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            if (!f.exists()) {
                File g = new File(dir(ctx), key(jid) + ".gif");
                if (!g.exists()) return null;
                // GIF fallback for callers that still draw a static Bitmap:
                // BitmapFactory returns the first frame.
                f = g;
            }
            String cacheKey = f.getAbsolutePath() + '|' + f.lastModified() + '|' + f.length();
            Bitmap cached = LOAD_CACHE.get(cacheKey);
            if (cached != null) return cached;
            Bitmap decoded = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (decoded != null) LOAD_CACHE.put(cacheKey, decoded);
            return decoded;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Raw cached JPEG bytes for the peer, or null. */
    public static byte[] loadBytes(@NonNull Context ctx, @NonNull String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            if (!f.exists()) {
                byte[] gif = loadGifBytes(ctx, jid);
                if (gif != null) return gif;
                return null;
            }
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
                byte[] chunk = new byte[16 * 1024];
                int n;
                while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
                return buf.toByteArray();
            }
        } catch (Throwable t) {
            return null;
        }
    }
}
