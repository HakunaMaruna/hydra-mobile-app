package com.haligali.messenger.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChannelAddress;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.MuteStore;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-style profile page for a channel or group: identity, description,
 * public link, notification switch, members shortcut and shared media tabs.
 * The gear in the header opens the management screen for owners/admins.
 */
public class RoomProfileActivity extends BaseActivity {
    public static final String EXTRA_JID = "jid";
    public static final String EXTRA_TITLE = "title";

    private String roomJid;
    private String title;
    private boolean isGroup;
    private XmppManager xmpp;

    private ImageView avatarPhoto;
    private TextView avatarLetter;
    private TextView roomName;
    private TextView roomTypeInfo;
    private View descriptionCard;
    private TextView roomDescription;
    private View addressRow;
    private TextView roomAddress;
    private View notifyRow;
    private ImageView notifyIcon;
    private TextView notifySubtitle;
    private View membersRow;
    private TextView membersRowTitle;
    private TextView membersRowSubtitle;
    private View settingsRow;
    private View statsRow;
    private TextView settingsRowTitle;
    private RoomSharedMediaController mediaController;

    private int memberCount = -1;
    private boolean isManager;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_room_profile);
        ChatStore.init(this);
        xmpp = XmppManager.get(this);

        roomJid = getIntent() != null ? getIntent().getStringExtra(EXTRA_JID) : null;
        if (roomJid == null) roomJid = "";
        title = getIntent() != null ? getIntent().getStringExtra(EXTRA_TITLE) : null;
        if (title == null || title.isEmpty()) title = XmppManager.displayName(roomJid);
        title = XmppManager.cleanRoomDisplayName(title);
        isGroup = ChatStore.typeOf(roomJid) == ChatType.GROUP;

        findViewById(R.id.back).setOnClickListener(v -> finish());

        avatarPhoto = findViewById(R.id.avatarPhoto);
        avatarLetter = findViewById(R.id.avatar);
        ViewOutlineProviderCompat.oval(avatarPhoto);
        roomName = findViewById(R.id.roomName);
        roomTypeInfo = findViewById(R.id.roomTypeInfo);
        descriptionCard = findViewById(R.id.descriptionCard);
        roomDescription = findViewById(R.id.roomDescription);
        addressRow = findViewById(R.id.addressRow);
        roomAddress = findViewById(R.id.roomAddress);
        notifyRow = findViewById(R.id.notifyRow);
        notifyIcon = findViewById(R.id.notifyIcon);
        notifySubtitle = findViewById(R.id.notifySubtitle);
        membersRow = findViewById(R.id.membersRow);
        membersRowTitle = findViewById(R.id.membersRowTitle);
        membersRowSubtitle = findViewById(R.id.membersRowSubtitle);
        settingsRow = findViewById(R.id.settingsRow);
        statsRow = findViewById(R.id.statsRow);
        settingsRowTitle = findViewById(R.id.settingsRowTitle);

        roomName.setText(title);
        bindAvatar();
        bindDescription();
        bindAddress();
        bindNotifications();

        View edit = findViewById(R.id.editButton);
        edit.setOnClickListener(v -> openSettings());

        notifyRow.setOnClickListener(v -> MuteDialog.show(this, roomJid, this::bindNotifications));
        membersRow.setOnClickListener(v -> {
            Intent i = new Intent(this, RoomMembersActivity.class);
            i.putExtra(RoomMembersActivity.EXTRA_ROOM, roomJid);
            startActivity(i);
        });
        settingsRow.setOnClickListener(v -> openSettings());
        statsRow.setOnClickListener(v -> {
            Intent i = new Intent(this, ChannelStatsActivity.class);
            i.putExtra(ChannelStatsActivity.EXTRA_JID, roomJid);
            i.putExtra(ChannelStatsActivity.EXTRA_TITLE, title);
            i.putExtra(ChannelStatsActivity.EXTRA_MEMBER_COUNT, memberCount);
            startActivity(i);
        });

        membersRowTitle.setText(isGroup ? R.string.group_members_title : R.string.room_members_title_subscribers);
        settingsRowTitle.setText(isGroup ? R.string.group_settings_title : R.string.channel_settings_title);

        mediaController = new RoomSharedMediaController(this, roomJid,
                (LinearLayout) findViewById(R.id.mediaTabs),
                (LinearLayout) findViewById(R.id.mediaContainer),
                findViewById(R.id.mediaEmpty));
        mediaController.bind();
        loadRoleAndCount();
    }

    @Override protected void onResume() {
        super.onResume();
        bindNotifications();
        bindAddress();
    }

    @Override protected void onDestroy() {
        if (mediaController != null) mediaController.destroy();
        super.onDestroy();
    }

    private void openSettings() {
        Intent i = new Intent(this, ChannelSettingsActivity.class);
        i.putExtra(ChannelSettingsActivity.EXTRA_JID, roomJid);
        i.putExtra(ChannelSettingsActivity.EXTRA_TITLE, title);
        startActivity(i);
    }

    private void bindAvatar() {
        boolean hasPhoto = AvatarStore.setImage(avatarPhoto, this, roomJid);
        if (hasPhoto) {
            avatarPhoto.setVisibility(View.VISIBLE);
            avatarLetter.setVisibility(View.GONE);
        } else {
            avatarPhoto.setVisibility(View.GONE);
            avatarLetter.setVisibility(View.VISIBLE);
            String letter = XmppManager.displayName(title);
            avatarLetter.setText(letter.isEmpty() ? "?" : letter.substring(0, 1).toUpperCase(Locale.getDefault()));
        }
    }

    private void bindDescription() {
        String html = ChannelSettings.description(this, roomJid);
        if (html == null || html.trim().isEmpty()) {
            descriptionCard.setVisibility(View.GONE);
            return;
        }
        descriptionCard.setVisibility(View.VISIBLE);
        try {
            roomDescription.setText(RichText.fromHtml(html));
        } catch (Throwable t) {
            roomDescription.setText(html);
        }
    }

    private void bindAddress() {
        String slug = ChannelAddress.username(this, roomJid);
        if (slug == null || slug.isEmpty()) {
            addressRow.setVisibility(View.GONE);
            return;
        }
        addressRow.setVisibility(View.VISIBLE);
        roomAddress.setText("@" + slug);
        addressRow.setOnClickListener(v -> {
            String link = ChannelAddress.publicLink(this, roomJid);
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("link", link));
                Toast.makeText(this, R.string.media_copy_link, Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
        });
    }

    private void bindNotifications() {
        boolean muted = MuteStore.isMuted(this, roomJid);
        notifyIcon.setImageResource(muted ? R.drawable.ic_volume_off : R.drawable.ic_volume_on);
        if (!muted) {
            notifySubtitle.setText(R.string.room_profile_notifications_on);
            return;
        }
        long until = MuteStore.mutedUntil(this, roomJid);
        if (until == Long.MAX_VALUE) {
            notifySubtitle.setText(R.string.room_profile_notifications_off);
        } else {
            String formatted = new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault())
                    .format(new Date(until));
            notifySubtitle.setText(getString(R.string.room_profile_muted_until, formatted));
        }
    }

    private void loadRoleAndCount() {
        new Thread(() -> {
            String role = "";
            int count = -1;
            try { role = xmpp.channelRole(roomJid); } catch (Exception ignored) {}
            if (!isGroup) {
                try {
                    int pub = xmpp.publicRoomSubscriberCount(roomJid);
                    if (pub > 0) count = pub;
                } catch (Exception ignored) {}
            }
            if (count <= 0) {
                try {
                    List<String> members = xmpp.channelMembers(roomJid);
                    if (members != null && !members.isEmpty()) count = members.size();
                } catch (Exception ignored) {}
            }
            if (count <= 0 && isGroup) {
                try {
                    List<String> occ = xmpp.roomOccupantBareJids(roomJid);
                    if (occ != null && !occ.isEmpty()) count = occ.size();
                } catch (Exception ignored) {}
            }
            final String r = role == null ? "" : role;
            final int c = count;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                memberCount = c;
                boolean owner = "OWNER".equals(r);
                boolean admin = owner || "ADMIN".equals(r);
                isManager = admin;
                View edit = findViewById(R.id.editButton);
                if (edit != null) edit.setVisibility(admin ? View.VISIBLE : View.GONE);
                settingsRow.setVisibility(admin ? View.VISIBLE : View.GONE);
                statsRow.setVisibility(admin ? View.VISIBLE : View.GONE);
                membersRow.setVisibility(isGroup || admin ? View.VISIBLE : View.GONE);
                bindTypeInfo();
                bindMembersSubtitle();
            });
        }, "room-profile-role").start();
    }

    private void bindTypeInfo() {
        boolean isPrivate = ChannelSettings.inviteOnly(this, roomJid);
        int typeRes;
        if (isGroup) typeRes = isPrivate ? R.string.room_type_group_private : R.string.room_type_group_public;
        else typeRes = isPrivate ? R.string.room_type_channel_private : R.string.room_type_channel_public;
        String type = getString(typeRes);
        if (memberCount > 0) {
            String count = isGroup
                    ? getResources().getQuantityString(R.plurals.channel_members_count, memberCount, memberCount)
                    : getResources().getQuantityString(R.plurals.channel_subscribers_count, memberCount, memberCount);
            roomTypeInfo.setText(type + " · " + count);
        } else {
            roomTypeInfo.setText(type);
        }
    }

    private void bindMembersSubtitle() {
        if (memberCount > 0) {
            membersRowSubtitle.setText(isGroup
                    ? getResources().getQuantityString(R.plurals.channel_members_count, memberCount, memberCount)
                    : getResources().getQuantityString(R.plurals.channel_subscribers_count, memberCount, memberCount));
        } else {
            membersRowSubtitle.setText(isGroup ? R.string.room_profile_members_hint : R.string.room_profile_subscribers_hint);
        }
    }

    /** Forces a true oval clip on the round room photo. */
    private static final class ViewOutlineProviderCompat {
        static void oval(final View view) {
            if (view == null) return;
            view.setOutlineProvider(new android.view.ViewOutlineProvider() {
                @Override public void getOutline(View v, android.graphics.Outline outline) {
                    outline.setOval(0, 0, v.getWidth(), v.getHeight());
                }
            });
            view.setClipToOutline(true);
        }
    }
}
