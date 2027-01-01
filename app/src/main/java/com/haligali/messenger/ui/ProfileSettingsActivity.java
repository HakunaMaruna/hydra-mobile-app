package com.haligali.messenger.ui;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.util.PrivacyPrefs;
import com.haligali.messenger.util.ProfilePhoto;
import com.haligali.messenger.util.Usernames;

/**
 * Own-profile settings (gear on the profile screen): photo, username,
 * privacy audiences, device-local receipt/typing toggles, blocked users,
 * logout. App settings (theme, media, storage, updates) stay in
 * SettingsActivity behind the bottom island — the two screens must not
 * mix account/profile concerns with device/app concerns.
 */
public class ProfileSettingsActivity extends BaseActivity {

    private static final String PANEL_BASE = "https://panel.hydrachat.online";

    private ImageView photoPreview;
    private TextView photoState;
    private TextView photoRemove;
    private View photoRemoveDivider;
    private TextView photoAudienceValue;
    private TextView onlineAudienceValue;
    private TextView blockedInfo;
    private TextView nameValue;
    private TextView statusValue;
    private TextView aboutValue;
    private TextView phoneValue;
    private SwitchCompat phoneDiscoverySwitch;
    private SwitchCompat emailReceiveSwitch;
    private boolean emailReceiveBound;

    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) onPhotoPicked(uri);
            });

    /** Crop result (Telegram-style area picker) → saved as the own avatar. */
    private final ActivityResultLauncher<Intent> cropLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), res -> {
                if (res.getResultCode() != RESULT_OK || res.getData() == null) return;
                String path = res.getData().getStringExtra(AvatarCropActivity.EXTRA_OUT_PATH);
                if (path == null || path.isEmpty()) return;
                onPhotoPicked(Uri.fromFile(new java.io.File(path)));
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile_settings);

        findViewById(R.id.back).setOnClickListener(v -> finish());
        // Reserve room for the bottom island/navigation area dynamically instead
        // of the old hardcoded ScrollView bottom padding.
        BottomIsland.applyContentClearance(this, R.id.profileScroll);

        photoPreview = findViewById(R.id.photoPreview);
        photoPreview.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(android.view.View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        photoPreview.setClipToOutline(true);
        photoState = findViewById(R.id.photoState);
        photoRemove = findViewById(R.id.photoRemove);
        photoRemoveDivider = findViewById(R.id.photoRemoveDivider);

        findViewById(R.id.photoRow).setOnClickListener(v -> pickImage.launch("image/*"));
        photoRemove.setOnClickListener(v -> removePhoto());
        View photoHistoryRow = findViewById(R.id.photoHistoryRow);
        if (photoHistoryRow != null) photoHistoryRow.setOnClickListener(v -> openOwnAvatarHistory());

        String own = XmppManager.get(this).ownBareJid();
        TextView usernameValue = findViewById(R.id.usernameValue);
        String at = Usernames.atName(own);
        usernameValue.setText(at.isEmpty() ? own : at);
        final String ownCopy = own;
        findViewById(R.id.usernameRow).setOnClickListener(v -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("jid", ownCopy));
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
        });

        photoAudienceValue = findViewById(R.id.photoAudienceValue);
        onlineAudienceValue = findViewById(R.id.onlineAudienceValue);
        blockedInfo = findViewById(R.id.blockedInfo);
        aboutValue = findViewById(R.id.aboutValue);
        phoneValue = findViewById(R.id.phoneValue);
        phoneDiscoverySwitch = findViewById(R.id.phoneDiscoverySwitch);
        nameValue = findViewById(R.id.nameValue);
        statusValue = findViewById(R.id.statusValue);

        View nameRow = findViewById(R.id.nameRow);
        if (nameRow != null) nameRow.setOnClickListener(v -> showNameDialog());
        View statusRow = findViewById(R.id.statusRow);
        if (statusRow != null) statusRow.setOnClickListener(v -> showStatusDialog());

        findViewById(R.id.photoAudienceRow).setOnClickListener(v -> showAudiencePicker(true));
        findViewById(R.id.onlineAudienceRow).setOnClickListener(v -> showAudiencePicker(false));
        findViewById(R.id.blockedRow).setOnClickListener(v ->
                startActivity(new Intent(this, BlockedUsersActivity.class)));

        View aboutRow = findViewById(R.id.aboutRow);
        if (aboutRow != null) aboutRow.setOnClickListener(v -> showAboutDialog());
        View phoneRow = findViewById(R.id.phoneRow);
        if (phoneRow != null) phoneRow.setOnClickListener(v -> showPhoneDialog());
        View syncRow = findViewById(R.id.syncContactsRow);
        if (syncRow != null) syncRow.setOnClickListener(v -> openContactsSync());
        if (phoneDiscoverySwitch != null) {
            styleSwitch(phoneDiscoverySwitch);
            phoneDiscoverySwitch.setOnCheckedChangeListener((b, checked) -> onPhoneDiscoveryToggled(checked));
        }

        SwitchCompat receipts = findViewById(R.id.receiptsSwitch);
        styleSwitch(receipts);
        receipts.setChecked(PrivacyPrefs.isReadReceiptsOn(this));
        receipts.setOnCheckedChangeListener((b, checked) -> PrivacyPrefs.setReadReceiptsOn(this, checked));

        SwitchCompat typing = findViewById(R.id.typingSwitch);
        styleSwitch(typing);
        typing.setChecked(PrivacyPrefs.isTypingOn(this));
        typing.setOnCheckedChangeListener((b, checked) -> PrivacyPrefs.setTypingOn(this, checked));

        // Server-enforced: controls whether external mail is accepted for the
        // HyID mailbox at all (Postfix rejects disabled recipients).
        emailReceiveSwitch = findViewById(R.id.emailReceiveSwitch);
        styleSwitch(emailReceiveSwitch);
        emailReceiveSwitch.setChecked(true);
        emailReceiveSwitch.setOnCheckedChangeListener((b, checked) -> {
            if (emailReceiveBound) setEmailReceiveChecked(checked);
        });

        findViewById(R.id.logoutRow).setOnClickListener(v -> confirmLogout());

        refreshAll();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshBlockedInfo();
        refreshEmailReceive();
    }

    /** Load the server-side external-mail switch (default: allowed). */
    private void refreshEmailReceive() {
        final SwitchCompat sw = emailReceiveSwitch;
        if (sw == null) return;
        sw.setEnabled(false);
        new Thread(() -> {
            XmppManager xm = XmppManager.get(getApplicationContext());
            String saved = xm.savedUsername();
            int at = saved.indexOf('@');
            String local = (at >= 0 ? saved.substring(0, at) : saved).trim();
            String pass = xm.savedPassword();
            com.haligali.messenger.util.AccountSecurityApi.Result r =
                    com.haligali.messenger.util.AccountSecurityApi.getEmailReceive(PANEL_BASE, local, pass);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                boolean enabled = r.ok && r.json != null ? r.json.optBoolean("enabled", true) : true;
                emailReceiveBound = false;
                sw.setChecked(enabled);
                emailReceiveBound = true;
                sw.setEnabled(true);
            });
        }, "email-receive-get").start();
    }

    private void setEmailReceiveChecked(boolean enabled) {
        final SwitchCompat sw = emailReceiveSwitch;
        if (sw == null) return;
        sw.setEnabled(false);
        new Thread(() -> {
            XmppManager xm = XmppManager.get(getApplicationContext());
            String saved = xm.savedUsername();
            int at = saved.indexOf('@');
            String local = (at >= 0 ? saved.substring(0, at) : saved).trim();
            String pass = xm.savedPassword();
            com.haligali.messenger.util.AccountSecurityApi.Result r =
                    com.haligali.messenger.util.AccountSecurityApi.setEmailReceive(PANEL_BASE, local, pass, enabled);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                boolean effective = r.ok && r.json != null
                        ? r.json.optBoolean("enabled", enabled) : !enabled;
                emailReceiveBound = false;
                sw.setChecked(effective);
                emailReceiveBound = true;
                sw.setEnabled(true);
                if (!r.ok) Toast.makeText(this, R.string.privacy_email_error, Toast.LENGTH_SHORT).show();
            });
        }, "email-receive-set").start();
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

    private void refreshAll() {
        refreshPhoto();
        refreshAudiences();
        refreshBlockedInfo();
        refreshName();
        refreshStatus();
        refreshAbout();
        refreshPhone();
    }

    private void refreshName() {
        if (nameValue == null) return;
        String own = XmppManager.get(this).ownBareJid();
        String local = own == null ? "" : own.split("@")[0];
        String custom = com.haligali.messenger.util.ProfilePrefs.displayName(this);
        if (custom == null || custom.trim().isEmpty()) {
            nameValue.setText(local);
            nameValue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            nameValue.setText(custom.trim());
            nameValue.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        }
    }

    private void refreshStatus() {
        if (statusValue == null) return;
        String st = com.haligali.messenger.util.ProfilePrefs.status(this);
        if (st == null || st.trim().isEmpty()) {
            statusValue.setText(R.string.profile_status_empty);
            statusValue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            statusValue.setText(st.trim());
            statusValue.setTextColor(ContextCompat.getColor(this, R.color.hg_primary_text));
        }
    }

    private void showStatusDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(com.haligali.messenger.util.ProfilePrefs.status(this));
        input.setSelection(input.getText() == null ? 0 : input.getText().length());
        input.setHint(R.string.profile_status_hint);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(40)});
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.profile_status_title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String v = input.getText() == null ? "" : input.getText().toString();
                    com.haligali.messenger.util.ProfilePrefs.setStatus(this, v);
                    refreshStatus();
                    try { XmppManager.get(this).applyOnlinePrivacy(); } catch (Exception ignored) {}
                    Toast.makeText(this, R.string.profile_status_saved, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void showNameDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(com.haligali.messenger.util.ProfilePrefs.displayName(this));
        input.setSelection(input.getText() == null ? 0 : input.getText().length());
        input.setHint(R.string.profile_name_hint);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.profile_name_title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String v = input.getText() == null ? "" : input.getText().toString();
                    com.haligali.messenger.util.ProfilePrefs.setDisplayName(this, v);
                    com.haligali.messenger.util.ProfileNameStore.setSelfJid(XmppManager.get(this).ownBareJid());
                    refreshName();
                    XmppManager.get(this).publishOwnProfileBio();
                    Toast.makeText(this, R.string.profile_name_saved, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private void refreshPhoto() {
        byte[] gif = ProfilePhoto.loadGifBytes(this);
        android.graphics.Bitmap bmp = ProfilePhoto.load(this);
        boolean has = gif != null || bmp != null;
        if (gif != null) {
            try { photoPreview.setImageDrawable(new com.haligali.messenger.util.GifDrawable(gif)); }
            catch (Exception t) { if (bmp != null) photoPreview.setImageBitmap(bmp); }
        } else if (bmp != null) photoPreview.setImageBitmap(bmp);
        else photoPreview.setImageResource(R.drawable.avatar_bg);
        photoRemove.setVisibility(has ? View.VISIBLE : View.GONE);
        photoRemoveDivider.setVisibility(has ? View.VISIBLE : View.GONE);
        photoState.setText(has
                ? getString(PrivacyPrefs.isPhotoHidden(this) ? R.string.audience_nobody : R.string.audience_everybody)
                : "");
        syncOwnAvatarToStore();
    }

    /** Keeps the own-avatar cache/history in sync with the local profile photo. */
    private void syncOwnAvatarToStore() {
        try {
            String ownJid = XmppManager.get(this).ownBareJid();
            byte[] bytes = ProfilePhoto.readBytes(this);
            if (ownJid != null && !ownJid.isEmpty()) {
                if (bytes != null && bytes.length > 0) {
                    com.haligali.messenger.util.AvatarStore.save(this, ownJid, bytes);
                } else {
                    // Keep the history gallery, but drop the current avatar so
                    // comments/groups don't keep showing a removed photo.
                    com.haligali.messenger.util.AvatarStore.delete(this, ownJid);
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("AVATAR", "own avatar sync failed: " + t);
        }
    }

    /** Opens the gallery of every avatar this user has ever set (own JID). */
    private void openOwnAvatarHistory() {
        String ownJid = XmppManager.get(this).ownBareJid();
        if (ownJid == null || ownJid.isEmpty()) return;
        syncOwnAvatarToStore();
        java.util.List<java.io.File> items =
                com.haligali.messenger.util.AvatarStore.history(this, ownJid);
        if (items == null || items.isEmpty()) {
            Toast.makeText(this, R.string.avatar_history_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        ProfilePhotoViewerActivity.start(this, ownJid, getString(R.string.avatar_history_title));
    }

    private void refreshAudiences() {
        photoAudienceValue.setText(getString(PrivacyPrefs.isPhotoHidden(this)
                ? R.string.audience_nobody : R.string.audience_everybody));
        onlineAudienceValue.setText(getString(PrivacyPrefs.isOnlineHidden(this)
                ? R.string.audience_nobody : R.string.audience_everybody));
    }

    private void refreshBlockedInfo() {
        if (blockedInfo == null) return;
        int n = com.haligali.messenger.util.BlockedStore.list(this).size();
        blockedInfo.setText(n > 0 ? String.valueOf(n) : getString(R.string.privacy_blocked_empty));
        blockedInfo.setVisibility(View.VISIBLE);
    }

    private void showAudiencePicker(final boolean isPhoto) {
        final int current = isPhoto
                ? PrivacyPrefs.photoAudience(this) : PrivacyPrefs.onlineAudience(this);
        CharSequence[] labels = {
                getString(R.string.audience_everybody),
                getString(R.string.audience_nobody)};
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(isPhoto ? R.string.privacy_photo_title : R.string.privacy_online_title)
                .setSingleChoiceItems(labels, current, (dialog, which) -> {
                    dialog.dismiss();
                    applyAudience(isPhoto, which);
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void applyAudience(boolean isPhoto, int audience) {
        if (isPhoto) {
            PrivacyPrefs.setPhotoAudience(this, audience);
            // Server-enforced: Nobody clears the published vCard photo now;
            // Everybody republishes the local photo immediately.
            if (audience == PrivacyPrefs.AUDIENCE_NOBODY) {
                XmppManager.get(this).clearPublishedAvatar();
            } else {
                XmppManager.get(this).publishAvatar();
            }
        } else {
            PrivacyPrefs.setOnlineAudience(this, audience);
            XmppManager.get(this).applyOnlinePrivacy();
        }
        refreshAll();
    }

    private void onPhotoPicked(Uri uri) {
        // Animated GIF avatars are installed as-is (Telegram-style animated
        // profile photo); static photos open the crop area picker first.
        byte[] picked = readPickedBytes(uri);
        if (picked != null && com.haligali.messenger.util.AvatarStore.isGifBytes(picked)) {
            boolean gifOk = ProfilePhoto.saveGif(this, picked);
            if (gifOk) {
                try {
                    String ownJid = XmppManager.get(this).ownBareJid();
                    if (ownJid != null && !ownJid.isEmpty()) {
                        com.haligali.messenger.util.AvatarStore.saveGif(this, ownJid, picked);
                    }
                } catch (Throwable t) {}
            }
            refreshPhoto();
            if (gifOk) {
                try { XmppManager.get(this).publishAvatar(); } catch (Exception ignored) {}
                Toast.makeText(this, R.string.avatar_gif_saved, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, R.string.photo_failed, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        // Only launch the cropper once: its output arrives from cache as a
        // plain JPEG and falls through to the save path below.
        if (!isCroppedOutput(uri)) {
            try {
                Intent crop = new Intent(this, AvatarCropActivity.class);
                crop.putExtra(AvatarCropActivity.EXTRA_URI, uri.toString());
                cropLauncher.launch(crop);
                return;
            } catch (Exception ignored) {}
        }
        boolean ok = ProfilePhoto.save(this, uri);
        if (ok) {
            // Own picks join the photo history (the server only ever sees
            // the current vCard photo; history lives on this device).
            try {
                byte[] jpeg = com.haligali.messenger.util.ProfilePhoto.readBytes(this);
                String ownJid = XmppManager.get(this).ownBareJid();
                if (jpeg != null && ownJid != null && !ownJid.isEmpty()) {
                    com.haligali.messenger.util.AvatarStore.recordHistory(this, ownJid, jpeg);
                    com.haligali.messenger.util.AvatarStore.save(this, ownJid, jpeg);
                }
            } catch (Throwable ignored) {}
        }
        refreshPhoto();
        if (ok) {
            // publishAvatar() respects the photo audience: with Nobody the
            // photo stays on this device only and the server copy is cleared.
            try { XmppManager.get(this).publishAvatar(); } catch (Throwable ignored) {}
        }
        Toast.makeText(this, ok ? R.string.photo_saved : R.string.photo_failed, Toast.LENGTH_SHORT).show();
    }

    private static boolean isCroppedOutput(Uri uri) {
        try {
            String p = uri == null ? "" : uri.getPath();
            return p != null && p.contains("/avatar_crop/");
        } catch (Throwable t) { return false; }
    }

    private byte[] readPickedBytes(Uri uri) {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 20 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable t) { return null; }
    }

    private void removePhoto() {
        ProfilePhoto.clear(this);
        try { XmppManager.get(this).clearPublishedAvatar(); } catch (Throwable ignored) {}
        refreshPhoto();
        Toast.makeText(this, R.string.profile_photo_removed, Toast.LENGTH_SHORT).show();
    }

    private void confirmLogout() {
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.profile_logout)
                .setMessage(R.string.profile_logout_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.profile_logout, (d, w) -> {
                    XmppManager.get(this).logout();
                    Intent i = new Intent(this, LoginActivity.class);
                    i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
                    startActivity(i);
                    finish();
                })
                .show();
    }

    private void refreshAbout() {
        if (aboutValue == null) return;
        String about = com.haligali.messenger.util.ProfilePrefs.about(this);
        if (about == null || about.trim().isEmpty()) {
            aboutValue.setText(R.string.profile_about_empty);
            aboutValue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            aboutValue.setText(about.trim());
            aboutValue.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        }
    }

    private void refreshPhone() {
        if (phoneValue == null) return;
        String phone = com.haligali.messenger.util.ProfilePrefs.phone(this);
        if (phone == null || phone.trim().isEmpty()) {
            phoneValue.setText(R.string.profile_phone_add);
            phoneValue.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        } else {
            phoneValue.setText(com.haligali.messenger.util.ProfilePrefs.maskedPhone(phone));
            phoneValue.setTextColor(ContextCompat.getColor(this, R.color.text_primary));
        }
        if (phoneDiscoverySwitch != null) {
            boolean enabled = com.haligali.messenger.util.ProfilePrefs.isPhoneDiscoveryEnabled(this);
            phoneDiscoverySwitch.setOnCheckedChangeListener(null);
            phoneDiscoverySwitch.setChecked(enabled);
            phoneDiscoverySwitch.setEnabled(phone != null && !phone.trim().isEmpty());
            phoneDiscoverySwitch.setAlpha(phoneDiscoverySwitch.isEnabled() ? 1f : 0.5f);
            phoneDiscoverySwitch.setOnCheckedChangeListener((b, checked) -> onPhoneDiscoveryToggled(checked));
        }
    }

    private void showAboutDialog() {
        final android.widget.EditText input = new android.widget.EditText(this);
        input.setText(com.haligali.messenger.util.ProfilePrefs.about(this));
        input.setSelection(input.getText() == null ? 0 : input.getText().length());
        input.setHint(R.string.profile_about_hint);
        input.setMinLines(2);
        input.setMaxLines(5);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(280)});
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        android.widget.FrameLayout box = new android.widget.FrameLayout(this);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(input);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.profile_about_title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String v = input.getText() == null ? "" : input.getText().toString().trim();
                    com.haligali.messenger.util.ProfilePrefs.setAbout(this, v);
                    refreshAbout();
                    XmppManager.get(this).publishOwnProfileBio();
                })
                .show();
    }

    private void showPhoneDialog() {
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);

        final android.widget.EditText input = new android.widget.EditText(this);
        input.setHint("+79991234567");
        input.setInputType(android.text.InputType.TYPE_CLASS_PHONE);
        input.setText(com.haligali.messenger.util.ProfilePrefs.phone(this));
        input.setSelection(input.getText() == null ? 0 : input.getText().length());
        box.addView(input);

        TextView note = new TextView(this);
        note.setText(R.string.profile_phone_privacy_text);
        note.setTextSize(13);
        note.setTextColor(ContextCompat.getColor(this, R.color.text_secondary));
        note.setPadding(0, pad / 2, 0, 0);
        box.addView(note);

        androidx.appcompat.app.AlertDialog.Builder b = com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.profile_phone_title)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String raw = input.getText() == null ? "" : input.getText().toString().trim();
                    String norm = com.haligali.messenger.util.ProfilePrefs.normalizePhone(raw);
                    String oldPhone = com.haligali.messenger.util.ProfilePrefs.phone(this);
                    if (raw.isEmpty()) {
                        forgetPhoneOnServer(oldPhone);
                        com.haligali.messenger.util.ProfilePrefs.clearPhone(this);
                        refreshPhone();
                        Toast.makeText(this, R.string.profile_phone_removed, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (norm.isEmpty()) {
                        Toast.makeText(this, R.string.profile_phone_invalid, Toast.LENGTH_LONG).show();
                        return;
                    }
                    String oldNorm = com.haligali.messenger.util.ProfilePrefs.normalizePhone(oldPhone);
                    if (!oldNorm.isEmpty() && !oldNorm.equals(norm)) {
                        // Old hash must not stay enrolled on the matching service.
                        forgetPhoneOnServer(oldNorm);
                    }
                    com.haligali.messenger.util.ProfilePrefs.setPhone(this, norm);
                    refreshPhone();
                    Toast.makeText(this, R.string.profile_phone_saved, Toast.LENGTH_SHORT).show();
                });
        if (!com.haligali.messenger.util.ProfilePrefs.phone(this).isEmpty()) {
            b.setNeutralButton(R.string.profile_phone_remove, (d, w) -> {
                forgetPhoneOnServer(com.haligali.messenger.util.ProfilePrefs.phone(this));
                com.haligali.messenger.util.ProfilePrefs.clearPhone(this);
                refreshPhone();
                Toast.makeText(this, R.string.profile_phone_removed, Toast.LENGTH_SHORT).show();
            });
        }
        b.show();
    }

    /** Remove hashed enrollment from the matching service when user removes the number or opts out. */
    private void forgetPhoneOnServer(String phone) {
        if (phone == null || phone.trim().isEmpty()) return;
        try {
            com.haligali.messenger.util.PhoneContactsMatcher.forgetAsync(
                    XmppManager.get(this).ownBareJid(), phone);
        } catch (Exception e) {
            com.haligali.messenger.util.DiagLog.w("PHONEBOOK", "forget request failed", e);
        }
    }

    private void onPhoneDiscoveryToggled(boolean checked) {
        String phone = com.haligali.messenger.util.ProfilePrefs.phone(this);
        if (checked && (phone == null || phone.trim().isEmpty())) {
            if (phoneDiscoverySwitch != null) phoneDiscoverySwitch.setChecked(false);
            Toast.makeText(this, R.string.contacts_sync_no_phone, Toast.LENGTH_LONG).show();
            return;
        }
        if (checked) {
            // Ask for contacts permission before enabling discovery.
            if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.READ_CONTACTS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (phoneDiscoverySwitch != null) phoneDiscoverySwitch.setChecked(false);
                pendingEnableDiscovery = true;
                requestPermissions(new String[]{android.Manifest.permission.READ_CONTACTS}, REQ_CONTACTS);
                return;
            }
        }
        com.haligali.messenger.util.ProfilePrefs.setPhoneDiscoveryEnabled(this, checked);
        if (!checked) {
            forgetPhoneOnServer(phone);
        }
        refreshPhone();
        if (checked) {
            openContactsSync();
        }
    }

    private boolean pendingEnableDiscovery = false;
    private static final int REQ_CONTACTS = 7101;

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CONTACTS) {
            boolean granted = grantResults != null && grantResults.length > 0
                    && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted && pendingEnableDiscovery) {
                com.haligali.messenger.util.ProfilePrefs.setPhoneDiscoveryEnabled(this, true);
                refreshPhone();
                openContactsSync();
            } else if (!granted) {
                Toast.makeText(this, R.string.contacts_sync_permission, Toast.LENGTH_LONG).show();
                refreshPhone();
            }
            pendingEnableDiscovery = false;
        }
    }

    private void openContactsSync() {
        String phone = com.haligali.messenger.util.ProfilePrefs.phone(this);
        if (phone == null || phone.trim().isEmpty()) {
            Toast.makeText(this, R.string.contacts_sync_no_phone, Toast.LENGTH_LONG).show();
            return;
        }
        startActivity(new Intent(this, ContactsActivity.class).putExtra(ContactsActivity.EXTRA_PHONE_SYNC, true));
    }
}
