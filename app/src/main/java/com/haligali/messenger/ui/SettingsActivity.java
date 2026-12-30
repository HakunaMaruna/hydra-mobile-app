package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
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
import com.haligali.messenger.util.AccountSecurityApi;
import com.haligali.messenger.util.QrUtil;
import com.haligali.messenger.util.FontPrefs;
import com.haligali.messenger.util.ThemePrefs;
import com.haligali.messenger.util.WallpaperStore;
import com.haligali.messenger.util.UpdateManager;
import com.haligali.messenger.util.UpdatePrefs;
import com.haligali.messenger.util.UpdateRelease;
import com.haligali.messenger.util.Str;

public class SettingsActivity extends BaseActivity {

    public static final String EXTRA_CATEGORY = "category";

    private TextView logsInfo;
    private TextView updateInfo;
    private View checkUpdatesRow;
    private View updateWifiRow;
    private SwitchCompat updateAutoDownloadSwitch;
    private SwitchCompat updateWifiOnlySwitch;
    private boolean updateChecking;
    private boolean installAfterPermission;

    // Account security section state (password / recovery email / 2FA).
    private TextView securityEmailState;
    private TextView securityTotpState;
    private TextView securityBackupState;
    private TextView securityStatusNote;
    private View securityBackupRow;
    private View securityEmailRow;
    private View securityTotpRow;
    private String securityEmail = "";
    private boolean securityEmailVerified;
    private boolean securityTotpEnabled;
    private boolean securityStatusLoading;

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
        String category = getIntent() == null ? null : getIntent().getStringExtra(EXTRA_CATEGORY);
        boolean home = (category == null || category.isEmpty());
        if (home) {
            setContentView(R.layout.activity_settings);
        } else {
            setContentView(R.layout.activity_settings_detail);
        }

        XmppManager.get(this);

        if (home) {
            TextView title = findViewById(R.id.settingsHeaderTitle);
            if (title != null) title.setText(R.string.tab_settings);
            View back = findViewById(R.id.back);
            if (back != null) back.setOnClickListener(v -> BottomIsland.finishWithTransition(this));
            buildSettingsHomeList(category);
            BottomIsland.attach(this, BottomIsland.TAB_SETTINGS);
            BottomIsland.applyBottomMarginClearance(this, R.id.settingsScroll);
            return;
        }

        // Detail mode: set header title to selected category.
        TextView dtitle = findViewById(R.id.settingsHeaderTitle);
        if (dtitle != null) dtitle.setText(categoryTitleRes(category));

        // Hide all sections except the selected one.
        String[] allSections = {"sectionAccount","sectionChat","sectionPrivacy","sectionNotifications","sectionData","sectionFolders","sectionDevices","sectionLanguage","sectionUpdates","sectionDiagnostics","sectionSupport","sectionAbout"};
        for (String sid : allSections) {
            int rid = getResources().getIdentifier(sid, "id", getPackageName());
            View v = rid != 0 ? findViewById(rid) : null;
            if (v != null) v.setVisibility(sid.equals(sectionIdFor(category)) ? View.VISIBLE : View.GONE);
        }

        // Profile photo/privacy moved to the own-profile gear screen.
        View myProfileRow = findViewById(R.id.myProfileRow);
        if (myProfileRow != null) myProfileRow.setOnClickListener(v -> {
            String ownJid = XmppManager.get(this).ownBareJid();
            Intent i = new Intent(this, ProfileActivity.class);
            i.putExtra(ProfileActivity.EXTRA_JID, ownJid);
            i.putExtra(ProfileActivity.EXTRA_TITLE, XmppManager.displayName(ownJid));
            startActivity(i);
        });

