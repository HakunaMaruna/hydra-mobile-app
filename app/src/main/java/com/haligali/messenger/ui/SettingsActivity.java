package com.haligali.messenger.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import android.content.res.ColorStateList;

import androidx.core.content.ContextCompat;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.ThemePrefs;
import com.haligali.messenger.util.WallpaperStore;
import com.haligali.messenger.util.UpdateManager;
import com.haligali.messenger.util.UpdatePrefs;
import com.haligali.messenger.util.UpdateRelease;

public class SettingsActivity extends AppCompatActivity {

    private ImageView myPhoto;
    private TextView logsInfo;
    private TextView updateInfo;
    private View checkUpdatesRow;
    private View updateWifiRow;
    private SwitchCompat updateAutoDownloadSwitch;
    private SwitchCompat updateWifiOnlySwitch;
    private boolean updateChecking;
    private boolean installAfterPermission;
    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> { if (uri != null) onPhotoPicked(uri); });

    private final ActivityResultLauncher<String> saveLog =
            registerForActivityResult(new ActivityResultContracts.CreateDocument(), uri -> {
                if (uri == null) return;
                try (java.io.OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os == null) throw new IllegalStateException("stream");
                    os.write(DiagLog.readTail(500000).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    os.flush();
                    Toast.makeText(this, R.string.logs_saved, Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    Toast.makeText(this, getString(R.string.logs_save_failed, String.valueOf(t)), Toast.LENGTH_LONG).show();
                }
            });

    private final ActivityResultLauncher<Intent> installPermissionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                boolean install = installAfterPermission;
                installAfterPermission = false;
                if (!install || !UpdateManager.canRequestInstall(this)) return;
                UpdateRelease release = UpdatePrefs.latestRelease(this);
                java.io.File apk = UpdateManager.latestDownloadedApk(this);
                if (release != null && apk != null) {
                    UpdateManager.openInstaller(this, apk);
                }
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        XmppManager.get(this);

        myPhoto = findViewById(R.id.myPhoto);
        loadMyPhoto();

        SwitchCompat noir = findViewById(R.id.noirSwitch);
        styleSwitch(noir);
        noir.setChecked(ThemePrefs.isNoir(this));
        noir.setOnCheckedChangeListener((b, checked) -> { ThemePrefs.setNoir(this, checked); recreate(); });

        SwitchCompat autoplay = findViewById(R.id.autoplaySwitch);
        styleSwitch(autoplay);
        if (autoplay != null) {
            autoplay.setChecked(com.haligali.messenger.util.MediaPrefs.isAutoplay(this));
            autoplay.setOnCheckedChangeListener((b, checked) ->
                    com.haligali.messenger.util.MediaPrefs.setAutoplay(this, checked));
        }
        SwitchCompat sound = findViewById(R.id.soundSwitch);
        styleSwitch(sound);
        if (sound != null) {
            sound.setChecked(com.haligali.messenger.util.MediaPrefs.isSoundOn(this));
            sound.setOnCheckedChangeListener((b, checked) -> {
                com.haligali.messenger.util.MediaPrefs.setSoundOn(this, checked);
                com.haligali.messenger.util.VoicePlayer.get().setMuted(!checked);
            });
        }

        TextView fontScaleValue = findViewById(R.id.fontScaleValue);
        if (fontScaleValue != null) {
            final float[] scales = {0.9f, 1.0f, 1.15f, 1.3f};
            fontScaleValue.setText(Math.round(ThemePrefs.getFontScale(this) * 100) + "%");
            Runnable cycleFont = () -> {
                float cur = ThemePrefs.getFontScale(this);
                float next = scales[0];
                for (float sc : scales) { if (sc > cur + 0.001f) { next = sc; break; } }
                ThemePrefs.setFontScale(this, next);
                fontScaleValue.setText(Math.round(next * 100) + "%");
            };
            fontScaleValue.setOnClickListener(v -> cycleFont.run());
            View fontRow = findViewById(R.id.fontScaleRow);
            if (fontRow != null) fontRow.setOnClickListener(v -> cycleFont.run());
        }

        TextView appVersion = findViewById(R.id.appVersion);
        if (appVersion != null) {
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                appVersion.setText("Версия " + pi.versionName + " (сборка " + pi.versionCode + ")");
            } catch (Throwable ignored) {}
        }

        logsInfo = findViewById(R.id.logsInfo);
        findViewById(R.id.logsRow).setOnClickListener(v -> showLogsDialog());
        bindUpdates();
        handleUpdateIntent(getIntent());

        SwitchCompat folders = findViewById(R.id.foldersSwitch);
        styleSwitch(folders);
        folders.setChecked(com.haligali.messenger.util.ChatFolders.isEnabled(this));
        folders.setOnCheckedChangeListener((b, checked) -> {
            com.haligali.messenger.util.ChatFolders.setEnabled(this, checked);
            updateFoldersInfo();
        });
        findViewById(R.id.manageFoldersRow).setOnClickListener(v -> showFoldersManager());
        updateFoldersInfo();

        // Cache section
        updateCacheInfo();
        setupCacheChips();
        View clearMedia = findViewById(R.id.clearMediaCache);
        if (clearMedia != null) clearMedia.setOnClickListener(v -> {
            com.haligali.messenger.util.HgCache.clearMediaCache(this); updateCacheInfo();
            Toast.makeText(this, "Кэш медиа очищен", Toast.LENGTH_SHORT).show();
        });
        View clearLocal = findViewById(R.id.clearLocalCache);
        if (clearLocal != null) clearLocal.setOnClickListener(v -> {
            com.haligali.messenger.util.HgCache.clearLocalCache(this); updateCacheInfo();
            Toast.makeText(this, "Локальный кэш очищен", Toast.LENGTH_SHORT).show();
        });

        findViewById(R.id.pickPhoto).setOnClickListener(v -> pickImage.launch("image/*"));
        View wallpaperRow = findViewById(R.id.wallpaperRow);
        if (wallpaperRow != null) wallpaperRow.setOnClickListener(v ->
                startActivity(new Intent(this, WallpaperSettingsActivity.class)));

        findViewById(R.id.back).setOnClickListener(v -> BottomIsland.finishWithTransition(this));
        BottomIsland.attach(this, BottomIsland.TAB_SETTINGS);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleUpdateIntent(intent);
    }

    private void styleSwitch(SwitchCompat sw) {
        if (sw == null) return;
        int on = ContextCompat.getColor(this, R.color.hg_primary);
        int off = ContextCompat.getColor(this, R.color.hg_outline);
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setTrackTintList(new ColorStateList(states, new int[]{on, off}));
        int white = 0xFFFFFFFF;
        sw.setThumbTintList(new ColorStateList(states, new int[]{white, white}));
    }

    private void bindUpdates() {
        updateInfo = findViewById(R.id.updateInfo);
        checkUpdatesRow = findViewById(R.id.checkUpdatesRow);
        updateWifiRow = findViewById(R.id.updateWifiRow);
        SwitchCompat autoCheck = findViewById(R.id.updateAutoCheckSwitch);
        updateAutoDownloadSwitch = findViewById(R.id.updateAutoDownloadSwitch);
        updateWifiOnlySwitch = findViewById(R.id.updateWifiOnlySwitch);
        styleSwitch(autoCheck);
        styleSwitch(updateAutoDownloadSwitch);
        styleSwitch(updateWifiOnlySwitch);

        autoCheck.setChecked(UpdatePrefs.isAutoCheck(this));
        updateAutoDownloadSwitch.setChecked(UpdatePrefs.isAutoDownload(this));
        updateWifiOnlySwitch.setChecked(UpdatePrefs.isWifiOnly(this));
        syncWifiOnlyEnabled();

        checkUpdatesRow.setOnClickListener(v -> manualCheckUpdates(false));
        autoCheck.setOnCheckedChangeListener((b, checked) -> {
            UpdatePrefs.setAutoCheck(this, checked);
            if (checked) {
                UpdateManager.schedule(this);
                UpdateManager.enqueueOnce(this);
            } else {
                UpdateManager.cancelPeriodic(this);
                UpdateManager.clearNotification(this);
            }
            refreshUpdateInfo();
        });
        updateAutoDownloadSwitch.setOnCheckedChangeListener((b, checked) -> {
            UpdatePrefs.setAutoDownload(this, checked);
            syncWifiOnlyEnabled();
            if (checked && !autoCheck.isChecked()) {
                // Automatic downloading only makes sense with automatic checking.
                autoCheck.setChecked(true);
            }
            UpdateManager.schedule(this);
            if (checked && UpdatePrefs.isAutoCheck(this)) UpdateManager.enqueueOnce(this);
            refreshUpdateInfo();
        });
        updateWifiOnlySwitch.setOnCheckedChangeListener((b, checked) -> {
            UpdatePrefs.setWifiOnly(this, checked);
            if (UpdatePrefs.isAutoCheck(this) && UpdatePrefs.isAutoDownload(this)) {
                UpdateManager.enqueueOnce(this);
            }
        });

        refreshUpdateInfo();
    }

    private void syncWifiOnlyEnabled() {
        boolean enabled = updateAutoDownloadSwitch != null && updateAutoDownloadSwitch.isChecked();
        if (updateWifiRow != null) {
            updateWifiRow.setEnabled(enabled);
            updateWifiRow.setAlpha(enabled ? 1f : 0.45f);
        }
        if (updateWifiOnlySwitch != null) updateWifiOnlySwitch.setEnabled(enabled);
    }

    private void refreshUpdateInfo() {
        if (updateInfo == null) return;
        if (updateChecking) {
            updateInfo.setText(R.string.settings_update_checking);
            return;
        }
        String currentHint = getString(R.string.settings_check_updates_hint,
                UpdateManager.currentVersionName(this), UpdateManager.currentVersionCode(this));
        UpdateRelease latest = UpdatePrefs.latestRelease(this);
        long currentCode = UpdateManager.currentVersionCode(this);
        if (latest != null && latest.versionCode > currentCode) {
            java.io.File apk = UpdateManager.latestDownloadedApk(this);
            if (apk != null) {
                updateInfo.setText(getString(R.string.settings_update_downloaded,
                        latest.versionName, latest.versionCode));
            } else if (UpdatePrefs.STATE_FAILED.equals(UpdatePrefs.state(this))) {
                updateInfo.setText(R.string.settings_update_failed);
            } else {
                updateInfo.setText(getString(R.string.settings_update_available,
                        latest.versionName, latest.versionCode));
            }
            return;
        }
        if (UpdatePrefs.STATE_FAILED.equals(UpdatePrefs.state(this))) {
            updateInfo.setText(R.string.settings_update_failed);
        } else if (UpdatePrefs.STATE_UP_TO_DATE.equals(UpdatePrefs.state(this))) {
            updateInfo.setText(R.string.settings_update_up_to_date);
        } else {
            updateInfo.setText(currentHint);
        }
    }

    private void setUpdateCheckingUi(boolean checking) {
        updateChecking = checking;
        if (checkUpdatesRow != null) {
            checkUpdatesRow.setAlpha(checking ? 0.55f : 1f);
            checkUpdatesRow.setEnabled(!checking);
        }
        refreshUpdateInfo();
    }

    private void handleUpdateIntent(Intent intent) {
        if (intent == null || updateChecking) return;
        if (!intent.getBooleanExtra(UpdateManager.EXTRA_OPEN_UPDATES, false)) return;
        boolean install = intent.getBooleanExtra(UpdateManager.EXTRA_UPDATE_INSTALL, false);
        UpdateRelease latest = UpdatePrefs.latestRelease(this);
        long currentCode = UpdateManager.currentVersionCode(this);
        if (latest != null && latest.versionCode > currentCode) {
            java.io.File apk = UpdateManager.latestDownloadedApk(this);
            if (apk != null) {
                if (install) tryInstall(latest);
                else showUpdateDialog(latest, true);
                return;
            }
        }
        manualCheckUpdates(install);
    }

    private void manualCheckUpdates(boolean installAfterDownload) {
        if (updateChecking) return;
        setUpdateCheckingUi(true);
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            try {
                UpdateManager.CheckResult result = UpdateManager.check(appCtx, false);
                runOnUiThread(() -> {
                    setUpdateCheckingUi(false);
                    if (isFinishing() || isDestroyed()) return;
                    if (result.upToDate || result.release == null) {
                        Toast.makeText(this, R.string.settings_update_up_to_date, Toast.LENGTH_SHORT).show();
                    } else if (result.apk != null) {
                        if (installAfterDownload) tryInstall(result.release);
                        else showUpdateDialog(result.release, true);
                    } else if (installAfterDownload) {
                        downloadUpdate(result.release, true);
                    } else {
                        showUpdateDialog(result.release, false);
                    }
                });
            } catch (Throwable t) {
                DiagLog.w("UPDATE", "manual check failed: " + t);
                try {
                    runOnUiThread(() -> {
                        setUpdateCheckingUi(false);
                        refreshUpdateInfo();
                        if (!isFinishing() && !isDestroyed()) {
                            Toast.makeText(this, R.string.update_error_network, Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }, "hg-manual-update-check").start();
    }

    private void downloadUpdate(UpdateRelease release, boolean installAfterDownload) {
        if (release == null || updateChecking) return;
        setUpdateCheckingUi(true);
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            try {
                UpdateManager.CheckResult result = UpdateManager.downloadLatest(appCtx,
                        (downloaded, total) -> {
                            UpdateManager.showDownloadingNotification(appCtx, release, downloaded, total);
                            String progress = total > 0
                                    ? UpdateManager.formatSize(downloaded) + "/" + UpdateManager.formatSize(total)
                                    : UpdateManager.formatSize(downloaded);
                            try {
                                runOnUiThread(() -> {
                                    if (updateInfo != null) {
                                        updateInfo.setText(getString(
                                                R.string.update_downloading_status, progress));
                                    }
                                });
                            } catch (Throwable ignored) {}
                        });
                runOnUiThread(() -> {
                    setUpdateCheckingUi(false);
                    if (isFinishing() || isDestroyed()) return;
                    if (result.upToDate || result.release == null) {
                        Toast.makeText(this, R.string.settings_update_up_to_date, Toast.LENGTH_SHORT).show();
                    } else if (result.apk != null) {
                        UpdateManager.showAvailableNotification(this, result.release, result.apk);
                        if (installAfterDownload) tryInstall(result.release);
                        else showUpdateDialog(result.release, true);
                    } else {
                        refreshUpdateInfo();
                        Toast.makeText(this, R.string.update_error_network, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable t) {
                DiagLog.w("UPDATE", "manual download failed: " + t);
                try {
                    runOnUiThread(() -> {
                        setUpdateCheckingUi(false);
                        refreshUpdateInfo();
                        if (!isFinishing() && !isDestroyed()) {
                            Toast.makeText(this, R.string.update_error_network, Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (Throwable ignored) {}
            }
        }, "hg-manual-update-download").start();
    }

    private void showUpdateDialog(UpdateRelease release, boolean downloaded) {
        if (release == null || isFinishing() || isDestroyed()) return;
        StringBuilder message = new StringBuilder();
        message.append(getString(R.string.update_version_body,
                release.versionName, release.versionCode));
        if (release.sizeBytes > 0) {
            message.append("\n\n").append(UpdateManager.formatSize(release.sizeBytes));
        }
        if (release.notes != null && !release.notes.trim().isEmpty()) {
            message.append("\n\n").append(release.notes.trim());
        }
        AlertDialog dialog = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(getString(downloaded
                        ? R.string.update_dialog_ready_title
                        : R.string.update_dialog_title, release.versionCode))
                .setMessage(message.toString())
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(downloaded ? R.string.update_install : R.string.update_download,
                        (d, w) -> {
                            if (downloaded) tryInstall(release);
                            else downloadUpdate(release, false);
                        })
                .create();
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dialog);
    }

    private void tryInstall(UpdateRelease release) {
        if (release == null) return;
        java.io.File apk = UpdateManager.latestDownloadedApk(this);
        if (apk == null) {
            downloadUpdate(release, true);
            return;
        }
        if (!UpdateManager.canRequestInstall(this)) {
            installAfterPermission = true;
            Toast.makeText(this, R.string.update_permission_hint, Toast.LENGTH_LONG).show();
            try {
                installPermissionLauncher.launch(UpdateManager.buildInstallPermissionIntent(this));
            } catch (Throwable t) {
                installAfterPermission = false;
                DiagLog.w("UPDATE", "install permission screen failed: " + t);
            }
            return;
        }
        UpdateManager.clearNotification(this);
        if (!UpdateManager.openInstaller(this, apk)) {
            Toast.makeText(this, R.string.update_error_verify, Toast.LENGTH_LONG).show();
        }
    }

    private void setupCacheChips() {
        final int[] sizes = {5, 10, 20, 50};
        final int[] chipIds = {R.id.cacheChip5, R.id.cacheChip10, R.id.cacheChip20, R.id.cacheChip50};
        for (int i = 0; i < sizes.length; i++) {
            final int gb = sizes[i];
            View chip = findViewById(chipIds[i]);
            if (chip != null) chip.setOnClickListener(v -> {
                com.haligali.messenger.util.HgCache.setCacheSizeGb(this, gb);
                refreshCacheChips();
                updateCacheInfo();
            });
        }
        refreshCacheChips();
    }

    private void refreshCacheChips() {
        int cur = com.haligali.messenger.util.HgCache.getCacheSizeGb(this);
        int[] sizes = {5, 10, 20, 50};
        int[] chipIds = {R.id.cacheChip5, R.id.cacheChip10, R.id.cacheChip20, R.id.cacheChip50};
        for (int i = 0; i < sizes.length; i++) {
            TextView chip = findViewById(chipIds[i]);
            if (chip == null) continue;
            boolean sel = sizes[i] == cur;
            chip.setSelected(sel);
            chip.setTextColor(ContextCompat.getColor(this,
                    sel ? android.R.color.white : R.color.text_secondary));
        }
    }

    private void updateFoldersInfo() {
        TextView info = findViewById(R.id.foldersInfo);
        if (info == null) return;
        java.util.List<String> f = com.haligali.messenger.util.ChatFolders.folders(this);
        if (f.isEmpty()) info.setText("Все чаты" + (com.haligali.messenger.util.ChatFolders.isEnabled(this) ? " (по умолчанию)" : ""));
        else {
            StringBuilder sb = new StringBuilder("Все чаты");
            for (String s : f) sb.append(", ").append(s);
            info.setText(sb.toString());
        }
    }

    private void showFoldersManager() {
        java.util.ArrayList<String> items = new java.util.ArrayList<>();
        items.add(getString(R.string.folder_new));
        final java.util.List<String> existing = com.haligali.messenger.util.ChatFolders.folders(this);
        for (String f : existing) items.add("Удалить: " + f);
        String[] arr = items.toArray(new String[0]);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.folders_manage)
                .setItems(arr, (d, which) -> {
                    if (which == 0) {
                        promptNewFolder();
                    } else {
                        String name = existing.get(which - 1);
                        com.haligali.messenger.util.ChatFolders.removeFolder(this, name);
                        Toast.makeText(this, R.string.folder_deleted, Toast.LENGTH_SHORT).show();
                        updateFoldersInfo();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void promptNewFolder() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint(R.string.folder_name_hint);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.folder_new)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    com.haligali.messenger.util.ChatFolders.addFolder(this, name);
                    com.haligali.messenger.util.ChatFolders.setEnabled(this, true);
                    SwitchCompat sw = findViewById(R.id.foldersSwitch);
                    if (sw != null) sw.setChecked(true);
                    Toast.makeText(this, R.string.folder_created, Toast.LENGTH_SHORT).show();
                    updateFoldersInfo();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showLogsDialog() {
        String[] items = new String[]{getString(R.string.logs_menu_send), getString(R.string.logs_menu_save), getString(R.string.logs_menu_clear)};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.settings_logs)
                .setItems(items, (d, which) -> {
                    if (which == 0) shareLogs();
                    else if (which == 1) saveLog.launch("haligali-log.txt");
                    else confirmClearLogs();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void shareLogs() {
        String body = DiagLog.readTail(150000);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "HaliGali logs");
        send.putExtra(Intent.EXTRA_TEXT, body);
        startActivity(Intent.createChooser(send, getString(R.string.logs_menu_send)));
    }

    private void confirmClearLogs() {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.logs_clear_title)
                .setPositiveButton(R.string.clear, (d, w) -> {
                    DiagLog.clear();
                    updateLogsInfo();
                    Toast.makeText(this, R.string.logs_cleared, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void updateCacheInfo() {
        com.haligali.messenger.ui.CacheDonutView donut = findViewById(R.id.cacheDonut);
        TextView info = findViewById(R.id.cacheInfo);
        com.haligali.messenger.util.HgCache.Usage u = com.haligali.messenger.util.HgCache.usage(this);
        long cached = u.media + u.photos + u.other;
        // segments: total-free used vs free on device + cached splits; simpler HG palette
        long[] vals = new long[]{ u.photos, u.media, Math.max(0, u.other - u.media - u.photos), Math.max(0, u.used - cached), Math.max(0, u.total - u.used) };
        int[] cols = new int[]{0xFFFF7AB6, 0xFF6C8CFF, 0xFFFFB454, 0xFFB083FF, 0xFF4FD1C5};
        String center = fmtBytes(cached) + "\nкэш";
        if (donut != null) donut.setData(vals, cols, center, Math.max(1, u.total));
        if (info != null) {
            info.setText("Всего " + fmtBytes(u.total) + " • Занято " + fmtBytes(u.used)
                    + " • Кэш " + fmtBytes(cached) + "/" + com.haligali.messenger.util.HgCache.getCacheSizeGb(this) + " ГБ"
                    + " • hg_download " + fmtBytes(u.downloads));
        }
    }

    private static String fmtBytes(long b) {
        if (b >= 1024L*1024L*1024L) return String.format(java.util.Locale.US, "%.1f ГБ", b / (1024.0*1024*1024));
        if (b >= 1024L*1024L) return String.format(java.util.Locale.US, "%.1f МБ", b / (1024.0*1024));
        if (b >= 1024L) return String.format(java.util.Locale.US, "%.0f КБ", b / 1024.0);
        return b + " Б";
    }

    private void updateLogsInfo() {
        if (logsInfo == null) return;
        long kb = Math.max(1L, DiagLog.size() / 1024L);
        boolean online = XmppManager.get(this).isConnected();
        logsInfo.setText(getString(R.string.logs_info, String.valueOf(kb),
                getString(online ? R.string.logs_connected : R.string.logs_disconnected))
);
    }

    private void onPhotoPicked(Uri uri) {
        boolean ok = com.haligali.messenger.util.ProfilePhoto.save(this, uri);
        loadMyPhoto();
        if (ok) {
            try { XmppManager.get(this).publishAvatar(); } catch (Throwable ignored) {}
        }
        Toast.makeText(this, ok ? R.string.photo_saved : R.string.photo_failed, Toast.LENGTH_SHORT).show();
    }

    private void loadMyPhoto() {
        if (myPhoto == null) return;
        android.graphics.Bitmap bmp = com.haligali.messenger.util.ProfilePhoto.load(this);
        if (bmp != null) {
            myPhoto.setImageBitmap(bmp);
            myPhoto.setClipToOutline(true);
        } else {
            myPhoto.setImageResource(R.drawable.avatar_bg);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        updateCacheInfo();
        updateLogsInfo();
        TextView wi = findViewById(R.id.wallpaperInfo);
        if (wi != null) {
            int p = WallpaperStore.effectivePreset(this, null);
            if (p == WallpaperStore.CUSTOM) wi.setText("Своё фото");
            else {
                String[] labels = WallpaperStore.presetLabels();
                wi.setText(labels[Math.max(0, Math.min(p, labels.length - 1))]);
            }
        }
        BottomIsland.updateBadges(this);
        refreshUpdateInfo();
    }
}
