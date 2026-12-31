package com.haligali.messenger.ui;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.Str;

public class ProfileActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";

    private boolean profileSelf;
    private String profileJid = "";
    private String profileFallbackTitle = "";

    private boolean animatedIn = false;

    /** Own photo/bio may change in ProfileSettings while this screen is paused. */
    @Override protected void onResume() {
        super.onResume();
        bindName();
        bindAbout();
        if (!animatedIn) {
            animatedIn = true;
            animateCards();
        }
        if (!profileSelf) {
            // Pull latest public profile (avatar + bio NOTE) in background.
            XmppManager.get(this).fetchAvatar(profileJid);
        } else {
            // Ensure own bio is published (idempotent) so contacts can see it.
            XmppManager.get(this).publishOwnProfileBio();
        }
        if (!profileSelf) return;
        ImageView photo = findViewById(R.id.avatarPhoto);
        TextView avatar = findViewById(R.id.avatar);
        if (photo == null || avatar == null) return;
        if (com.haligali.messenger.util.ProfilePhoto.setImage(photo, this)) {
            photo.setVisibility(View.VISIBLE);
            avatar.setVisibility(View.GONE);
        } else {
            photo.setVisibility(View.GONE);
            avatar.setVisibility(View.VISIBLE);
        }
    }

    private void bindName() {
        TextView nameView = findViewById(R.id.name);
        if (nameView == null) return;
        String name = profileSelf
                ? com.haligali.messenger.util.ProfilePrefs.displayName(this)
                : com.haligali.messenger.util.ProfileNameStore.get(this, profileJid);
        if (name == null || name.trim().isEmpty()) name = profileFallbackTitle;
        nameView.setText(name);
    }

    private void bindAbout() {
        View card = findViewById(R.id.aboutCard);
        TextView about = findViewById(R.id.aboutText);
        if (card == null || about == null) return;
        String text = profileSelf
                ? com.haligali.messenger.util.ProfilePrefs.about(this)
                : com.haligali.messenger.util.ProfileBioStore.get(this, profileJid);
        if (text == null) text = "";
        text = text.trim();
        if (text.isEmpty()) {
            card.setVisibility(View.GONE);
        } else {
            about.setText(text);
            card.setVisibility(View.VISIBLE);
        }
    }

    /**
     * Shows the right key owner: own fingerprint on the own profile, peer
     * device fingerprints on someone else's. Previously every profile showed
     * our own fingerprint, which could make a contact's key look "verified"
     * against the wrong value.
     */
    private void bindFingerprint() {
        final View card = findViewById(R.id.fingerprintCard);
        if (card == null) return;
        if (profileSelf) {
            String fp = null;
            try { fp = XmppManager.get(this).omemoFingerprint(); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("Profile", "own fingerprint failed: " + t); }
            if (fp == null || fp.isEmpty()) {
                card.setVisibility(View.GONE);
                return;
            }
            java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> own =
                    new java.util.ArrayList<>();
            own.add(new com.haligali.messenger.util.OmemoTrustStore.PeerDevice(
                    profileJid, 0, fp, "", com.haligali.messenger.util.OmemoTrustStore.STATE_VERIFIED));
            renderFingerprint(own, true);
            return;
        }

        final String target = profileJid;
        // Cached keys first so the card does not flash empty, then refresh from
        // the peer's published device list off the main thread.
        java.util.Map<Integer, String> noLive = new java.util.HashMap<>();
        final java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> cached =
                com.haligali.messenger.util.OmemoTrustStore.describe(this, target, noLive);
        if (cached.isEmpty()) card.setVisibility(View.GONE);
        else renderFingerprint(cached, false);

        final android.content.Context app = getApplicationContext();
        new Thread(() -> {
            java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> keys = null;
            try { keys = XmppManager.get(app).omemoPeerKeys(target); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("Profile", "peer keys failed: " + t); }
            final java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> result = keys;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!target.equals(profileJid)) return;
                if (result != null && !result.isEmpty()) {
                    renderFingerprint(result, false);
                } else if (cached.isEmpty()) {
                    card.setVisibility(View.GONE);
                }
            });
        }, "profile-peer-keys").start();
    }

    private void renderFingerprint(
            java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> keys,
            boolean self) {
        View card = findViewById(R.id.fingerprintCard);
        TextView f = findViewById(R.id.fingerprint);
        TextView status = findViewById(R.id.fingerprintStatus);
        TextView copy = findViewById(R.id.fingerprintCopy);
        if (card == null || f == null) return;
        if (keys == null || keys.isEmpty()) {
            card.setVisibility(View.GONE);
            return;
        }
        StringBuilder shown = new StringBuilder();
        StringBuilder raw = new StringBuilder();
        boolean changed = false;
        boolean allVerified = true;
        for (com.haligali.messenger.util.OmemoTrustStore.PeerDevice k : keys) {
            if (k == null || k.fingerprint == null || k.fingerprint.isEmpty()) continue;
            if (shown.length() > 0) shown.append("\n\n");
            if (!self && keys.size() > 1) {
                shown.append(getString(R.string.key_verification_device, k.deviceId)).append('\n');
            }
            shown.append(formatFingerprint(k.fingerprint));
            if (raw.length() > 0) raw.append('\n');
            raw.append(k.fingerprint);
            if (com.haligali.messenger.util.OmemoTrustStore.STATE_CHANGED.equals(k.state)) {
                changed = true;
            }
            if (!com.haligali.messenger.util.OmemoTrustStore.STATE_VERIFIED.equals(k.state)) {
                allVerified = false;
            }
        }
        if (shown.length() == 0) {
            card.setVisibility(View.GONE);
            return;
        }
        card.setVisibility(View.VISIBLE);
        f.setText(shown.toString());
        if (status != null) {
            if (self) {
                status.setText(R.string.encryption_ok);
            } else if (changed) {
                status.setText(R.string.key_verification_changed);
            } else if (allVerified) {
                status.setText(R.string.key_verification_verified);
            } else {
                status.setText(R.string.key_verification_unverified);
            }
        }
        final String rawText = raw.toString();
        if (copy != null) copy.setOnClickListener(v -> {
            android.content.ClipboardManager cm =
                    (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(android.content.ClipData.newPlainText("fingerprint", rawText));
            }
            Toast.makeText(this, R.string.fingerprint_copied, Toast.LENGTH_SHORT).show();
        });
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_profile);
        // Subtle entrance animation for the avatar (Telegram-style).
        View avatarFrame = findViewById(R.id.avatarFrame);
        if (avatarFrame != null) {
            avatarFrame.setAlpha(0f);
            avatarFrame.setScaleX(0.85f);
            avatarFrame.setScaleY(0.85f);
            avatarFrame.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(320).setInterpolator(new android.view.animation.OvershootInterpolator(1.1f)).start();
        }
        findViewById(R.id.back).setOnClickListener(v -> finish());

        String jid = getIntent().getStringExtra(EXTRA_JID);
        String title = getIntent().getStringExtra(EXTRA_TITLE);
        if (title == null || title.isEmpty()) title = XmppManager.displayName(jid);
        if (jid == null) jid = "";

        // A MUC room is not a user: never show the human profile (friends,
        // OMEMO, write/block/report, "my QR") for a conference JID — route
        // to the room screen instead. Guards every other entry point
        // (search, member lists, deep links) besides the chat header.
        if (jid.toLowerCase(java.util.Locale.ROOT).contains("@conference.")) {
            android.content.Intent i = new android.content.Intent(this, ChannelSettingsActivity.class);
            i.putExtra(ChannelSettingsActivity.EXTRA_JID, jid);
            i.putExtra(ChannelSettingsActivity.EXTRA_TITLE, title);
            startActivity(i);
            finish();
            return;
        }

        ((TextView) findViewById(R.id.name)).setText(title);
        TextView jidView = findViewById(R.id.jid);
        String atName = com.haligali.messenger.util.Usernames.atName(jid);
        final String shownAddress = atName.isEmpty() ? XmppManager.displayName(jid) : atName;
        jidView.setText(shownAddress);
        jidView.setOnClickListener(v -> {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            // Копируем отображаемый @name, а не сырой JID с внутренним доменом.
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("address", shownAddress));
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
        });

        String own = XmppManager.get(this).ownBareJid();
        boolean self = bare(own).equalsIgnoreCase(bare(jid));
        profileSelf = self;
        profileJid = jid;
        profileFallbackTitle = title;
        String customName = com.haligali.messenger.util.ProfileNameStore.get(this, jid);
        if (customName != null && !customName.trim().isEmpty()) {
            title = customName.trim();
            ((TextView) findViewById(R.id.name)).setText(title);
        }

        // Own profile: gear opens profile settings (photo, privacy, blocked,
        // logout). App settings stay behind the island Settings tab.
        View gear = findViewById(R.id.profileSettingsButton);
        if (gear != null) {
            gear.setVisibility(self ? View.VISIBLE : View.GONE);
            if (self) gear.setOnClickListener(v ->
                    startActivity(new Intent(this, ProfileSettingsActivity.class)));
        }
        if (self) {
            View badge = findViewById(R.id.avatarEditBadge);
            if (badge != null) badge.setVisibility(View.VISIBLE);
            View frame = findViewById(R.id.avatarFrame);
            if (frame != null) {
                frame.setClickable(true);
                frame.setFocusable(true);
                frame.setOnClickListener(v ->
                        startActivity(new Intent(this, ProfileSettingsActivity.class)));
            }
        }

        try { com.haligali.messenger.util.RoleStore.refreshAsync(this); } catch (Throwable ignored) {}
        TextView roleBadge = findViewById(R.id.roleBadge);
        if (roleBadge != null) {
            roleBadge.setVisibility(com.haligali.messenger.util.RoleStore.isModerator(this, jid)
                    ? View.VISIBLE : View.GONE);
        }
        View reportButton = findViewById(R.id.reportButton);
        if (reportButton != null) {
            reportButton.setVisibility(self ? View.GONE : View.VISIBLE);
            final String reportJid = jid;
            reportButton.setOnClickListener(v -> showReportDialog(reportJid));
        }

        // Block/unblock for human peers (bots are managed via reports).
        TextView blockButton = findViewById(R.id.blockButton);
        if (blockButton != null && !self && !com.haligali.messenger.util.Usernames.isBot(jid)) {
            final String blockJid = jid;
            blockButton.setVisibility(View.VISIBLE);
            updateBlockButton(blockButton, blockJid);
            blockButton.setOnClickListener(v -> {
                if (XmppManager.get(this).isBlockedPeer(blockJid)) {
                    XmppManager.get(this).unblockContact(blockJid);
                    Toast.makeText(this, R.string.user_unblocked_toast, Toast.LENGTH_SHORT).show();
                } else {
                    XmppManager.get(this).blockContact(blockJid);
                    Toast.makeText(this, R.string.user_blocked_toast, Toast.LENGTH_SHORT).show();
                }
                updateBlockButton(blockButton, blockJid);
            });
        }

        View phoneBook = findViewById(R.id.phoneBook);
        if (phoneBook != null) {
            if (self) {
                phoneBook.setVisibility(View.VISIBLE);
                phoneBook.setOnClickListener(v -> startActivity(new Intent(this, ContactsActivity.class)));
            } else {
                phoneBook.setVisibility(View.GONE);
            }
        }

        View qrButton = findViewById(R.id.qrButton);
        if (qrButton != null) {
            final String qrJid = jid;
            // The layout ships with the self label; a peer profile shows the
            // OTHER person's code, so "my QR code" read wrong there.
            if (!self && qrButton instanceof TextView) {
                ((TextView) qrButton).setText(R.string.profile_qr_peer);
            }
            qrButton.setOnClickListener(v -> showQrDialog(qrJid));
        }

        TextView avatar = findViewById(R.id.avatar);
        ImageView photo = findViewById(R.id.avatarPhoto);
        photo.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override public void getOutline(android.view.View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        photo.setClipToOutline(true);
        String letter = title.isEmpty() ? "?" : title.substring(0, 1).toUpperCase();
        avatar.setText(letter);
        // Your own profile shows the photo you picked in Settings, not a contact cache entry.
        android.graphics.Bitmap bmp = self
                ? com.haligali.messenger.util.ProfilePhoto.load(this)
                : AvatarStore.load(this, jid);
        if (bmp != null) {
            if (self) {
                byte[] gif = com.haligali.messenger.util.ProfilePhoto.loadGifBytes(this);
                if (gif != null) {
                    try { photo.setImageDrawable(new com.haligali.messenger.util.GifDrawable(gif)); }
                    catch (Throwable t) { photo.setImageBitmap(bmp); }
                } else photo.setImageBitmap(bmp);
            } else if (!AvatarStore.setImage(photo, this, jid)) {
                photo.setImageBitmap(bmp);
            }
            photo.setVisibility(android.view.View.VISIBLE);
            avatar.setVisibility(android.view.View.GONE);
        }
        // Another user's photo opens the fullscreen gallery (current photo
        // first, then their whole seen history). Own photo stays the edit
        // entry point into profile settings (wired above).
        if (!self && bmp != null) {
            final String photoJid = jid;
            View frame = findViewById(R.id.avatarFrame);
            View.OnClickListener openPhoto = v -> ProfilePhotoViewerActivity.start(this, photoJid);
            if (frame != null) {
                frame.setClickable(true);
                frame.setFocusable(true);
                frame.setOnClickListener(openPhoto);
            }
            photo.setOnClickListener(openPhoto);
        }

        TextView status = findViewById(R.id.status);
        String st = ChatStore.getStatus(jid);
        // Own card: we are connected right now unless privacy hides us, even
        // if no mirrored self-presence has been stored yet.
        if (self && !ChatStore.STATUS_ONLINE.equals(st)
                && XmppManager.get(this).isConnected()
                && !com.haligali.messenger.util.PrivacyPrefs.isOnlineHidden(this)) {
            st = ChatStore.STATUS_ONLINE;
        }
        String ownStatus = self ? com.haligali.messenger.util.ProfilePrefs.status(this)
                : ChatStore.getCustomStatus(jid);
        if (ownStatus != null && !ownStatus.trim().isEmpty()) {
            status.setText(ownStatus.trim());
        } else {
            status.setText(statusLabel(jid, st));
        }
        bindAbout();
        bindFingerprint();

        String finalJid = jid;
        String finalTitle = title;
        View addFriend = findViewById(R.id.addFriend);
        if (addFriend != null) {
            boolean friend = !self && com.haligali.messenger.util.FriendsStore.isFriend(this, jid);
            boolean requested = !self && com.haligali.messenger.util.FriendsStore.hasOutgoing(this, jid);
            if (self) {
                addFriend.setVisibility(View.GONE);
            } else if (friend) {
                addFriend.setVisibility(View.VISIBLE);
                addFriend.setEnabled(false);
                ((TextView) addFriend).setText(R.string.friend_already);
            } else if (requested) {
                // Already asked: keep the state visible instead of offering a duplicate.
                addFriend.setVisibility(View.VISIBLE);
                addFriend.setEnabled(false);
                ((TextView) addFriend).setText(R.string.friend_request_pending);
            } else {
                addFriend.setVisibility(View.VISIBLE);
                addFriend.setEnabled(true);
                ((TextView) addFriend).setText(R.string.add_friend);
                addFriend.setOnClickListener(v -> {
                    v.setEnabled(false);
                    if (com.haligali.messenger.util.FriendsStore.hasIncoming(this, finalJid)) {
                        // The other side already asked: adding back accepts the request.
                        XmppManager.get(this).acceptFriend(finalJid);
                        ((TextView) v).setText(R.string.friend_accepted);
                        android.widget.Toast.makeText(this, R.string.friend_accepted, android.widget.Toast.LENGTH_SHORT).show();
                        return;
                    }
                    XmppManager.get(this).requestFriend(finalJid);
                    ((TextView) v).setText(R.string.friend_request_pending);
                    android.widget.Toast.makeText(this, R.string.friend_request_sent, android.widget.Toast.LENGTH_SHORT).show();
                });
            }
        }
        View openChat = findViewById(R.id.openChat);
        if (self) {
            // No self-chat; logout lives in profile settings behind the gear.
            openChat.setVisibility(View.GONE);
        } else {
            openChat.setOnClickListener(v -> {
                if (finalJid == null || finalJid.isEmpty()) return;
                // No existence re-check here: this profile was opened from a
                // roster / message-author tap, which is authoritative — the
                // old userExists gate only produced "Пользователь не найден"
                // for members visibly present in the room. Open the 1:1
                // thread by bare JID directly (Telegram profile > Message).
                android.content.Intent i = new android.content.Intent(this, ChatKitChatActivity.class);
                i.putExtra(ChatActivity.EXTRA_PEER, finalJid);
                i.putExtra(ChatActivity.EXTRA_TITLE, finalTitle);
                startActivity(i);
                finish();
            });
        }
    }

    private void updateBlockButton(TextView button, String jid) {
        boolean blocked = XmppManager.get(this).isBlockedPeer(jid);
        button.setText(blocked ? R.string.unblock_user : R.string.block_user);
    }

    private void showReportDialog(String targetJid) {
        final String[] keys = {"spam", "abuse", "violence", "adult", "fraud", "other"};
        String[] reasons = getResources().getStringArray(R.array.report_reasons);
        android.widget.LinearLayout box = new android.widget.LinearLayout(this);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        android.widget.TextView note = new TextView(this);
        note.setText(R.string.report_note);
        note.setTextSize(13);
        box.addView(note);
        android.widget.RadioGroup group = new android.widget.RadioGroup(this);
        for (int i = 0; i < reasons.length; i++) {
            android.widget.RadioButton rb = new android.widget.RadioButton(this);
            rb.setId(View.generateViewId());
            rb.setText(reasons[i]);
            rb.setTag(keys[i]);
            if (i == 0) rb.setChecked(true);
            group.addView(rb);
        }
        box.addView(group);
        android.widget.EditText comment = new android.widget.EditText(this);
        comment.setHint(R.string.report_comment_hint);
        comment.setSingleLine(false);
        box.addView(comment);
        com.haligali.messenger.ui.modal.AppDialogs.builder(this)
                .setTitle(R.string.msg_report)
                .setView(box)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.report_send, (d, w) -> {
                    android.widget.RadioButton checked = findChecked(group);
                    String reason = checked != null && checked.getTag() != null
                            ? String.valueOf(checked.getTag()) : "other";
                    String room = targetJid != null && targetJid.contains("@conference.") ? targetJid : "";
                    XmppManager.get(this).reportTarget(targetJid, room, reason,
                            comment.getText() == null ? "" : comment.getText().toString().trim());
                    Toast.makeText(this, R.string.report_sent, Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    private static android.widget.RadioButton findChecked(android.widget.RadioGroup group) {
        int id = group.getCheckedRadioButtonId();
        return id == View.NO_ID ? null : group.findViewById(id);
    }

    private static String bare(String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        return slash >= 0 ? jid.substring(0, slash) : jid;
    }

    private void animateCards() {
        int delay = 120;
        int[] ids = {R.id.aboutCard, R.id.fingerprintCard, R.id.openChat, R.id.qrButton};
        for (int id : ids) {
            View v = findViewById(id);
            if (v != null && v.getVisibility() == View.VISIBLE) {
                v.setAlpha(0f);
                v.setTranslationY(16f);
                v.animate().alpha(1f).translationY(0f)
                        .setStartDelay(delay).setDuration(240)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator())
                        .start();
                delay += 70;
            }
        }
    }

    private String statusLabel(String jid, String st) {
        if (ChatStore.STATUS_ONLINE.equals(st)) return Str.get(R.string.status_online);
        if (ChatStore.STATUS_AWAY.equals(st)) return Str.get(R.string.status_away);
        if (!profileSelf) {
            long seen = com.haligali.messenger.util.LastSeenStore.lastSeen(this, jid);
            if (seen > 0) {
                CharSequence rel = android.text.format.DateUtils.getRelativeTimeSpanString(
                        seen, System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS);
                return getString(R.string.profile_last_seen, rel);
            }
        }
        return Str.get(R.string.status_offline);
    }

    private static String formatFingerprint(String fp) {
        if (fp == null) return "";
        String clean = fp.replaceAll("\\s+", "").replace(":", "");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < clean.length(); i++) {
            if (i > 0 && i % 4 == 0) sb.append(' ');
            if (i > 0 && i % 32 == 0) sb.append("\n");
            sb.append(clean.charAt(i));
        }
        return sb.toString().trim();
    }

    private void showQrDialog(String forJid) {
        String local = forJid == null ? "" : forJid.split("@")[0];
        if (local.isEmpty()) return;
        com.haligali.messenger.util.QrUtil.show(this, "@" + local,
                com.haligali.messenger.util.ChannelAddress.userLink(local));
    }
}