        bindThemeModeRow();
        bindFontFamilyRow();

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
                // Font scale is app-wide now: update the resources and recreate so the
                // whole screen (chats/settings/headers) reflects the new size at once.
                ThemePrefs.applyFontScale(this);
                recreate();
            };
            fontScaleValue.setOnClickListener(v -> cycleFont.run());
            View fontRow = findViewById(R.id.fontScaleRow);
            if (fontRow != null) fontRow.setOnClickListener(v -> cycleFont.run());
        }

        TextView appVersion = findViewById(R.id.appVersion);
        if (appVersion != null) {
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                appVersion.setText(Str.get(R.string.settings_version, pi.versionName, pi.versionCode));
            } catch (Throwable ignored) {}
        }

        logsInfo = findViewById(R.id.logsInfo);
        findViewById(R.id.logsRow).setOnClickListener(v -> showLogsDialog());
        View donateRow = findViewById(R.id.donateRow);
        if (donateRow != null) donateRow.setOnClickListener(v -> DonateDialog.show(this));
        bindUpdates();
        handleUpdateIntent(getIntent());

        // Cache section
        updateCacheInfo();
        setupCacheChips();
        View clearMedia = findViewById(R.id.clearMediaCache);
        if (clearMedia != null) clearMedia.setOnClickListener(v -> {
            com.haligali.messenger.util.HgCache.clearMediaCache(this); updateCacheInfo();
            Toast.makeText(this, Str.get(R.string.settings_media_cache_cleared), Toast.LENGTH_SHORT).show();
        });
        View clearLocal = findViewById(R.id.clearLocalCache);
        if (clearLocal != null) clearLocal.setOnClickListener(v -> {
            com.haligali.messenger.util.HgCache.clearLocalCache(this); updateCacheInfo();
            Toast.makeText(this, Str.get(R.string.settings_local_cache_cleared), Toast.LENGTH_SHORT).show();
        });

        View wallpaperRow = findViewById(R.id.wallpaperRow);
        if (wallpaperRow != null) wallpaperRow.setOnClickListener(v ->
                startActivity(new Intent(this, WallpaperSettingsActivity.class)));

        // OMEMO устройства: показывает текущий ключ/fingerprint и даёт удалить stale-устройства.
        View omemoDevicesRow = findViewById(R.id.omemoDevicesRow);
        if (omemoDevicesRow != null) omemoDevicesRow.setOnClickListener(v ->
                startActivity(new Intent(this, OmemoDevicesActivity.class)));

        View blockedUsersRow = findViewById(R.id.blockedUsersRow);
        if (blockedUsersRow != null) blockedUsersRow.setOnClickListener(v ->
                startActivity(new Intent(this, BlockedUsersActivity.class)));

        bindSecuritySection();

        findViewById(R.id.back).setOnClickListener(v -> {
            finish();
            overridePendingTransition(R.anim.slide_in_left, R.anim.slide_out_right);
        });
        BottomIsland.attach(this, BottomIsland.TAB_SETTINGS);
        // Shrink the scroll viewport by the island height: bottom padding is
        // inert on a short list, so the last rows ("Font size") ended up under
        // the floating island.
        BottomIsland.applyBottomMarginClearance(this, R.id.settingsScroll);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleUpdateIntent(intent);
    }

    private static class Cat {
        final String key;
        final int titleRes;
        final int iconRes;
        final int colorRes;
        final String sectionId;
        final int subtitleRes;
        Cat(String key, int titleRes, int iconRes, int colorRes, String sectionId, int subtitleRes) {
            this.key = key; this.titleRes = titleRes; this.iconRes = iconRes;
            this.colorRes = colorRes; this.sectionId = sectionId; this.subtitleRes = subtitleRes;
        }
    }

    private Cat[] categories() {
        return new Cat[]{
            new Cat("account", R.string.settings_group_account, R.drawable.ic_users, R.color.hg_tag_chat_text, "sectionAccount", R.string.settings_my_profile),
            new Cat("chat", R.string.settings_group_design, R.drawable.ic_moon, R.color.hg_primary, "sectionChat", R.string.settings_theme),
            new Cat("privacy", R.string.settings_group_privacy, R.drawable.ic_lock, R.color.hg_tag_bot_text, "sectionPrivacy", R.string.settings_privacy_subtitle),
            new Cat("notifications", R.string.settings_group_notifications, R.drawable.ic_check_circle_on, R.color.hg_danger, "sectionNotifications", R.string.settings_coming_soon),
            new Cat("data", R.string.settings_storage, R.drawable.ic_storage, R.color.hg_tag_chat_text, "sectionData", R.string.settings_cache_size),
            new Cat("folders", R.string.settings_group_folders, R.drawable.ic_folder_move, R.color.hg_tag_bot_text, "sectionFolders", R.string.settings_coming_soon),
            new Cat("devices", R.string.settings_group_devices, R.drawable.ic_lock, R.color.hg_primary, "sectionDevices", R.string.settings_omemo_devices),
            new Cat("language", R.string.settings_group_language, R.drawable.ic_info, R.color.hg_tag_chat_text, "sectionLanguage", R.string.settings_coming_soon),
            new Cat("updates", R.string.settings_group_updates, R.drawable.ic_download, R.color.hg_primary_text, "sectionUpdates", R.string.settings_check_updates),
            new Cat("diagnostics", R.string.settings_diagnostics, R.drawable.ic_history, R.color.hg_primary_text, "sectionDiagnostics", R.string.settings_logs),
            new Cat("support", R.string.settings_group_support, R.drawable.ic_heart, R.color.hg_danger, "sectionSupport", R.string.settings_donate_title),
            new Cat("about", R.string.settings_group_about, R.drawable.ic_users, R.color.hg_primary_text, "sectionAbout", R.string.settings_about_desc),
        };
    }

    private void buildSettingsHomeList(String categoryIgnored) {
        android.widget.LinearLayout container = findViewById(R.id.settingsHomeList);
        if (container == null) return;
        container.removeAllViews();

        // 1. Account — opens account settings directly.
        Cat accountCat = null;
        for (Cat c : categories()) if (c.key.equals("account")) { accountCat = c; break; }
        if (accountCat != null) {
            android.view.View row = getLayoutInflater().inflate(R.layout.item_settings_category, container, false);
            android.widget.ImageView icon = row.findViewById(R.id.catIcon);
            android.widget.TextView title = row.findViewById(R.id.catTitle);
            android.widget.TextView sub = row.findViewById(R.id.catSubtitle);
            if (icon != null) {
                icon.setImageResource(accountCat.iconRes);
                icon.setColorFilter(androidx.core.content.ContextCompat.getColor(this, accountCat.colorRes));
            }
            android.view.ViewGroup rowVg = (android.view.ViewGroup) row;
            android.widget.FrameLayout badge = (android.widget.FrameLayout) rowVg.getChildAt(0);
            if (badge != null && badge.getChildCount() > 0) {
                android.view.View bg = badge.getChildAt(0);
                if (bg != null && bg.getBackground() != null) {
                    bg.getBackground().setTint(androidx.core.content.ContextCompat.getColor(this, accountCat.colorRes));
                    bg.getBackground().setAlpha(40);
                }
            }
            if (title != null) title.setText(accountCat.titleRes);
            if (sub != null) sub.setText(R.string.settings_my_profile);
            android.view.View chevron = row.findViewById(R.id.catChevron);
            if (chevron != null) chevron.setVisibility(android.view.View.VISIBLE);
            row.setOnClickListener(v -> {
                startActivity(new android.content.Intent(this, ProfileSettingsActivity.class));
                overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
            });
            animateSettingsRow(row, container.getChildCount());
            container.addView(row);
        }

        // 2. Single unified block of links: chat settings .. diagnostics.
        {
            android.widget.LinearLayout card = new android.widget.LinearLayout(this);
            card.setOrientation(android.widget.LinearLayout.VERTICAL);
            card.setBackgroundResource(R.drawable.bg_settings_card);
            android.widget.LinearLayout.LayoutParams cardLp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            cardLp.bottomMargin = dp(10);
            String[] linkKeys = {"chat","privacy","notifications","data","folders","devices","language","updates","diagnostics"};
            int idx = 0;
            for (String key : linkKeys) {
                Cat c = null;
                for (Cat cat : categories()) if (cat.key.equals(key)) { c = cat; break; }
                if (c == null) continue;
                if (idx > 0) {
                    android.view.View divider = new android.view.View(this);
                    android.widget.LinearLayout.LayoutParams dlp = new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
                    dlp.setMarginStart(dp(50));
                    dlp.setMarginEnd(dp(14));
                    divider.setLayoutParams(dlp);
                    divider.setBackgroundColor(androidx.core.content.ContextCompat.getColor(this, R.color.divider));
                    card.addView(divider);
                }
                android.view.View row = getLayoutInflater().inflate(R.layout.item_settings_link, card, false);
                android.widget.ImageView icon = row.findViewById(R.id.linkIcon);
                android.widget.TextView title = row.findViewById(R.id.linkTitle);
                android.widget.TextView sub = row.findViewById(R.id.linkSubtitle);
                if (icon != null) {
                    icon.setImageResource(c.iconRes);
                    icon.setColorFilter(androidx.core.content.ContextCompat.getColor(this, c.colorRes));
                }
                if (title != null) title.setText(c.titleRes);
                if (sub != null) sub.setText(c.subtitleRes);
                final String catKey = c.key;
                final boolean soon = c.subtitleRes == R.string.settings_coming_soon;
                if (soon) {
                    android.view.View ch = row.findViewById(R.id.linkChevron);
                    if (ch != null) ch.setVisibility(android.view.View.GONE);
                }
                row.setOnClickListener(v -> {
                    if (soon) {
                        Toast.makeText(this, R.string.settings_coming_soon, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    android.content.Intent i = new android.content.Intent(this, SettingsActivity.class);
                    i.putExtra(EXTRA_CATEGORY, catKey);
                    startActivity(i);
                    overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
                });
                card.addView(row);
                idx++;
            }
            animateSettingsRow(card, container.getChildCount());
            container.addView(card, cardLp);
        }

        // 3. Support — standalone, opens donate dialog immediately.
        Cat supportCat = null;
        for (Cat c : categories()) if (c.key.equals("support")) { supportCat = c; break; }
        if (supportCat != null) {
            android.view.View row = getLayoutInflater().inflate(R.layout.item_settings_category, container, false);
            android.widget.ImageView icon = row.findViewById(R.id.catIcon);
            android.widget.TextView title = row.findViewById(R.id.catTitle);
            android.widget.TextView sub = row.findViewById(R.id.catSubtitle);
            if (icon != null) {
                icon.setImageResource(supportCat.iconRes);
                icon.setColorFilter(androidx.core.content.ContextCompat.getColor(this, supportCat.colorRes));
            }
            android.view.ViewGroup rowVg = (android.view.ViewGroup) row;
            android.widget.FrameLayout badge = (android.widget.FrameLayout) rowVg.getChildAt(0);
            if (badge != null && badge.getChildCount() > 0) {
                android.view.View bg = badge.getChildAt(0);
                if (bg != null && bg.getBackground() != null) {
                    bg.getBackground().setTint(androidx.core.content.ContextCompat.getColor(this, supportCat.colorRes));
                    bg.getBackground().setAlpha(40);
                }
            }
            if (title != null) title.setText(supportCat.titleRes);
            if (sub != null) sub.setText(supportCat.subtitleRes);
            android.view.View chevron = row.findViewById(R.id.catChevron);
            if (chevron != null) chevron.setVisibility(android.view.View.VISIBLE);
            row.setOnClickListener(v -> DonateDialog.show(this));
            animateSettingsRow(row, container.getChildCount());
            container.addView(row);
        }

        // 4. About — standalone, opens about screen immediately.
        Cat aboutCat = null;
        for (Cat c : categories()) if (c.key.equals("about")) { aboutCat = c; break; }
        if (aboutCat != null) {
            android.view.View row = getLayoutInflater().inflate(R.layout.item_settings_category, container, false);
            android.widget.ImageView icon = row.findViewById(R.id.catIcon);
            android.widget.TextView title = row.findViewById(R.id.catTitle);
            android.widget.TextView sub = row.findViewById(R.id.catSubtitle);
            if (icon != null) {
                icon.setImageResource(aboutCat.iconRes);
                icon.setColorFilter(androidx.core.content.ContextCompat.getColor(this, aboutCat.colorRes));
            }
            android.view.ViewGroup rowVg = (android.view.ViewGroup) row;
            android.widget.FrameLayout badge = (android.widget.FrameLayout) rowVg.getChildAt(0);
            if (badge != null && badge.getChildCount() > 0) {
                android.view.View bg = badge.getChildAt(0);
                if (bg != null && bg.getBackground() != null) {
                    bg.getBackground().setTint(androidx.core.content.ContextCompat.getColor(this, aboutCat.colorRes));
                    bg.getBackground().setAlpha(40);
                }
            }
            if (title != null) title.setText(aboutCat.titleRes);
            if (sub != null) sub.setText(aboutCat.subtitleRes);
            android.view.View chevron = row.findViewById(R.id.catChevron);
            if (chevron != null) chevron.setVisibility(android.view.View.VISIBLE);
            row.setOnClickListener(v -> {
                android.content.Intent i = new android.content.Intent(this, SettingsActivity.class);
                i.putExtra(EXTRA_CATEGORY, "about");
                startActivity(i);
                overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
            });
            animateSettingsRow(row, container.getChildCount());
            container.addView(row);
        }
    }

    private void animateSettingsRow(android.view.View v, int index) {
        v.setAlpha(0f);
        v.setTranslationY(24f);
        v.animate().alpha(1f).translationY(0f).setStartDelay(40L * index)
                .setDuration(260).setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }

    private int categoryTitleRes(String key) {
        for (Cat c : categories()) if (c.key.equals(key)) return c.titleRes;
        return R.string.tab_settings;
    }

    private String sectionIdFor(String key) {
        for (Cat c : categories()) if (c.key.equals(key)) return c.sectionId;
        return "";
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
        // Клик по всей строке Wi-Fi тоже переключает свитч (а не только сам свитч).
        if (updateWifiRow != null && updateWifiOnlySwitch != null) {
            updateWifiRow.setOnClickListener(v -> {
                if (updateWifiOnlySwitch.isEnabled()) updateWifiOnlySwitch.toggle();
            });
        }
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
            } catch (UpdateManager.SignatureMismatchException e) {
                DiagLog.w("UPDATE", "manual download signature mismatch: " + e);
                try {
                    runOnUiThread(() -> {
                        setUpdateCheckingUi(false);
                        refreshUpdateInfo();
                        if (!isFinishing() && !isDestroyed()) {
                            Toast.makeText(this, R.string.update_error_signature, Toast.LENGTH_LONG).show();
                        }
                    });
                } catch (Throwable ignored) {}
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
                    sel ? R.color.hg_primary_text : R.color.text_secondary));
        }
    }

    private void showLogsDialog() {
        String[] items = new String[]{getString(R.string.logs_menu_send), getString(R.string.logs_menu_save), getString(R.string.logs_menu_clear), Str.get(R.string.settings_metrics_send)};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.settings_logs)
                .setItems(items, (d, which) -> {
                    if (which == 0) shareLogs();
                    else if (which == 1) saveLog.launch("hydra-log.txt");
                    else if (which == 2) confirmClearLogs();
                    else sendMetricsToPanel();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void shareLogs() {
        String body = DiagLog.readTail(150000)
                + "\n\n=== metrics ===\n"
                + com.haligali.messenger.util.Metrics.snapshot()
                + "\n";
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Hydra logs");
        send.putExtra(Intent.EXTRA_TEXT, body);
        startActivity(Intent.createChooser(send, getString(R.string.logs_menu_send)));
    }

    private void sendMetricsToPanel() {
        Toast.makeText(this, Str.get(R.string.settings_metrics_sending), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = com.haligali.messenger.util.MetricsReporter.flush(
                    getApplicationContext(),
                    com.haligali.messenger.util.MetricsReporter.DEFAULT_ENDPOINT);
            runOnUiThread(() -> Toast.makeText(this,
                    ok ? Str.get(R.string.settings_metrics_sent) : Str.get(R.string.settings_metrics_failed),
                    Toast.LENGTH_LONG).show());
        }, "metrics-flush").start();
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
        String center = Str.get(R.string.settings_cache_line, fmtBytes(cached));
        if (donut != null) donut.setData(vals, cols, center, Math.max(1, u.total));
        if (info != null) {
            info.setText(Str.get(R.string.settings_storage_summary, fmtBytes(u.total), fmtBytes(u.used), fmtBytes(cached), com.haligali.messenger.util.HgCache.getCacheSizeGb(this))
                    + " • hydrachat " + fmtBytes(u.downloads));
        }
    }

    private void bindFontFamilyRow() {
        View row = findViewById(R.id.fontFamilyRow);
        TextView value = findViewById(R.id.fontFamilyValue);
        if (value != null) {
            value.setText(FontPrefs.displayName(this, FontPrefs.getFontKey(this)));
        }
        if (row == null) return;
        row.setOnClickListener(v -> showFontPicker());
    }

    private void showFontPicker() {
        View menu = getLayoutInflater().inflate(R.layout.dialog_list_menu, null, false);
        // Список шрифтов длинный — ограничиваем высоту прокручиваемой области.
        View scroll = menu.findViewById(R.id.menuScroll);
        if (scroll != null) {
            android.view.ViewGroup.LayoutParams lp = scroll.getLayoutParams();
            lp.height = com.haligali.messenger.ui.modal.ModalUi.dp(this, 380);
            scroll.setLayoutParams(lp);
        }
        android.widget.PopupWindow popup = new android.widget.PopupWindow(menu,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true);
        TextView title = menu.findViewById(R.id.menuTitle);
        if (title != null) title.setText(R.string.settings_font_dialog_title);
        View close = menu.findViewById(R.id.menuClose);
        if (close != null) close.setOnClickListener(v -> popup.dismiss());
        android.widget.LinearLayout items = menu.findViewById(R.id.menuItems);
        String current = FontPrefs.getFontKey(this);
        int pad = com.haligali.messenger.ui.modal.ModalUi.dp(this, 12);
        for (String key : FontPrefs.keys()) {
            TextView row = new TextView(this);
            String label = FontPrefs.displayName(this, key);
            row.setText(key.equals(current) ? "✓  " + label : label);
            row.setTextSize(17f);
            row.setTypeface(FontPrefs.typefaceFor(this, key));
            row.setTextColor(ContextCompat.getColor(this,
                    key.equals(current) ? R.color.hg_primary_text : R.color.text_primary));
            row.setPadding(pad, pad, pad, pad);
            row.setBackgroundResource(R.drawable.tab_ripple);
            row.setOnClickListener(v -> {
                popup.dismiss();
                if (!key.equals(FontPrefs.getFontKey(this))) {
                    FontPrefs.setFontKey(this, key);
                    recreate();
                }
            });
            items.addView(row);
        }
        com.haligali.messenger.ui.modal.ModalUi.showCentered(
                this, getWindow().getDecorView(), menu, popup);
    }

    private void bindThemeModeRow() {
        View row = findViewById(R.id.themeModeRow);
        TextView value = findViewById(R.id.themeModeValue);
        Runnable refresh = () -> {
            if (value == null) return;
            String mode = ThemePrefs.getMode(this);
            int res = R.string.settings_theme_dark;
            if (ThemePrefs.MODE_AMOLED.equals(mode)) res = R.string.settings_theme_amoled;
            else if (ThemePrefs.MODE_LIGHT.equals(mode)) res = R.string.settings_theme_light;
            else if (ThemePrefs.MODE_SYSTEM.equals(mode)) res = R.string.settings_theme_system;
            value.setText(res);
        };
        refresh.run();
        if (row == null) return;
        row.setOnClickListener(v -> {
            String[] modes = {ThemePrefs.MODE_DARK, ThemePrefs.MODE_AMOLED, ThemePrefs.MODE_LIGHT, ThemePrefs.MODE_SYSTEM};
            CharSequence[] labels = {
                    getString(R.string.settings_theme_dark),
                    getString(R.string.settings_theme_amoled),
                    getString(R.string.settings_theme_light),
                    getString(R.string.settings_theme_system)
            };
            String cur = ThemePrefs.getMode(this);
            int checked = 0;
            for (int i = 0; i < modes.length; i++) if (modes[i].equals(cur)) { checked = i; break; }
            new AlertDialog.Builder(this)
                    .setTitle(R.string.settings_theme_dialog_title)
                    .setSingleChoiceItems(labels, checked, (d, which) -> {
                        String picked = modes[which];
                        d.dismiss();
                        if (!picked.equals(ThemePrefs.getMode(this))) {
                            ThemePrefs.setMode(this, picked);
                            recreate();
                        }
                    })
                    .setNegativeButton(android.R.string.cancel, null)
                    .show();
        });
    }

    private static String fmtBytes(long b) {
        if (b >= 1024L*1024L*1024L) return String.format(java.util.Locale.US, Str.get(R.string.unit_gb), b / (1024.0*1024*1024));
        if (b >= 1024L*1024L) return String.format(java.util.Locale.US, Str.get(R.string.unit_mb), b / (1024.0*1024));
        if (b >= 1024L) return String.format(java.util.Locale.US, Str.get(R.string.unit_kb), b / 1024.0);
        return b + " " + Str.get(R.string.unit_bytes).trim();
    }

    private void updateLogsInfo() {
        if (logsInfo == null) return;
        long kb = Math.max(1L, DiagLog.size() / 1024L);
        boolean online = XmppManager.get(this).isConnected();
        logsInfo.setText(getString(R.string.logs_info, String.valueOf(kb),
                getString(online ? R.string.logs_connected : R.string.logs_disconnected))
);
    }

    @Override protected void onResume() {
        super.onResume();
        updateCacheInfo();
        updateLogsInfo();
        TextView wi = findViewById(R.id.wallpaperInfo);
        if (wi != null) {
            int p = WallpaperStore.effectivePreset(this, null);
            if (p == WallpaperStore.CUSTOM) wi.setText(Str.get(R.string.wallpaper_custom));
            else {
                String[] labels = WallpaperStore.presetLabels();
                wi.setText(labels[Math.max(0, Math.min(p, labels.length - 1))]);
            }
        }
        BottomIsland.updateBadges(this);
        refreshUpdateInfo();
        if (securityEmailState != null) refreshSecurityStatus();
    }

    // ---------------- Account security: password / email / 2FA ----------------

    /** Wires the account-security rows; all network work stays off the UI thread. */
    private void bindSecuritySection() {
        securityEmailState = findViewById(R.id.securityEmailState);
        securityTotpState = findViewById(R.id.securityTotpState);
        securityBackupState = findViewById(R.id.securityBackupState);
        securityStatusNote = findViewById(R.id.securityStatusNote);
        securityBackupRow = findViewById(R.id.securityBackupRow);
        securityEmailRow = findViewById(R.id.securityEmailRow);
        securityTotpRow = findViewById(R.id.securityTotpRow);
        View passwordRow = findViewById(R.id.securityPasswordRow);
        View emailRow = securityEmailRow;
        View totpRow = securityTotpRow;
        if (passwordRow == null || emailRow == null || totpRow == null) return;
        passwordRow.setOnClickListener(v -> showChangePasswordDialog());
        emailRow.setOnClickListener(v -> showEmailDialog());
        totpRow.setOnClickListener(v -> showTotpDialog());
        if (securityBackupRow != null) {
            securityBackupRow.setOnClickListener(v -> showBackupCodesRegenerateDialog());
        }
        if (securityStatusNote != null) {
            securityStatusNote.setOnClickListener(v -> refreshSecurityStatus());
        }
        // Rows depending on GET /api/me/security stay disabled until loaded.
        setSecurityRowsEnabled(false);
        if (securityEmailState != null) securityEmailState.setVisibility(View.GONE);
        if (securityTotpState != null) securityTotpState.setVisibility(View.GONE);
    }

    private void refreshSecurityStatus() {
        if (securityStatusLoading || securityEmailState == null) return;
        securityStatusLoading = true;
        if (securityStatusNote != null) securityStatusNote.setVisibility(View.GONE);
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            final AccountSecurityApi.Result r = AccountSecurityApi.status(app);
            runOnUiThread(() -> {
                securityStatusLoading = false;
                if (isFinishing() || isDestroyed()) return;
                if (r.ok) {
                    applySecurityStatus(r.json);
                } else {
                    showSecurityStatusError(r);
                }
            });
        }, "hg-security-status").start();
    }

    private void setSecurityRowsEnabled(boolean enabled) {
        float alpha = enabled ? 1f : 0.5f;
        if (securityEmailRow != null) {
            securityEmailRow.setEnabled(enabled);
            securityEmailRow.setAlpha(alpha);
        }
        if (securityTotpRow != null) {
            securityTotpRow.setEnabled(enabled);
            securityTotpRow.setAlpha(alpha);
        }
        if (securityBackupRow != null) {
            securityBackupRow.setEnabled(enabled);
            securityBackupRow.setAlpha(alpha);
        }
    }

    private void showSecurityStatusError(AccountSecurityApi.Result r) {
        boolean unauthorized = r.status == 401 || "unauthorized".equals(r.error);
        int msgRes = unauthorized ? R.string.security_status_unauthorized
                : R.string.security_status_unavailable;
        setSecurityRowsEnabled(false);
        if (securityEmailState != null) securityEmailState.setVisibility(View.GONE);
        if (securityTotpState != null) securityTotpState.setVisibility(View.GONE);
        if (securityBackupRow != null) securityBackupRow.setVisibility(View.GONE);
        if (securityStatusNote != null) {
            String text = getString(msgRes) + " " + getString(R.string.security_status_retry);
            securityStatusNote.setText(text);
            securityStatusNote.setContentDescription(text);
            securityStatusNote.setVisibility(View.VISIBLE);
        }
    }

    private void applySecurityStatus(org.json.JSONObject json) {
        securityEmail = json.optString("email", "");
        securityEmailVerified = json.optBoolean("emailVerified", false);
        securityTotpEnabled = json.optBoolean("totpEnabled", false);
        if (securityStatusNote != null) securityStatusNote.setVisibility(View.GONE);
        setSecurityRowsEnabled(true);
        if (securityEmailState != null) securityEmailState.setVisibility(View.VISIBLE);
        if (securityTotpState != null) securityTotpState.setVisibility(View.VISIBLE);
        int green = ContextCompat.getColor(this, R.color.hg_primary);
        int secondary = ContextCompat.getColor(this, R.color.text_secondary);
        if (securityEmailVerified && !securityEmail.isEmpty()) {
            securityEmailState.setText(getString(R.string.security_email_verified_fmt, securityEmail));
            securityEmailState.setTextColor(green);
        } else {
            securityEmailState.setText(R.string.security_email_not_linked);
            securityEmailState.setTextColor(secondary);
        }
        securityTotpState.setText(securityTotpEnabled ? R.string.security_totp_on : R.string.security_totp_off);
        securityTotpState.setTextColor(securityTotpEnabled ? green : secondary);
        if (securityBackupRow != null) {
            securityBackupRow.setVisibility(securityTotpEnabled ? View.VISIBLE : View.GONE);
        }
        if (securityBackupState != null) {
            int left = json.optInt("backupCodesLeft", -1);
            if (left > 0) {
                securityBackupState.setText(getString(R.string.security_backup_left_fmt, left));
            } else if (left == 0) {
                securityBackupState.setText(R.string.security_backup_none);
            } else {
                securityBackupState.setText(R.string.security_backup_desc);
            }
            securityBackupState.setTextColor(left > 0 ? green : secondary);
            if (securityBackupRow != null) {
                securityBackupRow.setContentDescription(getString(R.string.security_backup_title)
                        + ", " + securityBackupState.getText());
            }
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private android.widget.LinearLayout modalRoot() {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_glass_dialog);
        int p = dp(20);
        root.setPadding(p, p, p, p);
        return root;
    }

    private void modalTitle(android.widget.LinearLayout root, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        t.setTextAppearance(R.style.TextAppearance_HG_Title);
        root.addView(t);
    }

    private void modalText(android.widget.LinearLayout root, String text, int marginTopDp) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        t.setTextAppearance(R.style.TextAppearance_HG_Body);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(marginTopDp);
        root.addView(t, lp);
    }

    private android.widget.EditText modalField(android.widget.LinearLayout root, String hint,
                                               int inputType, int maxLength) {
        android.widget.EditText e = new android.widget.EditText(this);
        e.setHint(hint);
        e.setInputType(inputType);
        e.setSingleLine(true);
        if (maxLength > 0) e.setFilters(new android.text.InputFilter[]{
                new android.text.InputFilter.LengthFilter(maxLength)});
        e.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        e.setHintTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        e.setTextAppearance(R.style.TextAppearance_HG_BodyLarge);
        e.setBackgroundResource(R.drawable.bg_field);
        int p = dp(14);
        e.setPadding(p, p, p, p);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        root.addView(e, lp);
        return e;
    }

    private TextView modalError(android.widget.LinearLayout root) {
        TextView t = new TextView(this);
        t.setTextColor(ContextCompat.getColor(this, R.color.hg_danger));
        t.setTextAppearance(R.style.TextAppearance_HG_BodySmall);
        t.setVisibility(View.GONE);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        root.addView(t, lp);
        return t;
    }

    private TextView modalButton(android.widget.LinearLayout root, String text, boolean primary,
                                 boolean danger, View.OnClickListener click) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setGravity(android.view.Gravity.CENTER);
        b.setMinHeight(dp(46));
        b.setPadding(dp(12), dp(10), dp(12), dp(10));
        b.setBackgroundResource(primary ? R.drawable.bg_modal_button_primary : R.drawable.bg_modal_button);
        b.setTextColor(ContextCompat.getColor(this,
                danger ? R.color.hg_danger : (primary ? R.color.hg_primary_text : R.color.text_primary)));
        b.setTextAppearance(R.style.TextAppearance_HG_BodyStrong);
        b.setClickable(true);
        b.setFocusable(true);
        b.setOnClickListener(click);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        root.addView(b, lp);
        return b;
    }

    private AlertDialog showModal(android.view.View content) {
        AlertDialog d = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setView(content).create();
        d.show();
        if (d.getWindow() != null) {
            d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int width = Math.min(dp(380), screenW - dp(32));
            d.getWindow().setLayout(Math.max(0, width), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        return d;
    }

    /** Mirrors the backend password policy so weak input is caught before the request. */
    private boolean isStrongPassword(String p) {
        if (p == null || p.length() < 8 || p.length() > 256) return false;
        boolean letter = false, digit = false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.isLetter(c)) letter = true;
            else if (Character.isDigit(c)) digit = true;
        }
        return letter && digit;
    }

    private String securityError(String error) {
        if (error == null) error = "";
        switch (error) {
            case "invalid_current_password": return getString(R.string.security_err_current_password);
            case "weak_password": return getString(R.string.security_err_weak_password);
            case "same_password": return getString(R.string.security_err_same_password);
            case "bad_email": return getString(R.string.security_err_bad_email);
            case "email_unavailable": return getString(R.string.security_err_email_unavailable);
            case "invalid_code": return getString(R.string.security_err_invalid_code);
            case "invalid_confirmation": return getString(R.string.security_err_invalid_confirmation);
            case "not_enabled": return getString(R.string.security_err_totp_not_enabled);
            case "rate_limited": return getString(R.string.security_err_rate_limited);
            case "network": return getString(R.string.security_err_network);
            case "invalid_credentials": return getString(R.string.security_err_invalid_credentials);
            default: return getString(R.string.security_err_generic);
        }
    }

    private void showChangePasswordDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_change_password_title));
        modalText(root, getString(R.string.security_password_policy), 6);
        int pwType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;
        android.widget.EditText cur = modalField(root, getString(R.string.security_current_password), pwType, 256);
        android.widget.EditText next = modalField(root, getString(R.string.security_new_password), pwType, 256);
        android.widget.EditText confirm = modalField(root, getString(R.string.security_confirm_password), pwType, 256);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView save = modalButton(root, getString(R.string.security_save), true, false, null);
        root.removeView(save);
        root.addView(save, root.indexOfChild(cancel));
        save.setOnClickListener(v -> {
            String curS = cur.getText().toString();
            String nextS = next.getText().toString();
            String confirmS = confirm.getText().toString();
            err.setVisibility(View.GONE);
            if (curS.isEmpty() || nextS.isEmpty() || confirmS.isEmpty()) {
                err.setText(R.string.security_err_fields); err.setVisibility(View.VISIBLE); return;
            }
            if (!isStrongPassword(nextS)) {
                err.setText(R.string.security_err_weak_password); err.setVisibility(View.VISIBLE); return;
            }
            if (!nextS.equals(confirmS)) {
                err.setText(R.string.security_err_password_mismatch); err.setVisibility(View.VISIBLE); return;
            }
            if (nextS.equals(curS)) {
                err.setText(R.string.security_err_same_password); err.setVisibility(View.VISIBLE); return;
            }
            save.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.changePassword(app, curS, nextS, false);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        // Keep auto-login and Basic-auth API calls working with the new password.
                        XmppManager.get(this).setSavedPassword(nextS);
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_password_changed, Toast.LENGTH_SHORT).show();
                    } else {
                        save.setEnabled(true);
                        err.setText(securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-password-change").start();
        });
    }

    private void showEmailDialog() {
        if (securityEmailVerified && !securityEmail.isEmpty()) {
            android.widget.LinearLayout root = modalRoot();
            modalTitle(root, getString(R.string.security_email_verified_title));
            modalText(root, securityEmail, 8);
            AlertDialog dialog = showModal(root);
            TextView change = modalButton(root, getString(R.string.security_email_change), true, false,
                    v -> { dialog.dismiss(); showEmailInputDialog(); });
            modalButton(root, getString(R.string.security_close), false, false, v -> dialog.dismiss());
        } else {
            showEmailInputDialog();
        }
    }

    private void showEmailInputDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_email_dialog_title));
        modalText(root, getString(R.string.security_email_desc), 6);
        android.widget.EditText email = modalField(root, getString(R.string.security_email_hint),
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, 254);
        if (!securityEmail.isEmpty()) email.setText(securityEmail);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView send = modalButton(root, getString(R.string.security_email_send_code), true, false, null);
        root.removeView(send);
        root.addView(send, root.indexOfChild(cancel));
        send.setOnClickListener(v -> {
            String addr = email.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (!android.util.Patterns.EMAIL_ADDRESS.matcher(addr).matches()) {
                err.setText(R.string.security_err_bad_email); err.setVisibility(View.VISIBLE); return;
            }
            send.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.sendEmailCode(app, addr);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, getString(R.string.security_email_code_sent, addr), Toast.LENGTH_SHORT).show();
                        showEmailVerifyDialog(addr);
                    } else {
                        send.setEnabled(true);
                        err.setText(securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-email-send").start();
        });
    }

    private void showEmailVerifyDialog(String addr) {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_email_verify_title));
        modalText(root, getString(R.string.security_email_verify_desc, addr), 6);
        android.widget.EditText code = modalField(root, getString(R.string.security_email_code_hint),
                android.text.InputType.TYPE_CLASS_NUMBER, 6);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView verify = modalButton(root, getString(R.string.security_email_verify_action), true, false, null);
        root.removeView(verify);
        root.addView(verify, root.indexOfChild(cancel));
        verify.setOnClickListener(v -> {
            String c = code.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (c.length() != 6) {
                err.setText(R.string.security_err_invalid_code); err.setVisibility(View.VISIBLE); return;
            }
            verify.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.verifyEmailCode(app, c);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_email_verified_toast, Toast.LENGTH_SHORT).show();
                        refreshSecurityStatus();
                    } else {
                        verify.setEnabled(true);
                        err.setText(securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-email-verify").start();
        });
    }

    private void showTotpDialog() {
        if (securityTotpEnabled) showTotpEnabledDialog();
        else showTotpIntroDialog();
    }

    private void showTotpIntroDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_totp_intro_title));
        modalText(root, getString(R.string.security_totp_intro_desc), 6);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView start = modalButton(root, getString(R.string.security_totp_setup_action), true, false, null);
        root.removeView(start);
        root.addView(start, root.indexOfChild(cancel));
        start.setOnClickListener(v -> { dialog.dismiss(); startTotpSetup(); });
    }

    private void startTotpSetup() {
        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            final AccountSecurityApi.Result r = AccountSecurityApi.totpSetup(app);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (r.ok) {
                    showTotpSetupDialog(r.json.optString("secret", ""), r.json.optString("otpauthUrl", ""));
                } else {
                    Toast.makeText(this, securityError(r.error), Toast.LENGTH_LONG).show();
                    refreshSecurityStatus();
                }
            });
        }, "hg-totp-setup").start();
    }

    private void showTotpSetupDialog(String secret, String otpauthUrl) {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_totp_setup_title));
        modalText(root, getString(R.string.security_totp_setup_desc), 6);
        android.widget.ImageView qr = new android.widget.ImageView(this);
        qr.setAdjustViewBounds(true);
        qr.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
        qr.setBackgroundResource(R.drawable.bg_qr_frame);
        int qp = dp(12);
        qr.setPadding(qp, qp, qp, qp);
        qr.setContentDescription(getString(R.string.cd_qr_code));
        android.graphics.Bitmap bmp = QrUtil.encode(otpauthUrl, 640);
        if (bmp != null) qr.setImageBitmap(bmp);
        android.widget.LinearLayout.LayoutParams qlp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, dp(220));
        qlp.topMargin = dp(12);
        root.addView(qr, qlp);
        TextView label = new TextView(this);
        label.setText(R.string.security_totp_secret_label);
        label.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        label.setTextAppearance(R.style.TextAppearance_HG_CaptionStrong);
        android.widget.LinearLayout.LayoutParams llp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(12);
        root.addView(label, llp);
        TextView secretView = new TextView(this);
        secretView.setText(secret);
        secretView.setTextIsSelectable(true);
        secretView.setTypeface(android.graphics.Typeface.MONOSPACE);
        secretView.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        secretView.setTextSize(16);
        secretView.setBackgroundResource(R.drawable.bg_field);
        int sp = dp(12);
        secretView.setPadding(sp, sp, sp, sp);
        android.widget.LinearLayout.LayoutParams slp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(6);
        root.addView(secretView, slp);
        android.widget.EditText code = modalField(root, getString(R.string.security_totp_code_hint),
                android.text.InputType.TYPE_CLASS_NUMBER, 6);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView enable = modalButton(root, getString(R.string.security_totp_enable_action), true, false, null);
        root.removeView(enable);
        root.addView(enable, root.indexOfChild(cancel));
        enable.setOnClickListener(v -> {
            String c = code.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (c.length() != 6) {
                err.setText(R.string.security_err_invalid_code); err.setVisibility(View.VISIBLE); return;
            }
            enable.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.totpEnable(app, c);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_totp_enabled_toast, Toast.LENGTH_SHORT).show();
                        refreshSecurityStatus();
                        showBackupCodesDialog(AccountSecurityApi.backupCodes(r));
                    } else {
                        enable.setEnabled(true);
                        err.setText(securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-totp-enable").start();
        });
    }

    private void showBackupCodesDialog(String[] codes) {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_totp_backup_title));
        modalText(root, getString(R.string.security_totp_backup_desc), 6);
        StringBuilder sb = new StringBuilder();
        for (String c : codes) {
            if (c == null || c.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(c);
        }
        final String codesText = sb.toString();
        TextView list = new TextView(this);
        list.setText(codesText);
        list.setTextIsSelectable(true);
        list.setTypeface(android.graphics.Typeface.MONOSPACE);
        list.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        list.setTextSize(16);
        list.setLineSpacing(dp(4), 1f);
        list.setBackgroundResource(R.drawable.bg_field);
        int p = dp(14);
        list.setPadding(p, p, p, p);
        android.widget.LinearLayout.LayoutParams llp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        llp.topMargin = dp(12);
        root.addView(list, llp);
        AlertDialog dialog = showModal(root);
        TextView saved = modalButton(root, getString(R.string.security_totp_backup_saved), true, false, v -> dialog.dismiss());
        TextView copy = modalButton(root, getString(R.string.security_totp_backup_copy), false, false, v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                android.content.ClipData clip = android.content.ClipData.newPlainText(
                        "Hydra backup codes", codesText);
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                    android.os.PersistableBundle extras = new android.os.PersistableBundle();
                    extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
                    clip.getDescription().setExtras(extras);
                }
                cm.setPrimaryClip(clip);
                Toast.makeText(this, R.string.security_totp_backup_copied, Toast.LENGTH_SHORT).show();
            }
        });
        root.removeView(copy);
        root.addView(copy, root.indexOfChild(saved));
    }

    private void showBackupCodesRegenerateDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_backup_regenerate_title));
        modalText(root, getString(R.string.security_backup_regenerate_warning), 6);
        int pwType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;
        android.widget.EditText password = modalField(root, getString(R.string.security_current_password), pwType, 256);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView confirm = modalButton(root, getString(R.string.security_backup_regenerate_action), true, false, null);
        root.removeView(confirm);
        root.addView(confirm, root.indexOfChild(cancel));
        confirm.setOnClickListener(v -> {
            String pw = password.getText().toString();
            err.setVisibility(View.GONE);
            if (pw.isEmpty()) {
                err.setText(R.string.security_err_password_required); err.setVisibility(View.VISIBLE); return;
            }
            confirm.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.regenerateBackupCodes(app, pw);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        refreshSecurityStatus();
                        showBackupCodesDialog(AccountSecurityApi.backupCodes(r));
                    } else {
                        confirm.setEnabled(true);
                        err.setText("invalid_confirmation".equals(r.error)
                                ? getString(R.string.security_err_current_password)
                                : securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-backup-regenerate").start();
        });
    }

    private void showTotpEnabledDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_totp_enabled_title));
        modalText(root, getString(R.string.security_totp_enabled_desc), 6);
        AlertDialog dialog = showModal(root);
        TextView close = modalButton(root, getString(R.string.security_close), false, false, v -> dialog.dismiss());
        TextView disable = modalButton(root, getString(R.string.security_totp_disable_action), false, true, null);
        root.removeView(disable);
        root.addView(disable, root.indexOfChild(close));
        disable.setOnClickListener(v -> { dialog.dismiss(); showTotpDisableDialog(); });
    }

    private void showTotpDisableDialog() {
        android.widget.LinearLayout root = modalRoot();
        modalTitle(root, getString(R.string.security_totp_disable_title));
        modalText(root, getString(R.string.security_totp_disable_desc), 6);
        int pwType = android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;
        android.widget.EditText password = modalField(root, getString(R.string.security_totp_disable_password_hint), pwType, 256);
        android.widget.EditText code = modalField(root, getString(R.string.security_totp_disable_code_hint),
                android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, 20);
        TextView err = modalError(root);
        AlertDialog dialog = showModal(root);
        TextView cancel = modalButton(root, getString(R.string.security_cancel), false, false, v -> dialog.dismiss());
        TextView confirm = modalButton(root, getString(R.string.security_totp_disable_confirm), false, true, null);
        root.removeView(confirm);
        root.addView(confirm, root.indexOfChild(cancel));
        confirm.setOnClickListener(v -> {
            String pw = password.getText().toString();
            String c = code.getText().toString().trim();
            err.setVisibility(View.GONE);
            if (pw.isEmpty() && c.isEmpty()) {
                err.setText(R.string.security_err_invalid_confirmation); err.setVisibility(View.VISIBLE); return;
            }
            confirm.setEnabled(false);
            final android.content.Context app = getApplicationContext();
            new Thread(() -> {
                final AccountSecurityApi.Result r = AccountSecurityApi.totpDisable(app, pw, c);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        dialog.dismiss();
                        Toast.makeText(this, R.string.security_totp_disabled_toast, Toast.LENGTH_SHORT).show();
                        refreshSecurityStatus();
                    } else {
                        confirm.setEnabled(true);
                        err.setText(securityError(r.error));
                        err.setVisibility(View.VISIBLE);
                    }
                });
            }, "hg-totp-disable").start();
        });
    }
}
