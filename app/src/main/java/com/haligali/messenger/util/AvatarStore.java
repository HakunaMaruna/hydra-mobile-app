package com.haligali.messenger.util;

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

    public static void save(Context ctx, String jid, byte[] jpeg) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            try (FileOutputStream os = new FileOutputStream(f)) {
                os.write(jpeg);
                os.flush();
            }
            // Purge any stale pre-fix cache entry for this JID.
            new File(dir(ctx), legacyKey(jid) + ".jpg").delete();
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "cache save failed for " + jid + ": " + t);
        }
    }

    /** Remove cached avatar(s) for the peer (current + legacy keys). */
    public static void delete(Context ctx, String jid) {
        try {
            new File(dir(ctx), key(jid) + ".jpg").delete();
            new File(dir(ctx), legacyKey(jid) + ".jpg").delete();
        } catch (Throwable t) {
            DiagLog.w("AVATAR", "cache delete failed for " + jid + ": " + t);
        }
    }

    private static final java.util.Map<String, android.graphics.Bitmap> INITIAL_CACHE =
            new java.util.HashMap<>();

    /** Cached photo if present, else a generated round initial avatar. Never null. */
    /** Bundled avatar drawable for official system bots, or 0. */
    public static int systemBotAvatarRes(String jid) {
        String lp = "";
        if (jid != null) {
            int at = jid.indexOf('@');
            lp = (at >= 0 ? jid.substring(0, at) : jid).trim().toLowerCase(java.util.Locale.ROOT);
        }
        if (lp.equals("botfather")) return com.haligali.messenger.R.drawable.bot_avatar_botfather;
        if (lp.equals("tokenbot")) return com.haligali.messenger.R.drawable.bot_avatar_tokenbot;
        if (lp.equals("support")) return com.haligali.messenger.R.drawable.bot_avatar_support;
        if (lp.equals("hgmonitor_bot")) return com.haligali.messenger.R.drawable.bot_avatar_monitor;
        return 0;
    }

    public static android.graphics.Bitmap loadOrInitial(Context ctx, String jid, String name) {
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
            color = 0xFF3A5BFF;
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
    public static long lastModified(Context ctx, String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            return f.exists() ? f.lastModified() : 0L;
        } catch (Throwable t) { return 0L; }
    }

    /** @return cached avatar for the peer, or null. Legacy localpart files are
     *  intentionally ignored: they may hold stale/collided images. */
    public static Bitmap load(Context ctx, String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
            if (!f.exists()) return null;
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) {
            return null;
        }
    }

    /** Raw cached JPEG bytes for the peer, or null. */
    public static byte[] loadBytes(Context ctx, String jid) {
        try {
            File f = new File(dir(ctx), key(jid) + ".jpg");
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
}
