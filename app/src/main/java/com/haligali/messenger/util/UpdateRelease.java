package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * One downloadable build from an update manifest.
 *
 * <p>The manifest is intentionally flavor-specific inside one file: alice and
 * bob are different packages and must never be offered each other's APK.</p>
 */
public final class UpdateRelease {
    public final long versionCode;
    public final String versionName;
    public final String packageName;
    public final String apkUrl;
    public final String sha256;
    public final long sizeBytes;
    public final String notes;
    public final boolean mandatory;
    public final String sourceUrl;
    /** GitHub-release sourced: versionCode is a derived sort key only;
     *  freshness is decided by semver(versionName), integrity by APK
     *  signing certificate + (when published) asset digest. */
    public final boolean semverOnly;

    public UpdateRelease(long versionCode, String versionName, String packageName,
                         String apkUrl, String sha256, long sizeBytes,
                         String notes, boolean mandatory, String sourceUrl) {
        this(versionCode, versionName, packageName, apkUrl, sha256, sizeBytes,
                notes, mandatory, sourceUrl, false);
    }

    public UpdateRelease(long versionCode, String versionName, String packageName,
                         String apkUrl, String sha256, long sizeBytes,
                         String notes, boolean mandatory, String sourceUrl, boolean semverOnly) {
        this.versionCode = versionCode;
        this.versionName = versionName == null ? "" : versionName;
        this.packageName = packageName == null ? "" : packageName;
        this.apkUrl = apkUrl == null ? "" : apkUrl;
        this.sha256 = sha256 == null ? "" : sha256.toLowerCase(java.util.Locale.ROOT);
        this.sizeBytes = sizeBytes;
        this.notes = notes == null ? "" : notes;
        this.mandatory = mandatory;
        this.sourceUrl = sourceUrl == null ? "" : sourceUrl;
        this.semverOnly = semverOnly;
    }

    /** Parse "1.2.3" (optional leading v) into [major, minor, patch], else null. */
    public static int[] parseSemver(@Nullable String v) {
        if (v == null) return null;
        String t = v.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        String[] parts = t.split("\\.");
        if (parts.length != 3) return null;
        int[] out = new int[3];
        try {
            for (int i = 0; i < 3; i++) {
                out[i] = Integer.parseInt(parts[i]);
                if (out[i] < 0) return null;
            }
        } catch (Throwable e) {
            return null;
        }
        return out;
    }

    /** Sort-key versionCode derived from semver (ordering only). */
    public static long semverCode(@NonNull String v) {
        int[] p = parseSemver(v);
        if (p == null) return 0;
        return p[0] * 1000000L + p[1] * 1000L + p[2];
    }

    public static boolean isSemverNewer(@NonNull String candidate, @NonNull String current) {
        int[] a = parseSemver(candidate);
        int[] b = parseSemver(current);
        if (a == null || b == null) return false;
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) return a[i] > b[i];
        }
        return false;
    }

    public boolean isValidFor(@Nullable String expectedPackage) {
        if (versionCode <= 0 || packageName.isEmpty() || apkUrl.isEmpty()) return false;
        if (expectedPackage != null && !expectedPackage.equals(packageName)) return false;
        if (!apkUrl.startsWith("https://")) return false;
        if (sizeBytes <= 0 || sizeBytes > 150L * 1024L * 1024L) return false;
        if (semverOnly) {
            return parseSemver(versionName) != null
                    && (sha256.isEmpty() || sha256.matches("[0-9a-f]{64}"));
        }
        return sha256.matches("[0-9a-f]{64}");
    }

    /**
     * Newer releases for this package, highest version first. Equal versions keep
     * endpoint order (backup mirror first, GitHub second), so callers can try the
     * mirror APK and fall back to the same GitHub build if needed.
     */
    @NonNull public static List<UpdateRelease> newerCandidates(@NonNull List<UpdateRelease> releases,
                                                      @NonNull String packageName,
                                                      long currentVersionCode) {
        return newerCandidates(releases, packageName, currentVersionCode, "");
    }

    @NonNull public static List<UpdateRelease> newerCandidates(@Nullable List<UpdateRelease> releases,
                                                      @NonNull String packageName,
                                                      long currentVersionCode,
                                                      @NonNull String currentVersionName) {
        List<UpdateRelease> out = new ArrayList<>();
        if (releases != null) {
            for (UpdateRelease r : releases) {
                if (r == null || !r.isValidFor(packageName)) continue;
                boolean newer = r.semverOnly
                        ? isSemverNewer(r.versionName, currentVersionName)
                        : r.versionCode > currentVersionCode;
                if (newer) out.add(r);
            }
        }
        Collections.sort(out, new Comparator<UpdateRelease>() {
            @Override public int compare(UpdateRelease a, UpdateRelease b) {
                int byVersion = Long.compare(b.versionCode, a.versionCode);
                return byVersion != 0 ? byVersion : 0; // stable sort keeps source order
            }
        });
        return out;
    }

    public static UpdateRelease pickBest(List<UpdateRelease> releases,
                                         String packageName,
                                         long currentVersionCode) {
        List<UpdateRelease> newer = newerCandidates(releases, packageName, currentVersionCode);
        return newer.isEmpty() ? null : newer.get(0);
    }
}
