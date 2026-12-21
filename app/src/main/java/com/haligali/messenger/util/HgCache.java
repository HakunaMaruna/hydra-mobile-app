package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/** Local cache sizing + cleanup. */
public final class HgCache {
    private static final String PREFS = "hg_cache";
    private static final String KEY_GB = "cache_size_gb";
    public static final int MIN_GB = 5;
    public static final int DEFAULT_GB = 5;

    private HgCache() {}

    public static int getCacheSizeGb(@NonNull Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int gb = p.getInt(KEY_GB, DEFAULT_GB);
        return Math.max(MIN_GB, gb);
    }

    public static void setCacheSizeGb(@NonNull Context ctx, int gb) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit().putInt(KEY_GB, Math.max(MIN_GB, gb)).apply();
    }

    public static long getCacheSizeBytes(@NonNull Context ctx) { return getCacheSizeGb(ctx) * 1024L * 1024L * 1024L; }

    @NonNull public static File cacheRoot(@NonNull Context ctx) {
        File d = new File(ctx.getCacheDir(), "hg_cache");
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    @NonNull public static File mediaDir(@NonNull Context ctx) {
        File d = new File(cacheRoot(ctx), "media");
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    public static final class Usage {
        public long total;   // device total
        public long used;    // device used (total-free)
        public long photos;  // cached images
        public long media;   // cached video/audio/other media
        public long other;   // app cache other
        public long downloads;// hg_download size (not counted as cache)
        public long limit;   // configured cache limit
    }

    @NonNull public static Usage usage(@NonNull Context ctx) {
        Usage u = new Usage();
        try {
            File root = android.os.Environment.getDataDirectory();
            android.os.StatFs stat = new android.os.StatFs(root.getAbsolutePath());
            long total = stat.getBlockCountLong() * stat.getBlockSizeLong();
            long free = stat.getAvailableBlocksLong() * stat.getBlockSizeLong();
            u.total = total; u.used = Math.max(0, total - free);
        } catch (Throwable ignored) {}
        u.limit = getCacheSizeBytes(ctx);
        long[] cache = folderStats(ctx.getCacheDir());
        u.other = cache[0];
        long[] media = folderStats(mediaDir(ctx));
        u.media = media[0];
        u.photos = countImages(mediaDir(ctx)) + countImages(new File(cacheRoot(ctx), "photos"));
        // approximate photo/media split inside cache
        u.downloads = folderStats(DownloadStore.dir(ctx))[0];
        return u;
    }

    /** [totalBytes, fileCount] */
    public static long[] folderStats(@Nullable File f) {
        long[] out = new long[2];
        if (f == null || !f.exists()) return out;
        if (f.isFile()) { out[0] = f.length(); out[1] = 1; return out; }
        File[] kids = f.listFiles();
        if (kids == null) return out;
        for (File k : kids) { long[] c = folderStats(k); out[0] += c[0]; out[1] += c[1]; }
        return out;
    }

    private static long countImages(File f) { return 0; }

    /** Clear cached media, keep downloads + database + keys. */
    public static void clearMediaCache(@NonNull Context ctx) {
        deleteContents(mediaDir(ctx));
        deleteContents(new File(ctx.getCacheDir(), "upload"));
        deleteContents(new File(ctx.getCacheDir(), "camera"));
        deleteContents(new File(ctx.getCacheDir(), "media"));
    }

    /** Clear app local cache (cacheDir), keep hg_download + Room messages + keys. */
    public static void clearLocalCache(@NonNull Context ctx) {
        deleteContents(ctx.getCacheDir());
        clearMediaCache(ctx);
    }

    public static void deleteContents(@Nullable File f) {
        if (f == null || !f.exists()) return;
        if (f.isFile()) { try { //noinspection ResultOfMethodCallIgnored
                f.delete(); } catch (Throwable ignored) {} return; }
        File[] kids = f.listFiles();
        if (kids == null) return;
        for (File k : kids) deleteContents(k);
    }
}
