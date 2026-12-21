package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.FileProvider;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import com.haligali.messenger.BuildConfig;
import com.haligali.messenger.R;
import com.haligali.messenger.ui.SettingsActivity;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Sideload update discovery/download/install hand-off.
 *
 * <p>Canonical builds are published by GitHub Actions. The backup server keeps
 * a short-lived mirror of the same {@code latest.json} and APKs. The app asks
 * both, chooses the highest valid {@code versionCode} for its own package, and
 * verifies the downloaded APK's SHA-256, package name, version and signing
 * certificate before Android's installer is opened.</p>
 *
 * <p>Ordinary Android apps cannot install silently: WorkManager can check and
 * download in the background, then the user confirms in the system installer.</p>
 */
public final class UpdateManager {
    private static final String TAG = "UPDATE";
    private static final String CHANNEL = "hg_updates";
    private static final int NOTIFICATION_ID = 390100;
    private static final String UNIQUE_PERIODIC = "hg-update-check-periodic";
    private static final String UNIQUE_ONCE = "hg-update-check-once";

    public static final String EXTRA_OPEN_UPDATES = "com.haligali.messenger.extra.OPEN_UPDATES";
    public static final String EXTRA_UPDATE_INSTALL = "com.haligali.messenger.extra.UPDATE_INSTALL";

    private static final String[] ENDPOINTS = {
            // Our own hosts first: the backup mirror carries the same manifest
            // the release bot announces; landing is synced alongside it.
            // GitHub stays as a fallback mirror.
            "https://backup.h2onetwork.pro/updates/latest.json",
            "https://hydrachat.online/updates/latest.json",
            // Public-release manifest on a rolling tag (hydra flavor only;
            // other flavors parse it as unusable and move on).
            "https://github.com/HakunaMaruna/hydra-mobile-app/releases/download/release-latest/latest.json",
            "https://github.com/HakunaMaruna/hydra-mobile-app/releases/download/apk-latest/latest.json"
    };

    private UpdateManager() {}

    public interface DownloadCallback {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    /** Downloaded APK is valid, but signed with a different key than the installed app. */
    public static final class SignatureMismatchException extends IOException {
        public SignatureMismatchException(String message) {
            super(message);
        }
    }

    public static final class CheckResult {
        public final boolean upToDate;
        public final UpdateRelease release;
        public final File apk;
        public final String error;

        CheckResult(boolean upToDate, UpdateRelease release, File apk, String error) {
            this.upToDate = upToDate;
            this.release = release;
            this.apk = apk;
            this.error = error;
        }
    }

    // ------------------------------------------------------------------ info

    public static long currentVersionCode(@NonNull Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Throwable ignored) {
            return BuildConfig.VERSION_CODE;
        }
    }

