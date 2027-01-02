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
import com.haligali.messenger.util.FontPrefs;
import com.haligali.messenger.util.ThemePrefs;
import com.haligali.messenger.util.WallpaperStore;
import com.haligali.messenger.util.UpdateManager;
import com.haligali.messenger.util.UpdatePrefs;
import com.haligali.messenger.util.UpdateRelease;
import com.haligali.messenger.util.Str;
import com.haligali.messenger.util.MuteStore;
import com.haligali.messenger.util.NotificationPrefs;
import com.haligali.messenger.util.Notifier;

public class SettingsActivity extends BaseActivity {

    public static final String EXTRA_CATEGORY = "category";

    private TextView logsInfo;
    private TextView updateInfo;
    private View checkUpdatesRow;
    private View securityPasswordRow;
    private View securityEmailRow;
    private TextView securityEmailState;
    private View securityTotpRow;
    private TextView securityTotpState;
    private View securityBackupRow;
    private TextView securityBackupState;

    private View updateWifiRow;
    private SwitchCompat updateAutoDownloadSwitch;
    private SwitchCompat updateWifiOnlySwitch;
    private boolean updateChecking;
    private boolean installAfterPermission;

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
        String[] allSections = {"sectionAccount","sectionChat","sectionPrivacy","sectionNotifications","sectionData","sectionFolders","sectionDevices","sectionUpdates","sectionDiagnostics","sectionSupport","sectionAbout"};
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
        bindEmojiSettings();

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

        securityPasswordRow = findViewById(R.id.securityPasswordRow);
        securityEmailRow = findViewById(R.id.securityEmailRow);
        securityEmailState = findViewById(R.id.securityEmailState);
        securityTotpRow = findViewById(R.id.securityTotpRow);
        securityTotpState = findViewById(R.id.securityTotpState);
        securityBackupRow = findViewById(R.id.securityBackupRow);
        securityBackupState = findViewById(R.id.securityBackupState);
        if (securityPasswordRow != null) securityPasswordRow.setOnClickListener(v -> showChangePasswordDialog());
        if (securityEmailRow != null) securityEmailRow.setOnClickListener(v -> showEmailDialog());
        if (securityTotpRow != null) securityTotpRow.setOnClickListener(v -> showTotpDialog());
        if (securityBackupRow != null) securityBackupRow.setOnClickListener(v -> showRegenerateBackupCodesDialog());

        refreshSecurityStatus();

