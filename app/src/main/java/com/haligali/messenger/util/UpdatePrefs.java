package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/**
 * Update settings and the last known release.
 *
 * <p>Defaults are deliberately useful for our two sideloaded test builds:
 * check automatically, download automatically, but only auto-download on an
 * unmetered connection. Installation itself still needs the Android system
 * confirmation.</p>
 */
public final class UpdatePrefs {
    private static final String PREFS = "hg_updates";

    public static final String STATE_IDLE = "idle";
    public static final String STATE_UP_TO_DATE = "up_to_date";
    public static final String STATE_AVAILABLE = "available";
    public static final String STATE_DOWNLOADED = "downloaded";
    public static final String STATE_FAILED = "failed";

    private UpdatePrefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isAutoCheck(@NonNull Context c) { return sp(c).getBoolean("auto_check", true); }
    public static void setAutoCheck(@NonNull Context c, boolean v) {
        sp(c).edit().putBoolean("auto_check", v).apply();
    }

    public static boolean isAutoDownload(@NonNull Context c) { return sp(c).getBoolean("auto_download", true); }
    public static void setAutoDownload(@NonNull Context c, boolean v) {
        sp(c).edit().putBoolean("auto_download", v).apply();
    }

    public static boolean isWifiOnly(@NonNull Context c) { return sp(c).getBoolean("wifi_only", true); }
    public static void setWifiOnly(@NonNull Context c, boolean v) {
        sp(c).edit().putBoolean("wifi_only", v).apply();
    }

    public static long lastCheckedAt(@NonNull Context c) { return sp(c).getLong("last_checked_at", 0L); }
    @NonNull public static String state(@NonNull Context c) { return sp(c).getString("state", STATE_IDLE); }

    public static void saveChecked(@NonNull Context c, @NonNull String newState) {
        sp(c).edit()
                .putLong("last_checked_at", System.currentTimeMillis())
                .putString("state", newState)
                .apply();
    }

    public static void saveRelease(@NonNull Context c, @Nullable UpdateRelease r, @NonNull String newState, @Nullable File apk) {
        if (r == null) return;
        sp(c).edit()
                .putLong("last_checked_at", System.currentTimeMillis())
                .putString("state", newState)
                .putLong("latest_version_code", r.versionCode)
                .putString("latest_version_name", r.versionName)
                .putString("latest_package_name", r.packageName)
                .putString("latest_apk_url", r.apkUrl)
                .putString("latest_sha256", r.sha256)
                .putLong("latest_size_bytes", r.sizeBytes)
                .putString("latest_notes", r.notes)
                .putBoolean("latest_mandatory", r.mandatory)
                .putBoolean("latest_semver_only", r.semverOnly)
                .putString("latest_source_url", r.sourceUrl)
                .putString("downloaded_path", apk == null ? "" : apk.getAbsolutePath())
                .apply();
    }

    @Nullable public static UpdateRelease latestRelease(@NonNull Context c) {
        SharedPreferences p = sp(c);
        long code = p.getLong("latest_version_code", 0L);
        if (code <= 0) return null;
        String versionName = p.getString("latest_version_name", "");
        boolean semverOnly;
        if (p.contains("latest_semver_only")) {
            semverOnly = p.getBoolean("latest_semver_only", false);
        } else {
            // Prefs written before the flag existed: reconstructing with
            // semverOnly=false made the downloaded-APK validator compare
            // the real APK versionCode (e.g. 8) against the semver sort
            // code (1007000), so a downloaded public update was forever
            // "invalid" and Install looped back to re-downloading.
            semverOnly = UpdateRelease.parseSemver(versionName) != null
                    && code == UpdateRelease.semverCode(versionName);
        }
        return new UpdateRelease(
                code,
                versionName,
                p.getString("latest_package_name", ""),
                p.getString("latest_apk_url", ""),
                p.getString("latest_sha256", ""),
                p.getLong("latest_size_bytes", 0L),
                p.getString("latest_notes", ""),
                p.getBoolean("latest_mandatory", false),
                p.getString("latest_source_url", ""),
                semverOnly);
    }

    @Nullable public static File downloadedApk(@NonNull Context c) {
        String path = sp(c).getString("downloaded_path", "");
        if (path == null || path.isEmpty()) return null;
        File f = new File(path);
        return f.exists() && f.length() > 0 ? f : null;
    }

    public static void clearDownloaded(@NonNull Context c) {
        sp(c).edit().putString("downloaded_path", "").apply();
    }
}