    @NonNull public static String currentVersionName(@NonNull Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName == null ? "" : pi.versionName;
        } catch (Throwable ignored) {
            return BuildConfig.VERSION_NAME;
        }
    }

    @NonNull public static String flavor() {
        return BuildConfig.TEST_USER == null ? "" : BuildConfig.TEST_USER;
    }

    public static boolean isMetered(@NonNull Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network network = cm.getActiveNetwork();
            if (network == null) return true;
            NetworkCapabilities caps = cm.getNetworkCapabilities(network);
            return caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean shouldAutoDownload(@NonNull Context ctx) {
        return UpdatePrefs.isAutoDownload(ctx)
                && (!UpdatePrefs.isWifiOnly(ctx) || !isMetered(ctx));
    }

    // ------------------------------------------------------------- scheduling

    public static void schedule(@NonNull Context ctx) {
        Context app = ctx.getApplicationContext();
        try {
            if (!UpdatePrefs.isAutoCheck(app)) {
                WorkManager.getInstance(app).cancelUniqueWork(UNIQUE_PERIODIC);
                return;
            }
            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                    UpdateCheckWorker.class, 12, TimeUnit.HOURS)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build();
            WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request);
        } catch (Throwable t) {
            DiagLog.w(TAG, "schedule failed: " + t);
        }
    }

    public static void cancelPeriodic(@NonNull Context ctx) {
        try {
            WorkManager.getInstance(ctx.getApplicationContext()).cancelUniqueWork(UNIQUE_PERIODIC);
        } catch (Throwable t) {
            DiagLog.w(TAG, "cancel unique work failed: " + t);
        }
    }

    public static void enqueueOnce(@NonNull Context ctx) {
        try {
            Constraints constraints = new Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build();
            OneTimeWorkRequest request = new OneTimeWorkRequest.Builder(UpdateCheckWorker.class)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                    .build();
            WorkManager.getInstance(ctx.getApplicationContext())
                    .enqueueUniqueWork(UNIQUE_ONCE, ExistingWorkPolicy.REPLACE, request);
        } catch (Throwable t) {
            DiagLog.w(TAG, "enqueue once failed: " + t);
        }
    }

    // ---------------------------------------------------------------- fetching

    /** Fetch and parse every configured manifest; unreachable sources are logged and skipped. */
    @NonNull public static List<UpdateRelease> fetchCandidates(@NonNull Context ctx) {
        List<UpdateRelease> out = new ArrayList<>();
        for (String endpoint : ENDPOINTS) {
            try {
                String text = fetchText(endpoint, 256 * 1024);
                Result<UpdateRelease> parsed = parseReleaseResult(text, ctx.getPackageName(), endpoint);
                UpdateRelease release = parsed.getData();
                if (release != null) {
                    out.add(release);
                    DiagLog.i(TAG, "source=" + endpoint + " version=" + release.versionCode
                            + " package=" + release.packageName);
                } else {
                    AppException err = parsed.getError();
                    DiagLog.w(TAG, "source=" + endpoint + " no usable release for this package"
                            + (err == null ? "" : " code=" + err.getCode() + " reason=" + err.getMessage()));
                }
            } catch (Throwable t) {
                DiagLog.w(TAG, "source failed endpoint=" + endpoint + " error=" + t);
            }
        }
        // Public release flavor has no build manifest: its source of truth is
        // the latest GitHub release (same source the news bot announces).
        if ("hydra".equals(flavor())) {
            try {
                UpdateRelease rel = fetchGithubRelease(ctx.getPackageName());
                if (rel == null) rel = fetchGithubReleaseByRedirect(ctx.getPackageName());
                if (rel != null) {
                    out.add(rel);
                    DiagLog.i(TAG, "source=github-releases version=" + rel.versionName
                            + " package=" + rel.packageName);
                }
            } catch (Throwable t) {
                DiagLog.w(TAG, "github release source failed error=" + t);
            }
        }
        return out;
    }

    /** Latest public GitHub release as an update candidate (semver-compared). */
    private static UpdateRelease fetchGithubRelease(String expectedPackage) {
        try {
            String api = "https://api.github.com/repos/HakunaMaruna/hydra-mobile-app/releases/latest";
            String text = fetchText(api, 512 * 1024);
            JSONObject root = new JSONObject(text);
            String tag = root.optString("tag_name", "");
            String versionName = tag.startsWith("v") ? tag.substring(1) : tag;
            if (UpdateRelease.parseSemver(versionName) == null) return null;
            JSONArray assets = root.optJSONArray("assets");
            if (assets == null) return null;
            String apkUrl = "";
            String sha = "";
            long size = 0;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String nm = a.optString("name", "");
                if (nm.startsWith("hydra-") && nm.endsWith(".apk")) {
                    apkUrl = a.optString("browser_download_url", "");
                    size = a.optLong("size", 0);
                    String digest = a.optString("digest", "");
                    if (digest.startsWith("sha256:")) sha = digest.substring("sha256:".length());
                    break;
                }
            }
            if (apkUrl.isEmpty()) return null;
            String notes = cleanReleaseNotes(root.optString("body", ""));
            return new UpdateRelease(UpdateRelease.semverCode(versionName), versionName,
                    expectedPackage, apkUrl, sha, size, notes, false, api, true);
        } catch (Throwable t) {
            DiagLog.w(TAG, "github release fetch failed: " + t);
            return null;
        }
    }

    /**
     * Fallback when api.github.com is unreachable or rate-limited (403):
     * the web /releases/latest URL 302s to the newest tag; the asset name
     * is deterministic (hydra-&lt;version&gt;.apk), and its size comes from a
     * HEAD that follows the redirect. Integrity then rests on the signing
     * certificate check (semverOnly allows an empty digest).
     */
    private static UpdateRelease fetchGithubReleaseByRedirect(String expectedPackage) {
        HttpURLConnection conn = null;
        try {
            String latest = "https://github.com/HakunaMaruna/hydra-mobile-app/releases/latest";
            conn = (HttpURLConnection) new URL(latest).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "Hydra-Updates");
            int code = conn.getResponseCode();
            String loc = conn.getHeaderField("Location");
            conn.disconnect();
            conn = null;
            if (code < 300 || code >= 400 || loc == null || !loc.contains("/releases/tag/")) return null;
            String tag = loc.substring(loc.lastIndexOf('/') + 1);
            String versionName = tag.startsWith("v") ? tag.substring(1) : tag;
            if (UpdateRelease.parseSemver(versionName) == null) return null;
            String apkUrl = "https://github.com/HakunaMaruna/hydra-mobile-app/releases/download/"
                    + tag + "/hydra-" + versionName + ".apk";
            long size = 0;
            conn = (HttpURLConnection) new URL(apkUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", "Hydra-Updates");
            int acode = conn.getResponseCode();
            if (acode >= 200 && acode < 300) size = conn.getContentLengthLong();
            conn.disconnect();
            conn = null;
            if (size <= 0) return null;
            return new UpdateRelease(UpdateRelease.semverCode(versionName), versionName,
                    expectedPackage, apkUrl, "", size, "", false, latest, true);
        } catch (Throwable t) {
            DiagLog.w(TAG, "github redirect-release fetch failed: " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String cleanReleaseNotes(String body) {
        if (body == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : body.split("\\n")) {
            String t = line.trim().replaceFirst("^#+\\s*", "").replaceFirst("^[-*>]\\s*", "");
            t = t.replaceAll("\\[([^\\]]+)\\]\\([^)]*\\)", "$1");
            t = t.replace("`", "").replace("**", "").trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(t);
            }
            if (sb.length() > 600) break;
        }
        return sb.length() > 600 ? sb.substring(0, 600) : sb.toString();
    }

    /**
     * Result-typed manifest parser (remediation 2.3.1): callers get a
     * categorized {@link AppException} instead of a bare null.
     */
    @Nullable public static Result<UpdateRelease> parseReleaseResult(@Nullable String text, @NonNull String expectedPackage,
                                                           @NonNull String sourceUrl) {
        if (text == null || text.trim().isEmpty()) {
            return Result.failure(new AppException(AppException.Code.PARSE, "empty manifest"));
        }
        try {
            JSONObject root = new JSONObject(ApiJson.parseObjectStrict(text, "update manifest").toString());
            if (root.optInt("schema", 1) != 1) {
                return Result.failure(new AppException(AppException.Code.PARSE, "unsupported schema"));
            }
            long versionCode = root.optLong("versionCode", 0L);
            String versionName = root.optString("versionName", "");
            boolean mandatory = root.optBoolean("mandatory", false);
            String notes = root.optString("notes", "");

            JSONObject flavors = root.optJSONObject("flavors");
            JSONObject one = flavors == null ? null : flavors.optJSONObject(flavor());
            if (one == null) {
                // Tolerate a flavor-specific manifest generated for a single build.
                one = root;
            }
            if (versionCode <= 0) versionCode = one.optLong("versionCode", 0L);
            if (versionName.isEmpty()) versionName = one.optString("versionName", "");
            // Flavor entries may carry their own version (release/beta lines
            // do not share the dev build counter).
            long flavorCode = one.optLong("versionCode", 0L);
            if (flavorCode > 0) versionCode = flavorCode;
            String flavorName = one.optString("versionName", "");
            if (!flavorName.isEmpty()) versionName = flavorName;
            String pkg = one.optString("packageName", expectedPackage);
            String url = one.optString("apkUrl", "");
            if (url.isEmpty()) url = one.optString("url", "");
            String sha = one.optString("sha256", "");
            long size = one.optLong("sizeBytes", 0L);
            if (size <= 0) size = one.optLong("size", 0L);
            UpdateRelease release = new UpdateRelease(versionCode, versionName, pkg, url, sha,
                    size, notes, mandatory, sourceUrl);
            if (!release.isValidFor(expectedPackage)) {
                return Result.failure(new AppException(AppException.Code.PARSE, "invalid release manifest"));
            }
            return Result.success(release);
        } catch (AppException e) {
            DiagLog.w(TAG, "parse failed source=" + sourceUrl + " error=" + e);
            return Result.failure(e);
        } catch (Throwable t) {
            DiagLog.w(TAG, "parse failed source=" + sourceUrl + " error=" + t);
            return Result.failure(new AppException(AppException.Code.PARSE, "parse failed", t));
        }
    }

    @NonNull public static UpdateRelease parseRelease(@NonNull String text, @NonNull String expectedPackage, @NonNull String sourceUrl) {
        return parseReleaseResult(text, expectedPackage, sourceUrl).getData();
    }

    /**
     * Check both sources. When {@code downloadIfAvailable} is false this only
     * records the newest release; the UI can ask before spending traffic.
     */
    @NonNull public static CheckResult check(@NonNull Context ctx, boolean downloadIfAvailable) throws IOException {
        Context app = ctx.getApplicationContext();
        List<UpdateRelease> candidates = fetchCandidates(app);
        if (candidates.isEmpty()) {
            UpdatePrefs.saveChecked(app, UpdatePrefs.STATE_FAILED);
            throw new IOException("No update source returned a usable manifest");
        }
        long current = currentVersionCode(app);
        List<UpdateRelease> newer = UpdateRelease.newerCandidates(candidates, app.getPackageName(), current, currentVersionName(app));
        if (newer.isEmpty()) {
            UpdatePrefs.saveChecked(app, UpdatePrefs.STATE_UP_TO_DATE);
            clearNotification(app);
            return new CheckResult(true, null, null, null);
        }

        UpdateRelease best = newer.get(0);
        File existing = downloadedFileFor(app, best);
        if (isValidDownloadedApk(app, existing, best)) {
            UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_DOWNLOADED, existing);
            return new CheckResult(false, best, existing, null);
        }

        UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_AVAILABLE, null);
        if (!downloadIfAvailable) {
            return new CheckResult(false, best, null, null);
        }
        try {
            File apk = downloadFirst(app, newer, null);
            UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_DOWNLOADED, apk);
            return new CheckResult(false, best, apk, null);
        } catch (IOException e) {
            UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_AVAILABLE, null);
            return new CheckResult(false, best, null, e.getMessage());
        }
    }

    /** Download the highest newer release, trying same-version mirror/GitHub URLs in order. */
    @NonNull public static CheckResult downloadLatest(@NonNull Context ctx, @NonNull DownloadCallback callback) throws IOException {
        Context app = ctx.getApplicationContext();
        List<UpdateRelease> candidates = fetchCandidates(app);
        if (candidates.isEmpty()) {
            UpdatePrefs.saveChecked(app, UpdatePrefs.STATE_FAILED);
            throw new IOException("No update source returned a usable manifest");
        }
        long current = currentVersionCode(app);
        List<UpdateRelease> newer = UpdateRelease.newerCandidates(candidates, app.getPackageName(), current, currentVersionName(app));
        if (newer.isEmpty()) {
            UpdatePrefs.saveChecked(app, UpdatePrefs.STATE_UP_TO_DATE);
            clearNotification(app);
            return new CheckResult(true, null, null, null);
        }
        UpdateRelease best = newer.get(0);
        File existing = downloadedFileFor(app, best);
        if (isValidDownloadedApk(app, existing, best)) {
            UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_DOWNLOADED, existing);
            return new CheckResult(false, best, existing, null);
        }
        // Record the release before downloading so progress notifications and
        // the Settings screen can show exactly which build is in flight.
        UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_AVAILABLE, null);
        File apk = downloadFirst(app, newer, callback);
        UpdatePrefs.saveRelease(app, best, UpdatePrefs.STATE_DOWNLOADED, apk);
        return new CheckResult(false, best, apk, null);
    }

    private static File downloadFirst(Context ctx, List<UpdateRelease> newer,
                                      DownloadCallback callback) throws IOException {
        long wanted = newer.get(0).versionCode;
        IOException last = null;
        for (UpdateRelease candidate : newer) {
            if (candidate.versionCode != wanted) break;
            try {
                File apk = download(ctx, candidate, callback);
                if (apk != null) return apk;
            } catch (IOException e) {
                last = e;
                DiagLog.w(TAG, "download failed version=" + candidate.versionCode
                        + " source=" + candidate.sourceUrl + " error=" + e);
            }
        }
        throw last != null ? last : new IOException("Download failed");
    }

    // ---------------------------------------------------------------- download

    @NonNull public static File updateDir(@NonNull Context ctx) {
        File dir = new File(ctx.getApplicationContext().getCacheDir(), "updates");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    @Nullable public static File downloadedFileFor(@NonNull Context ctx, @Nullable UpdateRelease release) {
        if (release == null) return null;
        String suffix = flavor();
        if (suffix == null || suffix.isEmpty()) {
            String pkg = release.packageName;
            int dot = pkg.lastIndexOf('.');
            suffix = dot >= 0 ? pkg.substring(dot + 1) : "app";
        }
        return new File(updateDir(ctx), "update-" + release.versionCode + "-" + suffix + ".apk");
    }

    @Nullable public static File latestDownloadedApk(@NonNull Context ctx) {
        Context app = ctx.getApplicationContext();
        UpdateRelease release = UpdatePrefs.latestRelease(app);
        if (release == null) return null;
        File saved = UpdatePrefs.downloadedApk(app);
        if (saved != null && isValidDownloadedApk(app, saved, release)) return saved;
        File expected = downloadedFileFor(app, release);
        if (isValidDownloadedApk(app, expected, release)) return expected;
        UpdatePrefs.clearDownloaded(app);
        return null;
    }

    @NonNull public static File download(@NonNull Context ctx, @Nullable UpdateRelease release, @Nullable DownloadCallback callback)
            throws IOException {
        Context app = ctx.getApplicationContext();
        if (release == null || !release.isValidFor(app.getPackageName())) {
            throw new IOException("Invalid release");
        }
        File target = downloadedFileFor(app, release);
        if (isValidDownloadedApk(app, target, release)) return target;

        File dir = updateDir(app);
        File part = new File(dir, target.getName() + ".part");
        if (part.exists()) part.delete();

        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(release.apkUrl).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setRequestProperty("User-Agent", "Hydra/" + currentVersionName(app));
            conn.setRequestProperty("Accept", "application/vnd.android.package-archive");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("APK HTTP " + code + " from " + release.apkUrl);
            }
            MessageDigest digest = sha256Digest();
            long downloaded = 0;
            long total = conn.getContentLengthLong() > 0 ? conn.getContentLengthLong() : release.sizeBytes;
            long lastCallbackAt = 0;
            try (InputStream in = conn.getInputStream();
                 FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) != -1) {
                    out.write(buffer, 0, n);
                    digest.update(buffer, 0, n);
                    downloaded += n;
                    if (downloaded > 150L * 1024L * 1024L) {
                        throw new IOException("APK larger than expected");
                    }
                    long now = System.currentTimeMillis();
                    if (callback != null && now - lastCallbackAt >= 250) {
                        lastCallbackAt = now;
                        callback.onProgress(downloaded, total);
                    }
                }
                out.flush();
            }
            if (callback != null) callback.onProgress(downloaded, total);

            String actualSha = hex(digest.digest());
            if (!release.sha256.isEmpty() && !actualSha.equals(release.sha256)) {
                part.delete();
                throw new IOException("APK SHA-256 mismatch");
            }
            if (release.sizeBytes > 0 && part.length() != release.sizeBytes) {
                // The hash above already passed, so a size field can only be stale
                // metadata; keep the file only if Android package validation passes.
                DiagLog.w(TAG, "size mismatch manifest=" + release.sizeBytes
                        + " actual=" + part.length() + " (hash matched)");
            }
            if (!isValidDownloadedApk(app, part, release, actualSha)) {
                boolean signerMismatch = hasDifferentSigner(app, part);
                part.delete();
                if (signerMismatch) {
                    throw new SignatureMismatchException(
                            "APK signing certificate differs from installed app");
                }
                throw new IOException("APK package or signature validation failed");
            }
            if (target.exists()) target.delete();
            if (!part.renameTo(target)) {
                throw new IOException("Could not finalize downloaded APK");
            }
            deleteOtherUpdateFiles(dir, target);
            DiagLog.i(TAG, "downloaded version=" + release.versionCode + " bytes=" + target.length());
            return target;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static boolean isValidDownloadedApk(@NonNull Context ctx, @Nullable File apk, @Nullable UpdateRelease release) {
        if (apk == null || release == null || !apk.exists() || apk.length() <= 0) return false;
        try {
            return isValidDownloadedApk(ctx, apk, release, sha256File(apk));
        } catch (Throwable t) {
            DiagLog.w(TAG, "APK hash computation failed: " + t);
            return false;
        }
    }

    private static boolean isValidDownloadedApk(Context ctx, File apk, UpdateRelease release,
                                                String actualSha) {
        try {
            if (apk == null || !apk.exists() || apk.length() <= 0) return false;
            if (release == null || !release.isValidFor(ctx.getPackageName())) return false;
            if (!release.semverOnly) {
                if (actualSha == null || !actualSha.equalsIgnoreCase(release.sha256)) return false;
            } else if (release.sha256 != null && !release.sha256.isEmpty()
                    && (actualSha == null || !actualSha.equalsIgnoreCase(release.sha256))) {
                return false;
            }

            PackageManager pm = ctx.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (candidate == null) return false;
            long candidateCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? candidate.getLongVersionCode() : candidate.versionCode;
            if (!ctx.getPackageName().equals(candidate.packageName)) return false;
            if (release.semverOnly) {
                if (candidate.versionName == null
                        || !candidate.versionName.trim().equals(release.versionName.trim())) return false;
            } else if (candidateCode != release.versionCode) {
                return false;
            }

            PackageInfo current = pm.getPackageInfo(ctx.getPackageName(), flags);
            Set<String> currentSigs = signatureDigests(current);
            Set<String> candidateSigs = signatureDigests(candidate);
            return !currentSigs.isEmpty() && currentSigs.equals(candidateSigs);
        } catch (Throwable t) {
            DiagLog.w(TAG, "APK validation failed: " + t);
            return false;
        }
    }

    /**
     * True when the APK belongs to this package but was signed by a key other
     * than the installed app. Android's installer cannot apply such an APK;
     * the caller uses this to show reinstall instructions instead of a generic
     * verification error.
     */
    private static boolean hasDifferentSigner(Context ctx, File apk) {
        try {
            PackageManager pm = ctx.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo candidate = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (candidate == null || !ctx.getPackageName().equals(candidate.packageName)) {
                return false;
            }
            PackageInfo current = pm.getPackageInfo(ctx.getPackageName(), flags);
            Set<String> currentSigs = signatureDigests(current);
            Set<String> candidateSigs = signatureDigests(candidate);
            return !currentSigs.isEmpty() && !candidateSigs.isEmpty()
                    && !currentSigs.equals(candidateSigs);
        } catch (Throwable t) {
            DiagLog.w(TAG, "APK signer comparison failed: " + t);
            return false;
        }
    }

    private static Set<String> signatureDigests(PackageInfo info) throws Exception {
        Set<String> out = new HashSet<>();
        Signature[] sigs = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            sigs = info.signingInfo.getApkContentsSigners();
            if (sigs == null || sigs.length == 0) {
                sigs = info.signingInfo.getSigningCertificateHistory();
            }
        } else {
            sigs = info.signatures;
        }
        if (sigs != null) {
            for (Signature s : sigs) {
                if (s != null) out.add(hex(sha256Digest().digest(s.toByteArray())));
            }
        }
        return out;
    }

    private static void deleteOtherUpdateFiles(File dir, File keep) {
        if (dir == null) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f != null && !f.equals(keep) && f.getName().startsWith("update-")) {
                try { f.delete(); } catch (Throwable t) {
                    DiagLog.w(TAG, "delete update file failed: " + t);
                }
            }
        }
    }

    // ----------------------------------------------------------------- install

    public static boolean canRequestInstall(@NonNull Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true;
        try {
            return ctx.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @NonNull public static Intent buildInstallPermissionIntent(@NonNull Context ctx) {
        Intent intent = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES);
        intent.setData(Uri.parse("package:" + ctx.getPackageName()));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    public static boolean openInstaller(@NonNull Context ctx, @Nullable File apk) {
        if (apk == null || !apk.exists()) return false;
        try {
            Context app = ctx.getApplicationContext();
            Uri uri = FileProvider.getUriForFile(app, app.getPackageName() + ".fileprovider", apk);
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setDataAndType(uri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            app.startActivity(intent);
            return true;
        } catch (Throwable t) {
            DiagLog.w(TAG, "installer open failed: " + t);
            return false;
        }
    }

    // ------------------------------------------------------------- notifications

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    ctx.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription(ctx.getString(R.string.update_channel_desc));
            ch.setShowBadge(true);
            nm.createNotificationChannel(ch);
        } catch (Throwable t) {
            DiagLog.w(TAG, "channel init failed: " + t);
        }
    }

    private static PendingIntent settingsPendingIntent(Context ctx, boolean install, int requestCode) {
        Context app = ctx.getApplicationContext();
        Intent intent = new Intent(app, SettingsActivity.class);
        intent.putExtra(EXTRA_OPEN_UPDATES, true);
        intent.putExtra(EXTRA_UPDATE_INSTALL, install);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getActivity(app, requestCode, intent, flags);
    }

    public static void showAvailableNotification(@NonNull Context ctx, @Nullable UpdateRelease release, @Nullable File apk) {
        if (release == null || !Notifier.canNotify(ctx)) return;
        Context app = ctx.getApplicationContext();
        ensureChannel(app);
        boolean downloaded = apk != null && isValidDownloadedApk(app, apk, release);
        String body = downloaded
                ? app.getString(R.string.update_downloaded_body, release.versionCode)
                : app.getString(R.string.update_available_body, release.versionCode);
        if (release.notes != null && !release.notes.trim().isEmpty()) {
            body += "\n\n" + release.notes.trim();
        }
        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setColor(ctx.getResources().getColor(R.color.hg_primary, theme(ctx)))
                .setContentTitle(app.getString(downloaded
                        ? R.string.update_ready_title : R.string.update_title))
                .setContentText(app.getString(downloaded
                        ? R.string.update_downloaded_body : R.string.update_available_body,
                        release.versionCode))
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setContentIntent(settingsPendingIntent(app, downloaded, NOTIFICATION_ID))
                .addAction(new NotificationCompat.Action(
                        0,
                        app.getString(downloaded ? R.string.update_install : R.string.update_now),
                        settingsPendingIntent(app, downloaded, NOTIFICATION_ID + 1)));
        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, builder.build());
        } catch (Throwable t) {
            DiagLog.w(TAG, "notification failed: " + t);
        }
    }

    public static void showDownloadingNotification(@NonNull Context ctx, @Nullable UpdateRelease release,
                                                   long downloaded, long total) {
        if (release == null || !Notifier.canNotify(ctx)) return;
        Context app = ctx.getApplicationContext();
        ensureChannel(app);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(app, CHANNEL)
                .setSmallIcon(R.drawable.ic_download)
                .setColor(ctx.getResources().getColor(R.color.hg_primary, theme(ctx)))
                .setContentTitle(app.getString(R.string.update_downloading))
                .setContentText(app.getString(R.string.update_version_body,
                        release.versionName, release.versionCode))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(settingsPendingIntent(app, false, NOTIFICATION_ID));
        if (total > 0 && downloaded >= 0) {
            int percent = (int) Math.min(100, Math.max(0, downloaded * 100L / total));
            builder.setProgress(100, percent, false);
        } else {
            builder.setProgress(0, 0, true);
        }
        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, builder.build());
        } catch (Throwable t) {
            DiagLog.w(TAG, "notify failed: " + t);
        }
    }

    public static void clearNotification(@NonNull Context ctx) {
        try {
            NotificationManagerCompat.from(ctx.getApplicationContext()).cancel(NOTIFICATION_ID);
        } catch (Throwable t) {
            DiagLog.w(TAG, "cancel notification failed: " + t);
        }
    }

    private static android.content.res.Resources.Theme theme(Context ctx) {
        return ctx.getTheme();
    }

    // -------------------------------------------------------------------- HTTP

    private static String fetchText(String url, int maxBytes) throws IOException {
        if (url == null || !url.startsWith("https://")) {
            throw new IOException("update source must use https: " + url);
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("User-Agent", "Hydra-Updates");
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code + " from " + url);
            try (InputStream in = conn.getInputStream()) {
                return new String(readAll(in, maxBytes), java.nio.charset.StandardCharsets.UTF_8);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in, int maxBytes) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (out.size() + n > maxBytes) throw new IOException("Response too large");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    // ------------------------------------------------------------------ hashes

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Throwable t) {
            throw new IllegalStateException("SHA-256 unavailable", t);
        }
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest digest = sha256Digest();
        try (InputStream in = new java.io.FileInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int n;
            while ((n = in.read(buffer)) != -1) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    @NonNull public static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ROOT, "%.0f KB", bytes / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
