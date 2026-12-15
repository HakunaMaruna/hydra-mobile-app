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
public class ProfileSettingsActivity extends AppCompatActivity {

    private ImageView photoPreview;
    private TextView photoState;
    private TextView photoRemove;
    private View photoRemoveDivider;
    private TextView photoAudienceValue;
    private TextView onlineAudienceValue;
    private TextView blockedInfo;

    private final ActivityResultLauncher<String> pickImage =
            registerForActivityResult(new ActivityResultContracts.GetContent(), uri -> {
                if (uri != null) onPhotoPicked(uri);
            });

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile_settings);

        findViewById(R.id.back).setOnClickListener(v -> finish());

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

        findViewById(R.id.photoAudienceRow).setOnClickListener(v -> showAudiencePicker(true));
        findViewById(R.id.onlineAudienceRow).setOnClickListener(v -> showAudiencePicker(false));
        findViewById(R.id.blockedRow).setOnClickListener(v ->
                startActivity(new Intent(this, BlockedUsersActivity.class)));

        SwitchCompat receipts = findViewById(R.id.receiptsSwitch);
        styleSwitch(receipts);
        receipts.setChecked(PrivacyPrefs.isReadReceiptsOn(this));
        receipts.setOnCheckedChangeListener((b, checked) -> PrivacyPrefs.setReadReceiptsOn(this, checked));

        SwitchCompat typing = findViewById(R.id.typingSwitch);
        styleSwitch(typing);
        typing.setChecked(PrivacyPrefs.isTypingOn(this));
        typing.setOnCheckedChangeListener((b, checked) -> PrivacyPrefs.setTypingOn(this, checked));

        findViewById(R.id.logoutRow).setOnClickListener(v -> confirmLogout());

        refreshAll();
    }

    @Override protected void onResume() {
        super.onResume();
        refreshBlockedInfo();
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
    }

    private void refreshPhoto() {
        android.graphics.Bitmap bmp = ProfilePhoto.load(this);
        boolean has = bmp != null;
        if (has) photoPreview.setImageBitmap(bmp);
        else photoPreview.setImageResource(R.drawable.avatar_bg);
        photoRemove.setVisibility(has ? View.VISIBLE : View.GONE);
        photoRemoveDivider.setVisibility(has ? View.VISIBLE : View.GONE);
        photoState.setText(has
                ? getString(PrivacyPrefs.isPhotoHidden(this) ? R.string.audience_nobody : R.string.audience_everybody)
                : "");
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
        boolean ok = ProfilePhoto.save(this, uri);
        if (ok) {
            // Own picks join the photo history (the server only ever sees
            // the current vCard photo; history lives on this device).
            try {
                byte[] jpeg = com.haligali.messenger.util.ProfilePhoto.readBytes(this);
                String ownJid = XmppManager.get(this).ownBareJid();
                if (jpeg != null && ownJid != null && !ownJid.isEmpty()) {
                    com.haligali.messenger.util.AvatarStore.recordHistory(this, ownJid, jpeg);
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
}
