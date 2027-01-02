package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.ChatPins;
import com.haligali.messenger.util.CommunityStore;
import com.haligali.messenger.util.DraftStore;
import com.haligali.messenger.util.MuteStore;
import com.haligali.messenger.util.SpacePrefs;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;
import com.haligali.messenger.util.Str;

/**
 * Shared drawing for spaces: their photo file, the space rows and the chat
 * rows. Chat rows reuse {@code item_chat} so a chat inside a space looks
 * exactly like it does in the "Chats" tab (photo, counters, mute, pin).
 */
public final class CommunityUi {

    private CommunityUi() {}

    @NonNull public static File photoFile(@NonNull Context ctx, @Nullable String id) {
        File dir = new File(ctx.getApplicationContext().getFilesDir(), "space_photos");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, (id == null ? "space" : id) + ".img");
    }

    /** Copies the picked image into app storage and returns its path. */
    @Nullable public static String savePhoto(@Nullable Context ctx, @Nullable String id, @Nullable Uri uri) {
        if (ctx == null || id == null || uri == null) return null;
        try (InputStream in = ctx.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            File out = photoFile(ctx, id);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            return out.getAbsolutePath();
        } catch (Throwable t) {
            return null;
        }
    }

    /** True for private bridge spaces (Telegram/Matrix/WhatsApp, slug <prefix>_<id>_space). */
    public static boolean isBridgeSpace(@Nullable CommunityStore.Community cm) {
        if (cm == null) return false;
        String slug = cm.slug == null ? "" : cm.slug.trim().toLowerCase(Locale.ROOT);
        boolean providerSlug = (slug.startsWith("tg_") || slug.startsWith("mx_") || slug.startsWith("wa_"))
                && slug.endsWith("_space");
        if (providerSlug) return true;
        String desc = cm.description == null ? "" : cm.description.toLowerCase(Locale.ROOT);
        return desc.contains("мост") && (desc.contains("telegram")
                || desc.contains("matrix") || desc.contains("whatsapp"));
    }

    /** True when the photo file starts with a GIF header. */
    public static boolean isGifFile(@Nullable String path) {
        if (path == null) return false;
        try (InputStream in = new java.io.FileInputStream(path)) {
            byte[] h = new byte[6];
            if (in.read(h) != 6) return false;
            return h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8'
                    && (h[4] == '7' || h[4] == '9') && h[5] == 'a';
        } catch (Throwable t) { return false; }
    }

    /** Binds a space photo (static or animated GIF) into an ImageView. */
    public static boolean applyPhoto(@Nullable ImageView view, @Nullable Context ctx, @Nullable String path) {
        if (view == null || ctx == null || path == null) return false;
        try {
            if (isGifFile(path)) {
                java.io.File f = new java.io.File(path);
                byte[] bytes = java.nio.file.Files.readAllBytes(f.toPath());
                view.setImageDrawable(new com.haligali.messenger.util.GifDrawable(bytes));
                return true;
            }
        } catch (Exception ignored) {}
        Bitmap bmp = loadPhoto(ctx, path);
        if (bmp != null) { view.setImageBitmap(bmp); return true; }
        return false;
    }

    @Nullable public static Bitmap loadPhoto(@Nullable Context ctx, @Nullable String path) {
        if (ctx == null || path == null) return null;
        try {
            File f = new File(path);
            if (!f.exists()) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, o);
            int size = Math.max(1, Math.min(o.outWidth, o.outHeight));
            int sample = Math.max(1, size / 192);
            o.inJustDecodeBounds = false;
            o.inSampleSize = sample;
            return BitmapFactory.decodeFile(path, o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Two-letter monogram for a space without a photo. */
    @NonNull public static String monogram(@Nullable String name) {
        String t = name == null ? "" : name.trim();
        while (t.startsWith("@")) t = t.substring(1).trim();
        if (t.isEmpty()) return "?";
        if (t.codePointCount(0, t.length()) >= 2) {
            return t.substring(0, t.offsetByCodePoints(0, 2)).toUpperCase(Locale.getDefault());
        }
        return t.toUpperCase(Locale.getDefault());
    }

    /** Binds one space row (name, chat count, photo or monogram). */
    @NonNull public static View bindSpaceRow(@Nullable View row, @Nullable CommunityStore.Community cm, int dp) {
        if (row == null || cm == null) return row;
        TextView avatar = row.findViewById(R.id.avatar);
        ImageView photo = row.findViewById(R.id.avatarPhoto);
        TextView title = row.findViewById(R.id.title);
        TextView preview = row.findViewById(R.id.preview);
        TextView time = row.findViewById(R.id.time);
        TextView unread = row.findViewById(R.id.unreadBadge);
        TextView mention = row.findViewById(R.id.mentionBadge);
        View presence = row.findViewById(R.id.presenceDot);

        if (presence != null) presence.setVisibility(View.GONE);
        // Aggregate unread count and the latest activity across the space's chats,
        // so the Spaces list shows at a glance what needs attention.
        int totalUnread = 0;
        long lastTs = 0;
        java.util.Set<String> peers = new java.util.HashSet<>();
        if (cm.peers != null) peers.addAll(cm.peers);
        if (cm.localPeers != null) peers.addAll(cm.localPeers);
        for (String peer : peers) totalUnread += ChatStore.unreadCount(peer);
        try {
            for (Conversation c : ChatStore.conversations()) {
                if (c != null && peers.contains(c.peer) && c.lastTimestamp > lastTs) {
                    lastTs = c.lastTimestamp;
                }
            }
        } catch (RuntimeException ignored) {}
        if (time != null) time.setText(listTime(lastTs));
        if (unread != null) {
            if (totalUnread > 0) {
                unread.setVisibility(View.VISIBLE);
                unread.setText(totalUnread > 99 ? "99+" : String.valueOf(totalUnread));
            } else {
                unread.setVisibility(View.GONE);
            }
        }
        if (mention != null) mention.setVisibility(View.GONE);

        if (title != null) title.setText(cm.name);
        if (preview != null) {
            String base = row.getContext().getString(R.string.community_count, cm.peers.size());
            if (cm.joinRequests != null && !cm.joinRequests.isEmpty()) {
                base = base + " · " + Str.get(R.string.community_join_requests, cm.joinRequests.size());
            }
            preview.setText(base);
        }
        ImageView muteIcon = row.findViewById(R.id.muteIcon);
        if (muteIcon != null) {
            muteIcon.setVisibility(SpacePrefs.isMuted(row.getContext(), cm.id)
                    ? View.VISIBLE : View.GONE);
        }
        ImageView pinIcon = row.findViewById(R.id.pinIcon);
        if (pinIcon != null) {
            pinIcon.setVisibility(SpacePrefs.isPinned(row.getContext(), cm.id)
                    ? View.VISIBLE : View.GONE);
        }
        Bitmap bmp = loadPhoto(row.getContext(), cm.photo);
        if (photo != null && avatar != null) {
            if (bmp != null) {
                if (!applyPhoto(photo, row.getContext(), cm.photo)) photo.setImageBitmap(bmp);
                photo.setColorFilter(null);
                photo.setPadding(0, 0, 0, 0);
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else if (isBridgeSpace(cm)) {
                // Telegram bridge space without a profile photo: show a paper
                // plane icon instead of a blank/monogram avatar.
                int pad = Math.round(11 * row.getResources().getDisplayMetrics().density);
                photo.setImageResource(R.drawable.ic_bridge);
                photo.setColorFilter(androidx.core.content.ContextCompat.getColor(
                        row.getContext(), R.color.hg_primary_text));
                photo.setPadding(pad, pad, pad, pad);
                photo.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                photo.setVisibility(View.GONE);
                photo.setColorFilter(null);
                photo.setPadding(0, 0, 0, 0);
                String letter = monogram(cm.name);
                avatar.setText(letter);
                avatar.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 13f : 18f);
                avatar.setVisibility(View.VISIBLE);
            }
        }
        return row;
    }

    /**
     * Audience size of a channel or group, counted like in the chats tab
     * (members + admins + owners, occupants when the lists are hidden).
     * Blocking call: run it off the UI thread.
     */
    public static int audienceCount(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null) return 0;
        java.util.Set<String> audience = new java.util.HashSet<>();
        try {
            XmppManager xmpp = XmppManager.get(ctx);
            try {
                for (String j : xmpp.channelMembers(peer)) audience.add(j.toLowerCase(Locale.ROOT));
            } catch (Throwable ignored) {}
            try {
                for (String j : xmpp.channelAdmins(peer)) audience.add(j.toLowerCase(Locale.ROOT));
            } catch (Throwable ignored) {}
            try {
                for (String j : xmpp.channelOwners(peer)) audience.add(j.toLowerCase(Locale.ROOT));
            } catch (Throwable ignored) {}
            if (audience.isEmpty()) {
                try {
                    for (String j : xmpp.roomOccupantBareJids(peer)) {
                        audience.add(j.toLowerCase(Locale.ROOT));
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return audience.size();
    }

    /** Binds one chat row with the same layout and data as the chats tab. */
    @NonNull public static View bindChatRow(@NonNull View row, @NonNull Conversation c) {
        return bindChatRow(row, c, 0);
    }

    /**
     * Binds one chat row with the same layout and data as the chats tab,
     * including the member count of a channel or group.
     */
    @Nullable public static View bindChatRow(@Nullable View row, @Nullable Conversation c, int audience) {
        if (row == null || c == null) return row;
        Context ctx = row.getContext();
        TextView avatar = row.findViewById(R.id.avatar);
        ImageView avatarPhoto = row.findViewById(R.id.avatarPhoto);
        ImageView presenceDot = row.findViewById(R.id.presenceDot);
        TextView title = row.findViewById(R.id.title);
        TextView preview = row.findViewById(R.id.preview);
        TextView time = row.findViewById(R.id.time);
        TextView unreadBadge = row.findViewById(R.id.unreadBadge);
        TextView mentionBadge = row.findViewById(R.id.mentionBadge);
        ImageView muteIcon = row.findViewById(R.id.muteIcon);
        ImageView pinIcon = row.findViewById(R.id.pinIcon);
        TextView memberCount = row.findViewById(R.id.memberCount);
        TextView tag = row.findViewById(R.id.tag);
        TextView visibilityBadge = row.findViewById(R.id.visibilityBadge);

        if (tag != null) tag.setVisibility(View.GONE);
        if (visibilityBadge != null) visibilityBadge.setVisibility(View.GONE);
        if (memberCount != null) memberCount.setVisibility(View.GONE);

        String letter = c.title == null || c.title.trim().isEmpty()
                ? monogram(c.peer) : monogram(XmppManager.displayName(c.title));
        // Imported Telegram rooms live in space_peers before this device has
        // joined them; pull their vCard photo so the row does not stay blank.
        if (c.peer != null && com.haligali.messenger.data.ChatStore.isBridgePeer(c.peer)) {
            try {
                XmppManager xm = XmppManager.get(ctx);
                if (xm.roomPhotoNeedsSync(c.peer)) xm.fetchRoomAvatar(c.peer);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("AVATAR",
                        "space row avatar fetch failed room=" + c.peer + ": " + t);
            }
        }
        Bitmap av = AvatarStore.load(ctx, c.peer);
        int sysAvatar = AvatarStore.systemBotAvatarRes(c.peer);
        if (avatar != null && avatarPhoto != null) {
            if (av != null) {
                if (!AvatarStore.setImage(avatarPhoto, ctx, c.peer)) avatarPhoto.setImageBitmap(av);
                avatarPhoto.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else if (sysAvatar != 0) {
                avatarPhoto.setImageResource(sysAvatar);
                avatarPhoto.setVisibility(View.VISIBLE);
                avatar.setVisibility(View.GONE);
            } else {
                avatarPhoto.setVisibility(View.GONE);
                avatar.setText(letter);
                avatar.setTextSize(letter.codePointCount(0, letter.length()) >= 2 ? 13f : 18f);
                avatar.setVisibility(View.VISIBLE);
            }
        }

        if (presenceDot != null) {
            String st = null;
            if (c.type == com.haligali.messenger.model.ChatType.DIRECT && !c.isShop) {
                st = ChatStore.getStatus(c.peer);
            }
            if (ChatStore.STATUS_ONLINE.equals(st)) {
                presenceDot.setImageResource(R.drawable.status_online);
                presenceDot.setVisibility(View.VISIBLE);
            } else if (ChatStore.STATUS_AWAY.equals(st)) {
                presenceDot.setImageResource(R.drawable.status_away);
                presenceDot.setVisibility(View.VISIBLE);
            } else {
                presenceDot.setVisibility(View.GONE);
            }
        }

        String titleText = c.title == null || c.title.isEmpty() ? c.peer : c.title;
        titleText = XmppManager.displayName(titleText);
        if (title != null) title.setText(titleText);

        String previewText = c.lastMessage == null ? ""
                : RichText.toPlain(c.lastMessage).replace('\n', ' ');
        boolean typing = c.type != com.haligali.messenger.model.ChatType.CHANNEL
                && ChatStore.isTyping(c.peer);
        if (typing) previewText = ctx.getString(R.string.chat_typing_subtitle);
        String draft = c.type != com.haligali.messenger.model.ChatType.CHANNEL
                ? DraftStore.get(ctx, c.peer) : null;
        if (!typing && draft != null && !draft.trim().isEmpty()) {
            previewText = ctx.getString(R.string.draft_prefix,
                    RichText.toPlain(draft).replace('\n', ' ').trim());
        }
        if (audience > 0) {
            // Same plural and "N · preview" shape as the chats tab.
            String countText = ctx.getResources().getQuantityString(
                    c.type == com.haligali.messenger.model.ChatType.CHANNEL
                            ? R.plurals.channel_subscribers_count
                            : R.plurals.channel_members_count, audience, audience);
            previewText = previewText.isEmpty() ? countText : countText + " · " + previewText;
        }
        if (preview != null) preview.setText(previewText);
        if (time != null) time.setText(listTime(c.lastTimestamp));

        if (muteIcon != null) {
            muteIcon.setVisibility(MuteStore.isMuted(ctx, c.peer) ? View.VISIBLE : View.GONE);
        }
        if (pinIcon != null) {
            pinIcon.setVisibility(ChatPins.isPinned(ctx, c.peer) ? View.VISIBLE : View.GONE);
        }

        int unread = ChatStore.unreadCount(c.peer);
        if (unreadBadge != null) {
            if (unread > 0) {
                unreadBadge.setVisibility(View.VISIBLE);
                unreadBadge.setText(unread > 99 ? "99+" : String.valueOf(unread));
            } else {
                unreadBadge.setVisibility(View.GONE);
            }
        }
        int mentions = ChatStore.mentionCount(c.peer);
        if (mentionBadge != null) {
            if (mentions > 0 && unread > 0) {
                mentionBadge.setVisibility(View.VISIBLE);
                mentionBadge.setText("@" + (mentions > 99 ? "99+" : String.valueOf(mentions)));
            } else {
                mentionBadge.setVisibility(View.GONE);
            }
        }
        return row;
    }

    /** Short list timestamp: time today, then date. */
    @NonNull public static String listTime(long ts) {
        if (ts <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ts);
        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(ts));
        }
        Calendar yesterday = Calendar.getInstance();
        yesterday.add(Calendar.DAY_OF_YEAR, -1);
        if (yesterday.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && yesterday.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)) {
            return Str.get(R.string.community_yesterday);
        }
        if (now.get(Calendar.YEAR) == then.get(Calendar.YEAR)) {
            return new SimpleDateFormat("d MMM", Locale.getDefault()).format(new Date(ts));
        }
        return new SimpleDateFormat("dd.MM.yy", Locale.getDefault()).format(new Date(ts));
    }
}
