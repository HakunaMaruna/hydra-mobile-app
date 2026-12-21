package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;

import androidx.exifinterface.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Stores the user's profile photo as a private app file so it survives restarts. */
public final class ProfilePhoto {
    private static final String PREFS = "profile";
    private static final String KEY_PATH = "photo_path";
    private static final String KEY_REMOVED = "removed";
    private static final String FILE = "avatar.jpg";

    private ProfilePhoto() {}

    /**
     * True after the user explicitly removed their photo. Unlike a missing
     * file on a fresh install (which self-heals from the server), an explicit
     * removal must also clear the server copy and stay removed.
     */
    public static boolean isRemoved(@NonNull Context ctx) {
        try { return prefs(ctx).getBoolean(KEY_REMOVED, false); }
        catch (Throwable t) { return false; }
    }

    private static File file(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "profile");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, FILE);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Copy the picked image into our own storage. Returns true on success. */
    public static boolean save(@NonNull Context ctx, @NonNull Uri uri) {
        try {
            byte[] bytes = read(ctx, uri);
            Bitmap bmp = decode(bytes);
            if (bmp == null) return false;
            int rotation = exifDegrees(bytes);
            if (rotation != 0) {
                Matrix m = new Matrix();
                m.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (rotated != bmp) bmp.recycle();
                bmp = rotated;
            }
            File out = file(ctx);
            try (FileOutputStream os = new FileOutputStream(out)) {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 90, os)) return false;
                os.flush();
            }
            bmp.recycle();
            // commit(), not apply(): a process kill (e.g. during an APK update
            // install moments later) must not lose the path while the file stays.
            prefs(ctx).edit().putString(KEY_PATH, out.getAbsolutePath()).putBoolean(KEY_REMOVED, false).commit();
            return true;
        } catch (Throwable t) {
            DiagLog.w("PROFILE", "save failed: " + t);
            return false;
        }
    }

    /** @return the stored photo, or null if none. */
    @Nullable public static Bitmap load(@NonNull Context ctx) {
        try {
            String path = prefs(ctx).getString(KEY_PATH, null);
            File f = (path != null && !path.isEmpty()) ? new File(path) : null;
            if (f == null || !f.exists()) {
                // Fallback: default file location (survives pref loss / relogin).
                File def = file(ctx);
                if (def.exists()) {
                    prefs(ctx).edit().putString(KEY_PATH, def.getAbsolutePath()).commit();
                    f = def;
                } else {
                    return null;
                }
            }
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        } catch (Throwable t) {
            return null;
        }
    }

    /** Store already-encoded avatar bytes (e.g. restored from the server vCard). */
    public static boolean saveBytes(@NonNull Context ctx, byte[] bytes) {
        try {
            if (bytes == null || bytes.length == 0) return false;
            File out = file(ctx);
            try (FileOutputStream os = new FileOutputStream(out)) {
                os.write(bytes);
                os.flush();
            }
            prefs(ctx).edit().putString(KEY_PATH, out.getAbsolutePath()).putBoolean(KEY_REMOVED, false).commit();
            return true;
        } catch (Throwable t) {
            DiagLog.w("PROFILE", "saveBytes failed: " + t);
            return false;
        }
    }

    /** @return raw bytes of the stored avatar file, or null. Uses the same
     *  default-file fallback as load(): without it, a lost pref made the
     *  login-time publish believe there was no photo and wipe the server's. */
    public static byte[] readBytes(@NonNull Context ctx) {
        try {
            String path = prefs(ctx).getString(KEY_PATH, null);
            File f = (path != null && !path.isEmpty()) ? new File(path) : null;
            if (f == null || !f.exists()) {
                File def = file(ctx);
                if (!def.exists()) return null;
                prefs(ctx).edit().putString(KEY_PATH, def.getAbsolutePath()).commit();
                f = def;
            }
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    public static void clear(@NonNull Context ctx) {
        try {
            File f = file(ctx);
            if (f.exists()) f.delete();
            prefs(ctx).edit().remove(KEY_PATH).putBoolean(KEY_REMOVED, true).apply();
        } catch (Throwable ignored) {}
    }

    private static byte[] read(Context ctx, Uri uri) throws Exception {
        InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IllegalArgumentException("cannot open " + uri);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally { try { in.close(); } catch (Throwable ignored) {} }
    }

    /** Downscale large camera photos so the avatar stays small. */
    private static Bitmap decode(byte[] bytes) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new ByteArrayInputStream(bytes), null, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int sample = 1;
        while (o.outWidth / sample > 512 || o.outHeight / sample > 512) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = Math.max(1, sample);
        o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeStream(new ByteArrayInputStream(bytes), null, o2);
    }

    private static int exifDegrees(byte[] bytes) {
        try {
            ExifInterface exif = new ExifInterface(new ByteArrayInputStream(bytes));
            int o = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (o == ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) {}
        return 0;
    }
}