        // Notifications section
        setupNotificationSettings();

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
            new Cat("privacy", R.string.settings_group_privacy, R.drawable.ic_lock, R.color.hg_tag_bot_text, "sectionPrivacy", R.string.privacy_blocked_title),
            new Cat("notifications", R.string.settings_group_notifications, R.drawable.ic_check_circle_on, R.color.hg_danger, "sectionNotifications", R.string.notify_settings_enabled),
            new Cat("data", R.string.settings_storage, R.drawable.ic_storage, R.color.hg_tag_chat_text, "sectionData", R.string.settings_cache_size),
            new Cat("folders", R.string.settings_group_folders, R.drawable.ic_folder_move, R.color.hg_tag_bot_text, "sectionFolders", R.string.folders_manage),
            new Cat("devices", R.string.settings_group_devices, R.drawable.ic_lock, R.color.hg_primary, "sectionDevices", R.string.settings_omemo_devices),
            new Cat("language", R.string.settings_group_language, R.drawable.ic_flag, R.color.hg_tag_chat_text, "sectionLanguage", R.string.settings_coming_soon),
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
            cardLp.bottomMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 10);
            String[] linkKeys = {"chat","privacy","notifications","data","folders","devices","language","updates","diagnostics"};
            int idx = 0;
            for (String key : linkKeys) {
                Cat c = null;
                for (Cat cat : categories()) if (cat.key.equals(key)) { c = cat; break; }
                if (c == null) continue;
                if (idx > 0) {
                    android.view.View divider = new android.view.View(this);
                    android.widget.LinearLayout.LayoutParams dlp = new android.widget.LinearLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT, com.haligali.messenger.ui.modal.ModalUi.dp(this, 1));
                    dlp.setMarginStart(com.haligali.messenger.ui.modal.ModalUi.dp(this, 50));
                    dlp.setMarginEnd(com.haligali.messenger.ui.modal.ModalUi.dp(this, 14));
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
                final boolean isLanguage = "language".equals(c.key);
                if (sub != null) {
                    if (isLanguage) {
                        sub.setText(com.haligali.messenger.util.LanguagePrefs.displayName(
                                this, com.haligali.messenger.util.LanguagePrefs.currentTag(this)));
                    } else {
                        sub.setText(c.subtitleRes);
                    }
                }
                final String catKey = c.key;
                final boolean soon = !isLanguage && c.subtitleRes == R.string.settings_coming_soon;
                if (soon) {
                    android.view.View ch = row.findViewById(R.id.linkChevron);
                    if (ch != null) ch.setVisibility(android.view.View.GONE);
                }
                row.setOnClickListener(v -> {
                    if (isLanguage) {
                        showLanguageDialog();
                        return;
                    }
                    if ("folders".equals(catKey)) {
                        startActivity(new android.content.Intent(this, FoldersActivity.class));
                        overridePendingTransition(R.anim.slide_in_right, R.anim.slide_out_left);
                        return;
                    }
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

        // 4. About — inline expandable block (no navigation to a separate screen).
        Cat aboutCat = null;
        for (Cat c : categories()) if (c.key.equals("about")) { aboutCat = c; break; }
        if (aboutCat != null) {
            android.widget.LinearLayout wrapper = new android.widget.LinearLayout(this);
            wrapper.setOrientation(android.widget.LinearLayout.VERTICAL);
            android.widget.LinearLayout.LayoutParams wlp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);

            android.view.View row = getLayoutInflater().inflate(R.layout.item_settings_category, wrapper, false);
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

            // Inline content panel (collapsed by default).
            android.widget.LinearLayout content = new android.widget.LinearLayout(this);
            content.setOrientation(android.widget.LinearLayout.VERTICAL);
            content.setBackgroundResource(R.drawable.bg_settings_card);
            android.widget.LinearLayout.LayoutParams clp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.bottomMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 10);
            content.setLayoutParams(clp);
            int pad = com.haligali.messenger.ui.modal.ModalUi.dp(this, 14);
            content.setPadding(pad, pad, pad, pad);
            content.setVisibility(android.view.View.GONE);

            // Logo + app name.
            android.widget.LinearLayout head = new android.widget.LinearLayout(this);
            head.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            head.setGravity(android.view.Gravity.CENTER_VERTICAL);
            android.widget.ImageView logo = new android.widget.ImageView(this);
            android.widget.LinearLayout.LayoutParams llp = new android.widget.LinearLayout.LayoutParams(
                    com.haligali.messenger.ui.modal.ModalUi.dp(this, 48),
                    com.haligali.messenger.ui.modal.ModalUi.dp(this, 48));
            llp.setMarginEnd(com.haligali.messenger.ui.modal.ModalUi.dp(this, 12));
            logo.setLayoutParams(llp);
            logo.setImageResource(R.mipmap.ic_launcher);
            head.addView(logo);
            android.widget.TextView appName = new android.widget.TextView(this);
            appName.setText(getApplicationInfo().loadLabel(getPackageManager()));
            appName.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
            appName.setTextAppearance(this, R.style.TextAppearance_HG_BodyStrong);
            head.addView(appName);
            content.addView(head);

            // Version.
            android.widget.TextView versionTv = new android.widget.TextView(this);
            android.widget.LinearLayout.LayoutParams vlp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            vlp.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 8);
            versionTv.setLayoutParams(vlp);
            versionTv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            versionTv.setTextAppearance(this, R.style.TextAppearance_HG_BodySmall);
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                versionTv.setText(com.haligali.messenger.util.Str.get(R.string.settings_version, pi.versionName, pi.versionCode));
            } catch (Throwable ignored) {}
            content.addView(versionTv);

            // Description.
            android.widget.TextView descTv = new android.widget.TextView(this);
            android.widget.LinearLayout.LayoutParams dlp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            dlp.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 8);
            descTv.setLayoutParams(dlp);
            descTv.setText(R.string.settings_about_desc);
            descTv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_secondary));
            descTv.setTextAppearance(this, R.style.TextAppearance_HG_BodySmall);
            content.addView(descTv);

            // Links.
            addAboutLink(content, getString(R.string.settings_about_link_site), "https://hydrachat.online");
            addAboutLink(content, getString(R.string.settings_about_link_telegram), "https://t.me/matatadmitry");
            addAboutLink(content, getString(R.string.settings_about_link_github), "https://github.com/HakunaMaruna/hydra-mobile-app");

            // Developer / team.
            android.widget.TextView devTv = new android.widget.TextView(this);
            android.widget.LinearLayout.LayoutParams devlp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            devlp.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 10);
            devTv.setLayoutParams(devlp);
            devTv.setText(getString(R.string.settings_about_developer));
            devTv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_primary));
            devTv.setTextAppearance(this, R.style.TextAppearance_HG_BodySmall);
            content.addView(devTv);

            android.widget.TextView joinTv = new android.widget.TextView(this);
            android.widget.LinearLayout.LayoutParams jlp = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            jlp.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 4);
            joinTv.setLayoutParams(jlp);
            joinTv.setText(getString(R.string.settings_about_join_team));
            joinTv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.hg_primary));
            joinTv.setTextAppearance(this, R.style.TextAppearance_HG_BodySmall);
            joinTv.setClickable(true);
            joinTv.setOnClickListener(v -> openUrl("https://t.me/matatadmitry"));
            content.addView(joinTv);

            // Licenses.
            android.widget.TextView licTv = new android.widget.TextView(this);
            android.widget.LinearLayout.LayoutParams llp2 = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            llp2.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 8);
            licTv.setLayoutParams(llp2);
            licTv.setText(getString(R.string.settings_about_licenses));
            licTv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.text_tertiary));
            licTv.setTextAppearance(this, R.style.TextAppearance_HG_Caption);
            content.addView(licTv);

            final boolean[] expanded = {false};
            row.setOnClickListener(v -> {
                expanded[0] = !expanded[0];
                if (expanded[0]) {
                    content.setVisibility(android.view.View.VISIBLE);
                    content.setAlpha(0f);
                    content.animate().alpha(1f).setDuration(220).start();
                    if (chevron != null) chevron.animate().rotation(180f).setDuration(220).start();
                } else {
                    content.animate().alpha(0f).setDuration(180).withEndAction(() -> content.setVisibility(android.view.View.GONE)).start();
                    if (chevron != null) chevron.animate().rotation(0f).setDuration(180).start();
                }
            });

            wrapper.addView(row);
            wrapper.addView(content);
            animateSettingsRow(wrapper, container.getChildCount());
            container.addView(wrapper, wlp);
        }
    }

    private void openUrl(String url) {
        try {
            startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)));
        } catch (Throwable t) {
            android.widget.Toast.makeText(this, url, android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    private void addAboutLink(android.widget.LinearLayout parent, String label, String url) {
        android.widget.TextView tv = new android.widget.TextView(this);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = com.haligali.messenger.ui.modal.ModalUi.dp(this, 6);
        tv.setLayoutParams(lp);
        tv.setText(label + "  " + url);
        tv.setTextColor(androidx.core.content.ContextCompat.getColor(this, R.color.hg_primary));
        tv.setTextAppearance(this, R.style.TextAppearance_HG_BodySmall);
        tv.setClickable(true);
        tv.setOnClickListener(v -> openUrl(url));
        parent.addView(tv);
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

    // ======= Notification Settings =======

    private void setupNotificationSettings() {
        // Status row - opens system notification settings
        View statusRow = findViewById(R.id.notifyStatusRow);
        if (statusRow != null) {
            statusRow.setOnClickListener(v -> openSystemNotificationSettings());
            updateNotificationStatus();
        }

        // Preview toggle
        SwitchCompat previewSwitch = findViewById(R.id.notifyPreviewSwitch);
        if (previewSwitch != null) {
            styleSwitch(previewSwitch);
            previewSwitch.setChecked(NotificationPrefs.isPreviewEnabled(this));
            previewSwitch.setOnCheckedChangeListener((btn, checked) ->
                    NotificationPrefs.setPreviewEnabled(this, checked));
        }

        // LED toggle (hide on Android 8+ where LED is controlled by system channel settings)
        View ledRow = findViewById(R.id.notifyLedRow);
        SwitchCompat ledSwitch = findViewById(R.id.notifyLedSwitch);
        if (ledRow != null && ledSwitch != null) {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                // On Android 8+, LED is controlled by system channel - hide this row
                ledRow.setVisibility(android.view.View.GONE);
            } else {
                styleSwitch(ledSwitch);
                ledSwitch.setChecked(NotificationPrefs.isLedEnabled(this));
                ledSwitch.setOnCheckedChangeListener((btn, checked) ->
                        NotificationPrefs.setLedEnabled(this, checked));
            }
        }

        // Muted chats row
        View mutedRow = findViewById(R.id.notifyMutedRow);
        TextView mutedHint = findViewById(R.id.notifyMutedHint);
        if (mutedRow != null) {
            mutedRow.setOnClickListener(v -> showMutedChatsDialog());
            updateMutedChatsCount(mutedHint);
        }
    }

    private void updateNotificationStatus() {
        android.widget.ImageView icon = findViewById(R.id.notifyStatusIcon);
        TextView title = findViewById(R.id.notifyStatusTitle);
        TextView hint = findViewById(R.id.notifyStatusHint);
        if (icon == null || title == null || hint == null) return;

        boolean enabled = Notifier.canNotify(this);
        if (enabled) {
            icon.setColorFilter(ContextCompat.getColor(this, R.color.hg_success));
            title.setText(R.string.notify_settings_enabled);
        } else {
            icon.setColorFilter(ContextCompat.getColor(this, R.color.hg_danger));
            title.setText(R.string.notify_settings_disabled);
        }
        hint.setText(R.string.notify_settings_open_system_hint);
    }

    private void openSystemNotificationSettings() {
        Intent intent = new Intent();
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            intent.setAction(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            intent.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, getPackageName());
        } else {
            intent.setAction("android.settings.APP_NOTIFICATION_SETTINGS");
            intent.putExtra("app_package", getPackageName());
            intent.putExtra("app_uid", getApplicationInfo().uid);
        }
        try {
            startActivity(intent);
        } catch (Exception e) {
            // Fallback to general app settings
            Intent fallback = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            fallback.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(fallback);
        }
    }

    private void updateMutedChatsCount(TextView hint) {
        if (hint == null) return;
        int count = MuteStore.getMutedCount(this);
        if (count > 0) {
            hint.setText(getString(R.string.notify_settings_muted_chats_hint, count));
        } else {
            hint.setText(R.string.notify_settings_muted_chats_empty);
        }
    }

    private void showMutedChatsDialog() {
        java.util.List<String> mutedPeers = MuteStore.getMutedPeers(this);
        if (mutedPeers.isEmpty()) {
            Toast.makeText(this, R.string.notify_settings_muted_chats_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        // Show dialog with muted chats list
        String[] items = new String[mutedPeers.size()];
        for (int i = 0; i < mutedPeers.size(); i++) {
            items[i] = mutedPeers.get(i);
        }
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.notify_settings_muted_chats)
                .setItems(items, (dialog, which) -> {
                    // Clicking unmutes the chat
                    String peer = mutedPeers.get(which);
                    MuteStore.setMuted(this, peer, false);
                    Toast.makeText(this, R.string.chat_unmuted, Toast.LENGTH_SHORT).show();
                    updateMutedChatsCount(findViewById(R.id.notifyMutedHint));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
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
        if (findViewById(R.id.sectionPrivacy) != null && findViewById(R.id.sectionPrivacy).getVisibility() == View.VISIBLE) {
            refreshSecurityStatus();
        }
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

    /** Telegram-style emoji settings in Chat settings: Quick reaction and Large emoji. */
    private void bindEmojiSettings() {
        View quickRow = findViewById(R.id.quickReactionRow);
        TextView quickValue = findViewById(R.id.quickReactionValue);
        Runnable refreshQuick = () -> {
            if (quickValue != null) {
                quickValue.setText(com.haligali.messenger.util.ReactionPrefs.getQuickReaction(this));
            }
        };
        refreshQuick.run();
        if (quickRow != null) {
            quickRow.setOnClickListener(v -> ReactionPanel.showQuickReactionPicker(this, refreshQuick));
        }
        SwitchCompat largeEmoji = findViewById(R.id.largeEmojiSwitch);
        styleSwitch(largeEmoji);
        if (largeEmoji != null) {
            largeEmoji.setChecked(com.haligali.messenger.util.ReactionPrefs.isLargeEmoji(this));
            largeEmoji.setOnCheckedChangeListener((b, checked) ->
                    com.haligali.messenger.util.ReactionPrefs.setLargeEmoji(this, checked));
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

    private void showLanguageDialog() {
        View root = getLayoutInflater().inflate(R.layout.dialog_language, null, false);
        final String current = com.haligali.messenger.util.LanguagePrefs.currentTag(this);
        final String[] selected = {current};
        View ru = root.findViewById(R.id.langRu);
        View en = root.findViewById(R.id.langEn);
        View ruCheck = root.findViewById(R.id.langRuCheck);
        View enCheck = root.findViewById(R.id.langEnCheck);
        Runnable refresh = () -> {
            boolean ruOn = com.haligali.messenger.util.LanguagePrefs.TAG_RU.equals(selected[0]);
            ru.setBackgroundResource(ruOn
                    ? R.drawable.bg_modal_item_selected : R.drawable.bg_modal_item);
            en.setBackgroundResource(ruOn
                    ? R.drawable.bg_modal_item : R.drawable.bg_modal_item_selected);
            ruCheck.setVisibility(ruOn ? View.VISIBLE : View.GONE);
            enCheck.setVisibility(ruOn ? View.GONE : View.VISIBLE);
        };
        refresh.run();
        ru.setOnClickListener(v -> {
            selected[0] = com.haligali.messenger.util.LanguagePrefs.TAG_RU;
            refresh.run();
        });
        en.setOnClickListener(v -> {
            selected[0] = com.haligali.messenger.util.LanguagePrefs.TAG_EN;
            refresh.run();
        });

        final AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this).setView(root).create();
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
        }
        root.findViewById(R.id.languageClose).setOnClickListener(v -> dlg.dismiss());
        root.findViewById(R.id.languageCancel).setOnClickListener(v -> dlg.dismiss());
        root.findViewById(R.id.languageSave).setOnClickListener(v -> {
            dlg.dismiss();
            if (!selected[0].equals(current)) {
                com.haligali.messenger.util.LanguagePrefs.setLanguage(selected[0]);
            }
        });
        dlg.show();
        if (dlg.getWindow() != null) {
            int width = Math.min(com.haligali.messenger.ui.modal.ModalUi.dp(this, 320),
                    getResources().getDisplayMetrics().widthPixels
                            - com.haligali.messenger.ui.modal.ModalUi.dp(this, 48));
            dlg.getWindow().setLayout(width,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
        }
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
        updateNotificationStatus();
        updateMutedChatsCount(findViewById(R.id.notifyMutedHint));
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
    }

    private static final String PANEL_BASE = "https://panel.hydrachat.online";
    private String secEmail;
    private boolean secEmailVerified;
    private boolean secTotp;
    private int secBackupLeft;

    private void refreshSecurityStatus() {
        new Thread(() -> {
            XmppManager xm = XmppManager.get(this);
            String saved = xm.savedUsername();
            int at = saved.indexOf('@');
            String local = (at >= 0 ? saved.substring(0, at) : saved).trim();
            String pass = xm.savedPassword();
            com.haligali.messenger.util.AccountSecurityApi.Result r =
                    com.haligali.messenger.util.AccountSecurityApi.getSecurity(PANEL_BASE, local, pass);
            runOnUiThread(() -> {
                if (r != null && r.ok && r.json != null) {
                    secEmail = r.json.optString("email", null);
                    if (secEmail != null && secEmail.trim().isEmpty()) secEmail = null;
                    secEmailVerified = r.json.optBoolean("emailVerified", false);
                    secTotp = r.json.optBoolean("totpEnabled", false);
                    secBackupLeft = r.json.optInt("backupCodesLeft", 0);
                }
                applySecurityStatus();
            });
        }, "sec-status").start();
    }

    private void applySecurityStatus() {
        if (securityEmailState != null) {
            if (secEmail == null || secEmail.isEmpty()) {
                securityEmailState.setText(R.string.security_email_none);
            } else {
                String st = secEmailVerified ? getString(R.string.security_email_verified) : getString(R.string.security_email_unverified);
                securityEmailState.setText(secEmail + " — " + st);
            }
        }
        if (securityTotpState != null) {
            if (secTotp) {
                String t = getString(R.string.security_totp_on);
                if (secBackupLeft > 0) t = t + " • " + getString(R.string.security_backup_count, secBackupLeft);
                securityTotpState.setText(t);
            } else {
                securityTotpState.setText(R.string.security_totp_off);
            }
        }
        if (securityBackupRow != null) {
            securityBackupRow.setVisibility(secTotp ? View.VISIBLE : View.GONE);
        }
        if (securityBackupState != null && secBackupLeft > 0) {
            securityBackupState.setText(getString(R.string.security_backup_count, secBackupLeft));
        }
    }

    private String securityError(com.haligali.messenger.util.AccountSecurityApi.Result r) {
        if (r == null) return getString(R.string.security_network_error);
        if (r.status == 0) return getString(R.string.security_network_error);
        String e = r.error;
        if (e == null) e = "";
        switch (e) {
            case "invalid_current_password": return getString(R.string.security_invalid_current_password);
            case "weak_password": return getString(R.string.security_weak_password);
            case "same_password": return getString(R.string.security_same_password);
            case "rate_limited": return getString(R.string.security_rate_limited);
            case "bad_email": return getString(R.string.security_bad_email);
            case "email_unavailable": return getString(R.string.security_email_unavailable);
            case "invalid_code": return getString(R.string.security_invalid_code);
            case "already_enabled": return getString(R.string.security_already_enabled);
            case "totp_unavailable": return getString(R.string.security_totp_unavailable);
            case "not_setup": return getString(R.string.security_not_setup);
            case "not_enabled": return getString(R.string.security_not_enabled);
            case "invalid_confirmation": return getString(R.string.security_invalid_confirmation);
            default:
                if (r.status == 429) return getString(R.string.security_rate_limited);
                return e.isEmpty() ? getString(R.string.security_network_error) : e;
        }
    }

    private static boolean isStrongPassword(String p) {
        if (p == null) return false;
        if (p.length() < 8 || p.length() > 256) return false;
        boolean letter = false, digit = false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (Character.isISOControl(c)) return false;
            if (Character.isLetter(c)) letter = true;
            if (Character.isDigit(c)) digit = true;
        }
        return letter && digit;
    }

    private void showChangePasswordDialog() {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        android.widget.EditText cur = new android.widget.EditText(this);
        cur.setHint(R.string.security_current_password);
        cur.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        android.widget.EditText nw = new android.widget.EditText(this);
        nw.setHint(R.string.security_new_password);
        nw.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        android.widget.EditText cf = new android.widget.EditText(this);
        cf.setHint(R.string.security_confirm_password);
        cf.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        root.addView(cur); root.addView(nw); root.addView(cf);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_change_password)
                .setView(root)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String c = cur.getText() == null ? "" : cur.getText().toString();
                String n = nw.getText() == null ? "" : nw.getText().toString();
                String c2 = cf.getText() == null ? "" : cf.getText().toString();
                if (c.isEmpty() || n.isEmpty()) { android.widget.Toast.makeText(this, R.string.err_fields, android.widget.Toast.LENGTH_SHORT).show(); return; }
                if (!n.equals(c2)) { cf.setError(getString(R.string.err_password_match)); return; }
                if (!isStrongPassword(n)) { nw.setError(getString(R.string.security_weak_password)); return; }
                pos.setEnabled(false);
                new Thread(() -> {
                    XmppManager xm = XmppManager.get(this);
                    String saved = xm.savedUsername();
                    int a = saved.indexOf('@');
                    String local = (a >= 0 ? saved.substring(0, a) : saved).trim();
                    String pass = xm.savedPassword();
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.changePassword(PANEL_BASE, local, pass, c, n);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            xm.setSavedPassword(n);
                            dlg.dismiss();
                            android.widget.Toast.makeText(this, R.string.security_password_changed, android.widget.Toast.LENGTH_SHORT).show();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showEmailDialog() {
        android.widget.EditText emailField = new android.widget.EditText(this);
        emailField.setHint(R.string.security_email_hint);
        if (secEmail != null) emailField.setText(secEmail);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.addView(emailField);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_email_title)
                .setView(root)
                .setPositiveButton(R.string.security_email_send, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String email = emailField.getText() == null ? "" : emailField.getText().toString().trim();
                if (email.isEmpty() || !email.contains("@")) { emailField.setError(getString(R.string.security_bad_email)); return; }
                pos.setEnabled(false);
                new Thread(() -> {
                    XmppManager xm = XmppManager.get(this);
                    String saved = xm.savedUsername();
                    int a = saved.indexOf('@');
                    String local = (a >= 0 ? saved.substring(0, a) : saved).trim();
                    String pass = xm.savedPassword();
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.emailSend(PANEL_BASE, local, pass, email);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            dlg.dismiss();
                            android.widget.Toast.makeText(this, R.string.security_email_sent, android.widget.Toast.LENGTH_SHORT).show();
                            showEmailVerifyDialog();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showEmailVerifyDialog() {
        android.widget.EditText codeField = new android.widget.EditText(this);
        codeField.setHint(R.string.security_email_code);
        codeField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.addView(codeField);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_email_title)
                .setView(root)
                .setPositiveButton(R.string.security_email_verify, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String code = codeField.getText() == null ? "" : codeField.getText().toString().trim();
                if (code.isEmpty()) { codeField.setError(getString(R.string.err_fields)); return; }
                pos.setEnabled(false);
                new Thread(() -> {
                    XmppManager xm = XmppManager.get(this);
                    String saved = xm.savedUsername();
                    int a = saved.indexOf('@');
                    String local = (a >= 0 ? saved.substring(0, a) : saved).trim();
                    String pass = xm.savedPassword();
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.emailVerify(PANEL_BASE, local, pass, code);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            dlg.dismiss();
                            android.widget.Toast.makeText(this, R.string.security_email_verified_success, android.widget.Toast.LENGTH_SHORT).show();
                            refreshSecurityStatus();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showTotpDialog() {
        XmppManager xm = XmppManager.get(this);
        String saved = xm.savedUsername();
        int a = saved.indexOf('@');
        String local = (a >= 0 ? saved.substring(0, a) : saved).trim();
        String pass = xm.savedPassword();
        if (!secTotp) {
            // setup
            new Thread(() -> {
                com.haligali.messenger.util.AccountSecurityApi.Result r =
                        com.haligali.messenger.util.AccountSecurityApi.totpSetup(PANEL_BASE, local, pass);
                runOnUiThread(() -> {
                    if (r == null || !r.ok) {
                        android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                    String secret = r.json.optString("secret", "");
                    String url = r.json.optString("otpauthUrl", "");
                    showTotpSetupDialog(local, pass, secret, url);
                });
            }).start();
        } else {
            showTotpDisableDialog(local, pass);
        }
    }

    private void showTotpSetupDialog(final String local, final String pass, final String secret, final String url) {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        android.widget.ImageView qr = new android.widget.ImageView(this);
        android.graphics.Bitmap bmp = com.haligali.messenger.util.QrUtil.encode(url, 720);
        if (bmp != null) qr.setImageBitmap(bmp);
        root.addView(qr);
        android.widget.TextView sec = new android.widget.TextView(this);
        sec.setText(getString(R.string.security_totp_secret) + ": " + secret);
        sec.setTextIsSelectable(true);
        root.addView(sec);
        android.widget.EditText codeField = new android.widget.EditText(this);
        codeField.setHint(R.string.security_totp_enter_code);
        codeField.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        root.addView(codeField);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_totp_setup)
                .setView(root)
                .setPositiveButton(R.string.security_totp_enable, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String code = codeField.getText() == null ? "" : codeField.getText().toString().trim();
                if (code.isEmpty()) { codeField.setError(getString(R.string.err_fields)); return; }
                pos.setEnabled(false);
                new Thread(() -> {
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.totpEnable(PANEL_BASE, local, pass, code);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            dlg.dismiss();
                            java.util.List<String> codes = new java.util.ArrayList<>();
                            if (r.json != null && r.json.has("backupCodes")) {
                                try {
                                    org.json.JSONArray arr = r.json.getJSONArray("backupCodes");
                                    for (int i = 0; i < arr.length(); i++) codes.add(arr.getString(i));
                                } catch (org.json.JSONException ignored) {}
                            }
                            android.widget.Toast.makeText(this, R.string.security_totp_enabled_success, android.widget.Toast.LENGTH_SHORT).show();
                            showBackupCodesDialog(codes);
                            secTotp = true;
                            secBackupLeft = codes.size();
                            applySecurityStatus();
                            refreshSecurityStatus();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showTotpDisableDialog(final String local, final String pass) {
        android.widget.EditText pwdField = new android.widget.EditText(this);
        pwdField.setHint(R.string.security_totp_disable_password);
        pwdField.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        android.widget.EditText codeField = new android.widget.EditText(this);
        codeField.setHint(R.string.security_totp_disable_code);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.addView(pwdField); root.addView(codeField);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_totp_disable)
                .setView(root)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String p = pwdField.getText() == null ? "" : pwdField.getText().toString();
                String c = codeField.getText() == null ? "" : codeField.getText().toString().trim();
                pos.setEnabled(false);
                new Thread(() -> {
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.totpDisable(PANEL_BASE, local, pass, p, c);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            dlg.dismiss();
                            android.widget.Toast.makeText(this, R.string.security_totp_disabled_success, android.widget.Toast.LENGTH_SHORT).show();
                            secTotp = false;
                            secBackupLeft = 0;
                            applySecurityStatus();
                            refreshSecurityStatus();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showRegenerateBackupCodesDialog() {
        android.widget.EditText pwdField = new android.widget.EditText(this);
        pwdField.setHint(R.string.security_current_password);
        pwdField.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.addView(pwdField);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_totp_regenerate)
                .setMessage(R.string.security_totp_regenerate_confirm)
                .setView(root)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                String p = pwdField.getText() == null ? "" : pwdField.getText().toString();
                if (p.isEmpty()) { pwdField.setError(getString(R.string.err_fields)); return; }
                pos.setEnabled(false);
                XmppManager xm = XmppManager.get(this);
                String saved = xm.savedUsername();
                int a = saved.indexOf('@');
                String local = (a >= 0 ? saved.substring(0, a) : saved).trim();
                String pass = xm.savedPassword();
                new Thread(() -> {
                    com.haligali.messenger.util.AccountSecurityApi.Result r =
                            com.haligali.messenger.util.AccountSecurityApi.backupCodesRegenerate(PANEL_BASE, local, pass, p);
                    runOnUiThread(() -> {
                        pos.setEnabled(true);
                        if (r != null && r.ok) {
                            dlg.dismiss();
                            java.util.List<String> codes = new java.util.ArrayList<>();
                            if (r.json != null && r.json.has("backupCodes")) {
                                try {
                                    org.json.JSONArray arr = r.json.getJSONArray("backupCodes");
                                    for (int i = 0; i < arr.length(); i++) codes.add(arr.getString(i));
                                } catch (org.json.JSONException ignored) {}
                            }
                            showBackupCodesDialog(codes);
                            secBackupLeft = codes.size();
                            applySecurityStatus();
                            refreshSecurityStatus();
                        } else {
                            android.widget.Toast.makeText(this, securityError(r), android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                }).start();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }

    private void showBackupCodesDialog(java.util.List<String> codes) {
        StringBuilder sb = new StringBuilder();
        for (String c : codes) sb.append(c).append("\n");
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(sb.toString().trim());
        tv.setTextIsSelectable(true);
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int)(16 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);
        root.addView(tv);
        androidx.appcompat.app.AlertDialog dlg = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.security_totp_backup_title)
                .setView(root)
                .setPositiveButton(R.string.security_totp_backup_copy, null)
                .setNegativeButton(android.R.string.ok, null)
                .create();
        dlg.setOnShowListener(d -> {
            android.widget.Button pos = dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
            pos.setOnClickListener(v -> {
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                android.content.ClipData clip = android.content.ClipData.newPlainText("backup codes", sb.toString().trim());
                if (cm != null) cm.setPrimaryClip(clip);
                android.widget.Toast.makeText(this, R.string.security_totp_backup_copied, android.widget.Toast.LENGTH_SHORT).show();
            });
        });
        com.haligali.messenger.ui.modal.AppDialogs.showStyled(dlg);
    }
}
