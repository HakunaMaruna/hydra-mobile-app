package com.haligali.messenger.util;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.io.File;
import java.io.IOException;

/**
 * Background update check. Downloads only when the user enabled automatic
 * downloads and the network satisfies the Wi-Fi-only preference; installation
 * is handed back to the user through a notification and Android's installer.
 */
public class UpdateCheckWorker extends Worker {
    public UpdateCheckWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull @Override
    public Result doWork() {
        Context app = getApplicationContext();
        if (!UpdatePrefs.isAutoCheck(app)) return Result.success();
        try {
            boolean autoDownload = UpdateManager.shouldAutoDownload(app);
            UpdateManager.CheckResult result;
            if (autoDownload) {
                try {
                    result = UpdateManager.downloadLatest(app,
                            (downloaded, total) -> UpdateManager.showDownloadingNotification(
                                    app, UpdatePrefs.latestRelease(app), downloaded, total));
                } catch (UpdateManager.SignatureMismatchException e) {
                    DiagLog.w("UPDATE", "background download signature mismatch: " + e);
                    return Result.failure();
                } catch (IOException e) {
                    // downloadLatest only throws after candidate URLs fail; if a
                    // release was already recorded by check(), notify about it.
                    UpdateRelease known = UpdatePrefs.latestRelease(app);
                    if (known != null && known.versionCode > UpdateManager.currentVersionCode(app)) {
                        UpdateManager.showAvailableNotification(app, known, null);
                        return Result.success();
                    }
                    DiagLog.w("UPDATE", "background download failed: " + e);
                    return Result.retry();
                }
            } else {
                result = UpdateManager.check(app, false);
            }

            if (result.upToDate || result.release == null) {
                UpdateManager.clearNotification(app);
                return Result.success();
            }
            File apk = result.apk;
            if (apk == null) apk = UpdateManager.latestDownloadedApk(app);
            if (result.error != null && apk == null) {
                UpdateManager.showAvailableNotification(app, result.release, null);
                return Result.retry();
            }
            UpdateManager.showAvailableNotification(app, result.release, apk);
            return Result.success();
        } catch (IOException e) {
            DiagLog.w("UPDATE", "background check failed: " + e);
            return Result.retry();
        } catch (Throwable t) {
            DiagLog.w("UPDATE", "background check failed: " + t);
            return Result.failure();
        }
    }
}
