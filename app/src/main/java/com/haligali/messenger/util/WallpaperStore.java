package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.View;
import android.widget.ImageView;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Stores and applies chat/channel wallpapers: built-in presets or a user photo. */
public final class WallpaperStore {
    public static final int PRESET_DEFAULT = 0;
    public static final int PRESET_NOIR = 1;
    public static final int PRESET_LIGHT = 2;
    public static final int PRESET_DUSK = 3;
    public static final int PRESET_OCEAN = 4;
    public static final int PRESET_EMERALD = 5;
    public static final int PRESET_COUNT = 6;
    public static final int CUSTOM = -1;

    private static final String PREFS = "hg_wallpaper";

    private WallpaperStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String peer) {
        if (peer == null || peer.trim().isEmpty()) return "global";
        return "chat:" + peer.trim().toLowerCase().replaceAll("[^a-z0-9._-]", "_");
    }

    private static String readSpec(Context ctx, String peer) {
        return sp(ctx).getString(key(peer), null);
    }

    /** Returns the stored spec for this peer, or the global one, or the default. */
    @NonNull public static String effectiveSpec(@NonNull Context ctx, @NonNull String peer) {
        String chat = readSpec(ctx, peer);
        if (chat != null && !chat.trim().isEmpty()) return chat.trim();
        String global = readSpec(ctx, null);
        if (global != null && !global.trim().isEmpty()) return global.trim();
        return "preset:0";
    }

    public static int effectivePreset(@NonNull Context ctx, @NonNull String peer) {
        String s = effectiveSpec(ctx, peer);
        if (s.startsWith("preset:")) {
            try { return Integer.parseInt(s.substring("preset:".length()).trim()); }
            catch (Throwable ignored) { return 0; }
        }
        return CUSTOM;
    }

    @Nullable public static String customPath(@NonNull Context ctx, @NonNull String peer) {
        String s = effectiveSpec(ctx, peer);
        if (s.startsWith("custom:")) return s.substring("custom:".length()).trim();
        return null;
    }

    public static void setPreset(@NonNull Context ctx, @NonNull String peer, int preset) {
        if (preset < 0 || preset >= PRESET_COUNT) preset = 0;
        // Replacing a custom wallpaper with a preset frees the old file.
        String old = sp(ctx).getString(key(peer), null);
        if (old != null && old.startsWith("custom:")) {
            try { new File(old.substring("custom:".length()).trim()).delete(); } catch (Throwable ignored) {}
        }
        sp(ctx).edit().putString(key(peer), "preset:" + preset).apply();
    }

    /** Copies the picked image into private storage. Returns true on success. */
    public static boolean setCustom(@Nullable Context ctx, @Nullable String peer, @Nullable Uri uri) {
        if (ctx == null || uri == null) return false;
        try {
            byte[] bytes = readBytes(ctx, uri);
            if (bytes == null || bytes.length == 0) return false;
            File dir = new File(ctx.getFilesDir(), "wallpapers");
            if (!dir.exists()) dir.mkdirs();
            String name = (peer == null ? "global" : key(peer)) + ".jpg";
            File out = new File(dir, name);
            // Remove a previous custom file with the same name before rewriting.
            if (out.exists()) out.delete();
            // Decode and re-encode so the stored file stays reasonably small.
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp == null) return false;
            int rotation = exifDegrees(bytes);
            if (rotation != 0) {
                android.graphics.Matrix m = new android.graphics.Matrix();
                m.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, true);
                if (rotated != bmp) bmp.recycle();
                bmp = rotated;
            }
            try (FileOutputStream os = new FileOutputStream(out)) {
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, 92, os)) return false;
                os.flush();
            }
            bmp.recycle();
            sp(ctx).edit().putString(key(peer), "custom:" + out.getAbsolutePath()).apply();
            return true;
        } catch (Throwable t) {
            DiagLog.w("WALLPAPER", "save failed: " + t);
            return false;
        }
    }

    /** Removes a per-chat override (global reset goes back to the default preset). */
    public static void reset(@NonNull Context ctx, @Nullable String peer) {
        if (peer == null) {
            setPreset(ctx, null, PRESET_DEFAULT);
            return;
        }
        String old = readSpec(ctx, peer);
        if (old != null && old.startsWith("custom:")) {
            try { new File(old.substring("custom:".length()).trim()).delete(); } catch (Throwable ignored) {}
        }
        sp(ctx).edit().remove(key(peer)).apply();
    }

    /** Applies the effective wallpaper to a view (and an optional image view for photos). */
    public static void apply(@Nullable Context ctx, @NonNull String peer, @Nullable View target, @NonNull ImageView photoView) {
        if (ctx == null || target == null) return;
        applySpec(ctx, effectiveSpec(ctx, peer), target, photoView);
    }

    /** Applies an arbitrary stored spec string to a view. */
    public static void applySpec(@Nullable Context ctx, @Nullable String spec, @Nullable View target, @Nullable ImageView photoView) {
        if (ctx == null || target == null) return;
        String s = (spec == null || spec.trim().isEmpty()) ? "preset:0" : spec.trim();
        if (s.startsWith("custom:")) {
            String path = s.substring("custom:".length()).trim();
            File f = new File(path);
            if (!f.exists()) {
                applySpec(ctx, "preset:0", target, photoView);
                return;
            }
            if (photoView != null) {
                Bitmap bmp = decodeSampled(path, 1080, 1920);
                if (bmp != null) {
                    photoView.setImageBitmap(bmp);
                    photoView.setVisibility(View.VISIBLE);
                } else {
                    photoView.setVisibility(View.GONE);
                    photoView.setImageBitmap(null);
                }
            }
            target.setBackgroundColor(Color.TRANSPARENT);
            return;
        }
        if (photoView != null) {
            photoView.setVisibility(View.GONE);
            photoView.setImageBitmap(null);
        }
        int preset = PRESET_DEFAULT;
        if (s.startsWith("preset:")) {
            try { preset = Integer.parseInt(s.substring("preset:".length()).trim()); }
            catch (Throwable ignored) { preset = 0; }
        }
        int imageRes = imageResForPreset(ctx, preset);
        if (imageRes != 0 && photoView != null) {
            photoView.setImageResource(imageRes);
            photoView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            photoView.setVisibility(View.VISIBLE);
            target.setBackgroundColor(Color.TRANSPARENT);
            return;
        }
        Drawable d = presetDrawable(ctx, preset);
        target.setBackground(d);
    }

    /** Returns the drawable resource id for image-based presets, or 0 for color/gradient presets. */
    public static int imageResForPreset(int preset) {
        return imageResForPreset(null, preset);
    }

    public static int imageResForPreset(@Nullable Context ctx, int preset) {
        switch (preset) {
            case PRESET_DEFAULT:
                // Theme-aware default wallpaper (P0-1): light preset for light theme.
                if (ctx != null && !com.haligali.messenger.util.ThemePrefs.isNoir(ctx)) {
                    return R.drawable.wallpaper_light;
                }
                return R.drawable.wallpaper_default;
            case PRESET_LIGHT: return R.drawable.wallpaper_light;
            case PRESET_DUSK: return R.drawable.wallpaper_dusk;
            default: return 0;
        }
    }

    public static boolean isImagePreset(int preset) {
        return imageResForPreset(preset) != 0;
    }

    @NonNull public static Drawable presetDrawable(@NonNull Context ctx, int preset) {
        int imageRes = imageResForPreset(ctx, preset);
        if (imageRes != 0) {
            Drawable d = ContextCompat.getDrawable(ctx, imageRes);
            return d != null ? d : new ColorDrawable(ContextCompat.getColor(ctx, R.color.screen_bg));
        }
        switch (preset) {
            case PRESET_NOIR:
                return new ColorDrawable(ContextCompat.getColor(ctx, R.color.hydra_navy));
            case PRESET_LIGHT:
                return new ColorDrawable(ContextCompat.getColor(ctx, R.color.hg_bg));
            case PRESET_DUSK: {
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{ContextCompat.getColor(ctx, R.color.hg_wallpaper_dusk_start), ContextCompat.getColor(ctx, R.color.hg_wallpaper_dusk_end)});
                g.setCornerRadius(0f);
                return g;
            }
            case PRESET_OCEAN: {
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{ContextCompat.getColor(ctx, R.color.hg_wallpaper_ocean_start), ContextCompat.getColor(ctx, R.color.hg_wallpaper_ocean_end)});
                g.setCornerRadius(0f);
                return g;
            }
            case PRESET_EMERALD: {
                GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[]{ContextCompat.getColor(ctx, R.color.hg_wallpaper_emerald_start), ContextCompat.getColor(ctx, R.color.hg_wallpaper_emerald_end)});
                g.setCornerRadius(0f);
                return g;
            }
            case PRESET_DEFAULT:
            default: {
                Drawable d = ContextCompat.getDrawable(ctx, R.drawable.wallpaper_default);
                return d != null ? d : new ColorDrawable(ContextCompat.getColor(ctx, R.color.screen_bg));
            }
        }
    }

    @NonNull public static String[] presetLabels() {
        return new String[]{"По умолчанию", "Тёмный", "Светлый", "Закат", "Море", "Изумруд"};
    }

    private static Bitmap decodeSampled(String path, int reqW, int reqH) {
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            if (o.outWidth <= 0 || o.outHeight <= 0) return null;
            int sample = 1;
            while (o.outWidth / sample > reqW || o.outHeight / sample > reqH) sample *= 2;
            BitmapFactory.Options o2 = new BitmapFactory.Options();
            o2.inSampleSize = Math.max(1, sample);
            o2.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(path, o2);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readBytes(Context ctx, Uri uri) throws Exception {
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

    private static int exifDegrees(byte[] bytes) {
        try {
            androidx.exifinterface.media.ExifInterface exif =
                    new androidx.exifinterface.media.ExifInterface(new java.io.ByteArrayInputStream(bytes));
            int o = exif.getAttributeInt(androidx.exifinterface.media.ExifInterface.TAG_ORIENTATION,
                    androidx.exifinterface.media.ExifInterface.ORIENTATION_NORMAL);
            if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_90) return 90;
            if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_180) return 180;
            if (o == androidx.exifinterface.media.ExifInterface.ORIENTATION_ROTATE_270) return 270;
        } catch (Throwable ignored) {}
        return 0;
    }
}
