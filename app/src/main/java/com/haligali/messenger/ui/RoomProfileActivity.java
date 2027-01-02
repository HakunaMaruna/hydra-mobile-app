package com.haligali.messenger.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChannelAddress;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.FontPrefs;
import com.haligali.messenger.util.MuteStore;

import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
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

    private static final String[] TAB_KEYS = {"media", "files", "links", "music", "voice", "gif"};
    private static final int[] TAB_LABELS = {
            R.string.media_tab_media, R.string.media_tab_files, R.string.media_tab_links,
            R.string.media_tab_music, R.string.media_tab_voice, R.string.media_tab_gif
    };
    private static final int[] TAB_EMPTY = {
            R.string.media_empty_media, R.string.media_empty_files, R.string.media_empty_links,
            R.string.media_empty_music, R.string.media_empty_voice, R.string.media_empty_gif
    };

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
    private LinearLayout mediaTabs;
    private LinearLayout mediaContainer;
    private TextView mediaEmpty;

    private final List<View> tabViews = new ArrayList<>();
    private int selectedTab = 0;
    private List<Msg> messages = new ArrayList<>();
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
        mediaTabs = findViewById(R.id.mediaTabs);
        mediaContainer = findViewById(R.id.mediaContainer);
        mediaEmpty = findViewById(R.id.mediaEmpty);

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

        buildTabs();
        loadRoleAndCount();
        loadMessages();
    }

    @Override protected void onResume() {
        super.onResume();
        bindNotifications();
        bindAddress();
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

    private void loadMessages() {
        List<Msg> loaded = new ArrayList<>();
        try {
            List<Msg> all = ChatStore.messagesFor(roomJid);
            if (all != null) {
                for (Msg m : all) {
                    if (m != null && !m.deletedForAll) loaded.add(m);
                }
            }
        } catch (Exception ignored) {}
        messages = loaded;
        renderTab();
    }

    private void buildTabs() {
        mediaTabs.removeAllViews();
        tabViews.clear();
        for (int i = 0; i < TAB_KEYS.length; i++) {
            final int index = i;
            TextView tab = new TextView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(dp(8));
            tab.setLayoutParams(lp);
            tab.setText(TAB_LABELS[i]);
            tab.setTextSize(14);
            tab.setPadding(dp(14), dp(8), dp(14), dp(8));
            tab.setGravity(Gravity.CENTER);
            tab.setBackgroundResource(R.drawable.bg_input);
            tab.setOnClickListener(v -> {
                selectedTab = index;
                updateTabStyles();
                renderTab();
            });
            mediaTabs.addView(tab);
            tabViews.add(tab);
        }
        updateTabStyles();
    }

    private void updateTabStyles() {
        for (int i = 0; i < tabViews.size(); i++) {
            TextView tab = (TextView) tabViews.get(i);
            boolean on = i == selectedTab;
            tab.setTextColor(getColor(on ? R.color.hg_accent : R.color.text_secondary));
            FontPrefs.applyStyle(tab, on ? Typeface.BOLD : Typeface.NORMAL);
        }
    }

    private void renderTab() {
        mediaContainer.removeAllViews();
        String key = TAB_KEYS[selectedTab];
        List<Msg> items = filterForTab(key);
        if (items.isEmpty()) {
            mediaEmpty.setVisibility(View.VISIBLE);
            mediaEmpty.setText(TAB_EMPTY[selectedTab]);
            return;
        }
        mediaEmpty.setVisibility(View.GONE);
        if ("media".equals(key) || "gif".equals(key)) {
            renderGrid(items);
        } else if ("links".equals(key)) {
            renderLinks(items);
        } else {
            renderFileList(items, key);
        }
    }

    private List<Msg> filterForTab(String key) {
        List<Msg> out = new ArrayList<>();
        for (Msg m : messages) {
            if (m == null) continue;
            String kind = m.mediaKind == null ? "" : m.mediaKind;
            boolean isGif = isGif(m);
            if ("media".equals(key)) {
                if (!isGif && ("image".equals(kind) || "video".equals(kind))) out.add(m);
            } else if ("gif".equals(key)) {
                if (isGif) out.add(m);
            } else if ("files".equals(key)) {
                if ("file".equals(kind)) out.add(m);
            } else if ("music".equals(key)) {
                if ("audio".equals(kind)) out.add(m);
            } else if ("voice".equals(key)) {
                if ("voice".equals(kind)) out.add(m);
            } else if ("links".equals(key)) {
                if (extractFirstUrl(m.text) != null) out.add(m);
            }
        }
        return out;
    }

    private static boolean isGif(Msg m) {
        if (m == null) return false;
        String mime = m.mime == null ? "" : m.mime.toLowerCase(Locale.ROOT);
        String name = m.fileName == null ? "" : m.fileName.toLowerCase(Locale.ROOT);
        return mime.contains("gif") || name.endsWith(".gif");
    }

    @Nullable private static String extractFirstUrl(String text) {
        if (text == null) return null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https?://[^\\s<>\"']+").matcher(text);
        if (!m.find()) return null;
        String url = m.group();
        while (!url.isEmpty() && ".,;:!?)»".indexOf(url.charAt(url.length() - 1)) >= 0) {
            url = url.substring(0, url.length() - 1);
        }
        return url.isEmpty() ? null : url;
    }

    private void renderGrid(List<Msg> items) {
        LinearLayout row = null;
        int col = 0;
        for (Msg m : items) {
            if (row == null || col == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rlp.topMargin = dp(4);
                row.setLayoutParams(rlp);
                mediaContainer.addView(row);
            }
            FrameLayout cell = new FrameLayout(this);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(0, dp(104), 1f);
            clp.setMarginEnd(dp(4));
            cell.setLayoutParams(clp);
            cell.setBackgroundResource(R.drawable.bg_input);
            ImageView iv = new ImageView(this);
            iv.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            cell.addView(iv);
            boolean video = "video".equals(m.mediaKind);
            if (video) {
                iv.setScaleType(ImageView.ScaleType.CENTER);
                iv.setImageResource(R.drawable.ic_video);
                iv.setImageTintList(ColorStateList.valueOf(getColor(R.color.text_secondary)));
            } else {
                loadThumb(iv, m.mediaLocalPath, m.imageUri);
            }
            row.addView(cell);
            col = (col + 1) % 3;
            if (col == 0) row = null;
        }
    }

    private void loadThumb(ImageView iv, String localPath, String imageUri) {
        final String src = !TextUtils.isEmpty(localPath) ? localPath : imageUri;
        if (TextUtils.isEmpty(src)) {
            iv.setScaleType(ImageView.ScaleType.CENTER);
            iv.setImageResource(R.drawable.ic_image);
            iv.setImageTintList(ColorStateList.valueOf(getColor(R.color.text_secondary)));
            return;
        }
        iv.setTag(src);
        new Thread(() -> {
            Bitmap bmp = decodeThumb(src);
            if (bmp == null) return;
            iv.post(() -> {
                if (src.equals(iv.getTag())) {
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setImageBitmap(bmp);
                }
            });
        }, "room-media-thumb").start();
    }

    @Nullable private Bitmap decodeThumb(String src) {
        try {
            if (src.startsWith("content://") || src.startsWith("file://")) {
                Uri uri = Uri.parse(src);
                try (InputStream in = getContentResolver().openInputStream(uri)) {
                    if (in == null) return null;
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeStream(in, null, bounds);
                    int sample = 1;
                    while (bounds.outWidth / sample > 300 || bounds.outHeight / sample > 300) sample *= 2;
                    try (InputStream in2 = getContentResolver().openInputStream(uri)) {
                        if (in2 == null) return null;
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = sample;
                        return BitmapFactory.decodeStream(in2, null, opts);
                    }
                }
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 2;
            return BitmapFactory.decodeFile(src, opts);
        } catch (Throwable t) {
            return null;
        }
    }

    private void renderLinks(List<Msg> items) {
        for (Msg m : items) {
            final String url = extractFirstUrl(m.text);
            if (url == null) continue;
            LinearLayout row = buildRow(R.drawable.ic_link, url, formatTime(m.timestamp));
            row.setOnClickListener(v -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) {}
            });
            mediaContainer.addView(row);
        }
    }

    private void renderFileList(List<Msg> items, String key) {
        for (Msg m : items) {
            int icon;
            String label;
            if ("voice".equals(key)) {
                icon = R.drawable.ic_mic;
                label = getString(R.string.media_voice_item) + formatDuration(m.durationMs);
            } else if ("music".equals(key)) {
                icon = R.drawable.ic_play;
                label = !TextUtils.isEmpty(m.fileName) ? m.fileName : getString(R.string.media_audio_item);
            } else {
                icon = R.drawable.ic_attach;
                label = !TextUtils.isEmpty(m.fileName) ? m.fileName : getString(R.string.media_file_item);
            }
            mediaContainer.addView(buildRow(icon, label, formatTime(m.timestamp)));
        }
    }

    private LinearLayout buildRow(int iconRes, String label, String subtitle) {
        LinearLayout row = new LinearLayout(this);
        row.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(4), dp(10), dp(4), dp(10));
        row.setBackgroundResource(R.drawable.bg_card);
        row.setClickable(true);

        ImageView icon = new ImageView(this);
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(24)));
        icon.setImageResource(iconRes);
        icon.setImageTintList(ColorStateList.valueOf(getColor(R.color.text_secondary)));
        row.addView(icon);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMarginStart(dp(12));
        texts.setLayoutParams(tlp);
        TextView title = new TextView(this);
        title.setText(label);
        title.setTextColor(getColor(R.color.text_primary));
        title.setTextSize(15);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        texts.addView(title);
        if (!TextUtils.isEmpty(subtitle)) {
            TextView sub = new TextView(this);
            sub.setText(subtitle);
            sub.setTextColor(getColor(R.color.text_secondary));
            sub.setTextSize(12);
            texts.addView(sub);
        }
        row.addView(texts);
        return row;
    }

    private String formatTime(long ts) {
        if (ts <= 0) return "";
        return new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(new Date(ts));
    }

    private String formatDuration(long ms) {
        if (ms <= 0) return "";
        long totalSec = ms / 1000;
        return "  ·  " + (totalSec / 60) + ":" + String.format(Locale.ROOT, "%02d", totalSec % 60);
    }

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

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
