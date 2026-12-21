package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Per-chat wallpaper storage. Stores a local copy path for reliability. */
public final class ChatWallpaperStore {
    private static final String PREFS = "hg_chat_wallpapers";
    private ChatWallpaperStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
    private static String key(String peer) { return peer == null ? "" : peer; }

    @Nullable public static String getPath(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return null;
        String p = sp(ctx).getString(key(peer), null);
        if (p == null || p.trim().isEmpty()) return null;
        File f = new File(p);
        return f.exists() && f.length() > 0 ? p : null;
    }

    public static void clear(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return;
        String old = sp(ctx).getString(key(peer), null);
        sp(ctx).edit().remove(key(peer)).apply();
        if (old != null) {
            try { new File(old).delete(); } catch (Throwable ignored) {}
        }
    }

    /** Copies selected image to app-private storage and stores path. Returns stored file path or null. */
    @Nullable public static String setFromUri(@Nullable Context ctx, @Nullable String peer, @Nullable Uri uri) {
        if (ctx == null || peer == null || uri == null) return null;
        InputStream in = null;
        FileOutputStream out = null;
        try {
            File dir = new File(ctx.getFilesDir(), "chat_wallpapers");
            if (!dir.exists()) dir.mkdirs();
            String safe = peer.replaceAll("[^a-zA-Z0-9._@-]", "_");
            File dst = new File(dir, safe + ".jpg");
            in = ctx.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            out = new FileOutputStream(dst, false);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            clearPathOnly(ctx, peer); // keep old file cleanup logic simple; overwrite same name
            sp(ctx).edit().putString(key(peer), dst.getAbsolutePath()).apply();
            return dst.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
        }
    }

    private static void clearPathOnly(Context ctx, String peer) {
        String old = sp(ctx).getString(key(peer), null);
        if (old != null) {
            // if same path will be overwritten it's fine; different old path remove
            // no-op here intentionally
        }
    }
}
