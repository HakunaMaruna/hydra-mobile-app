package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.net.Uri;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.graphics.drawable.IconCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.RemoteInput;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.ui.RichText;
import com.haligali.messenger.ui.ChatKitChatActivity;
import com.haligali.messenger.ui.ChatsActivity;

/**
 * Incoming-message notifications.
 *
 * <p>One notification per chat (stable id, so a new message updates the same
 * entry instead of stacking), plus a group summary that carries the total
 * unread count for the launcher badge.</p>
 */
public final class Notifier {
    // v4: carries the app's own bundled sound (res/raw/hydra_notify), referenced
    // by its stable NAME (…/raw/hydra_notify), not by a numeric resource id.
    // A numeric id (…/<R.raw.hydra_notify>) is baked into the channel at creation
    // and is NOT stable across APK rebuilds: adding/removing any resource shifts
    // the ids, so after an app update the frozen channel pointed at a different
    // (or missing) resource and rang nothing. The name form resolves on every
    // play, so the bundled sound survives updates.
    // A fresh channel id is also required because Android never re-applies
    // sound/importance to an already-created channel — the old ids froze
    // whatever the sound was at first creation.
    private static final String CHANNEL = "hg_messages_v4";
    /** Silent channel used by chats whose mute toggle is on. */
    private static final String CHANNEL_SILENT = "hg_messages_silent";
    /** Message reminders ("in an hour", "tomorrow 9:00"). */
    private static final String CHANNEL_REMINDERS = "hg_reminders_v1";
    private static final String LEGACY_CHANNEL = "hg_messages";
    private static final String PREV_CHANNEL_V2 = "hg_messages_v2";
    private static final String PREV_CHANNEL_V3 = "hg_messages_v3";
    private static final String GROUP = "hg_messages_group";
    private static final int SUMMARY_ID = 1000;
    private static final int ID_BASE = 2000;
    // Disjoint request-code ranges for every notification kind. PendingIntent
    // identity is (requestCode + Intent filterEquals), so overlapping ranges
    // used to let a reminder silently overwrite a chat notification's extras.
    private static final int REMINDER_ID_BASE = 60000;
    private static final int INVITE_ID_BASE = 70000;
    private static final String ACTION_OPEN_CHAT = "com.haligali.messenger.notif.OPEN_CHAT";
    private static final String ACTION_OPEN_REMINDER = "com.haligali.messenger.notif.OPEN_REMINDER";
    private static final String ACTION_OPEN_INVITE = "com.haligali.messenger.notif.OPEN_INVITE";
    private static final String ACTION_OPEN_CHATS = "com.haligali.messenger.notif.OPEN_CHATS";

    private static volatile boolean initialized;

    /** Request code for the Android 13+ POST_NOTIFICATIONS dialog. */
    public static final int REQ_PERMISSION = 7301;

    private Notifier() {}

    public static void init(@NonNull Context ctx) {
        if (initialized) return;
        initialized = true;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            // Remove superseded channels so the new heads-up channel with
            // sound/vibration/badge is created fresh. v3 stored the sound as a
            // numeric resource id, which goes stale on update, so it is dropped
            // too and v4 (name-based) takes over with a working sound.
            try {
                nm.deleteNotificationChannel(LEGACY_CHANNEL);
                nm.deleteNotificationChannel(PREV_CHANNEL_V2);
                nm.deleteNotificationChannel(PREV_CHANNEL_V3);
            } catch (Throwable ignored) {}
            NotificationChannel ch = new NotificationChannel(CHANNEL,
                    ctx.getString(R.string.notify_channel_messages),
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(ctx.getString(R.string.notify_channel_desc));
            ch.setShowBadge(true);
            ch.enableVibration(true);
            ch.setVibrationPattern(new long[]{0, 220, 140, 220});
            ch.enableLights(true);
            ch.setLightColor(ContextCompat.getColor(ctx, R.color.hg_primary));
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            // Stable, update-proof form: package + "raw/<name>". The name is
            // derived from the resource id so a rename can never drift out of
            // sync, and a numeric id is never baked into the channel (it would
            // break the moment resource ids shift in a new build).
            String resName = ctx.getResources().getResourceEntryName(R.raw.hydra_notify);
            Uri soundUri = Uri.parse("android.resource://" + ctx.getPackageName() + "/raw/" + resName);
            ch.setSound(soundUri, attrs);
            nm.createNotificationChannel(ch);
            try {
                NotificationChannel created = nm.getNotificationChannel(CHANNEL);
                if (created != null) {
                    DiagLog.i("NOTIFY", "channel " + CHANNEL + " sound=" + created.getSound()
                            + " imp=" + created.getImportance());
                    if (created.getSound() == null) {
                        DiagLog.w("NOTIFY", "channel " + CHANNEL + " created WITHOUT sound");
                    }
                }
            } catch (Throwable ignored) {}

            // Per-chat mute works through its own low-importance channel: Android 8+
            // takes the sound from the channel, so setSilent() alone would not
            // silence a chat. Badge and text still show, nothing rings.
            NotificationChannel silent = new NotificationChannel(CHANNEL_SILENT,
                    ctx.getString(R.string.notify_channel_messages_silent),
                    NotificationManager.IMPORTANCE_LOW);
            silent.setDescription(ctx.getString(R.string.notify_channel_desc_silent));
            silent.setShowBadge(true);
            silent.setSound(null, null);
            silent.enableVibration(false);
            nm.createNotificationChannel(silent);

            NotificationChannel rem = new NotificationChannel(CHANNEL_REMINDERS,
                    ctx.getString(R.string.remind_notify_channel),
                    NotificationManager.IMPORTANCE_HIGH);
            rem.setDescription(ctx.getString(R.string.remind_notify_channel_desc));
            rem.setShowBadge(true);
            rem.enableVibration(true);
            nm.createNotificationChannel(rem);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "channel init failed: " + t);
        }
    }

    /** Ask for notification permission on Android 13+. Safe to call repeatedly. */
    public static void ensurePermission(@Nullable Activity activity) {
        if (activity == null || Build.VERSION.SDK_INT < 33) return;
        try {
            if (ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED) return;
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMISSION);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "permission request failed: " + t);
        }
    }

    public static boolean canNotify(@NonNull Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= 33
                    && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                return false;
            }
            return NotificationManagerCompat.from(ctx).areNotificationsEnabled();
        } catch (Throwable t) {
            return false;
        }
    }

    public static void show(@NonNull Context ctx, @NonNull String peer, @NonNull String text) {
        show(ctx, peer, text, false, null);
    }

    public static void show(@NonNull Context ctx, @Nullable String peer, @Nullable String text, boolean silentPost) {
        show(ctx, peer, text, silentPost, null);
    }

    /**
     * Show a chat notification with an optional title override.
     *
     * <p>UnifiedPush payloads carry the room title from the bridge worker, which
     * matters when the app process was started by the push and the local chat
     * store has not loaded yet. Falls back to the stored room title, then JID.</p>
     */
    public static void show(@NonNull Context ctx, @Nullable String peer, @Nullable String text,
                            boolean silentPost, @Nullable String titleOverride) {
        if (peer == null || peer.trim().isEmpty()) return;
        if ("events".equals(com.haligali.messenger.util.Usernames.localpart(peer))) return;
        // Control stanzas (reactions, reposts, retractions, clears, ciphertext)
        // must never leak into a notification as raw text.
        if (text != null && (text.startsWith(XmppManager.REACT_PREFIX)
                || text.startsWith(XmppManager.REPOST_PREFIX)
                || text.startsWith(XmppManager.VOTE_PREFIX)
                || text.startsWith(XmppManager.VIEW_PREFIX)
                || text.startsWith(XmppManager.DEL_PREFIX)
                || text.startsWith(XmppManager.CLEAR_PREFIX)
                || text.startsWith(XmppManager.ENC_PREFIX)
                || text.startsWith(Crypto.KEY_PREFIX))) {
            return;
        }
        // Placeholder texts for undecryptable OMEMO messages: show a neutral
        // "Новое сообщение" instead of the confusing "ожидание ключа…" so the
        // user still gets a notification without a misleading body.
        if (text != null && (text.startsWith("⚠️ [ожидание ключа")
                || text.startsWith("⚠️ [не удалось расшифровать")
                || text.startsWith("⚠️ [не удалось расшифровать OMEMO")
                || text.startsWith("⚠️ [OMEMO decryption failed")
                || text.startsWith("⚠️ [could not decrypt")
                || text.startsWith("⚠️ [decryption failed")
                || text.startsWith("⚠️ [waiting for encryption key"))) {
            text = ctx.getString(R.string.notify_new_message);
        }
        try {
            init(ctx);
            if (!canNotify(ctx)) return;
            String active = ChatStore.getActivePeer();
            if (active != null && active.equalsIgnoreCase(peer)) return;
            boolean muted = MuteStore.isMuted(ctx, peer)
                    || com.haligali.messenger.util.SpacePrefs.isPeerMuted(ctx, peer)
                    || silentPost;

            String title = titleOverride == null ? null : titleOverride.trim();
            if (title == null || title.isEmpty()) title = ChatStore.titleFor(peer);
            if (title != null && title.indexOf('\\') >= 0) {
                title = XmppManager.unescapeEmailLocalpart(title.trim());
            }
            if (title == null || title.trim().isEmpty()) title = XmppManager.displayName(peer);
            int unread = Math.max(1, ChatStore.unreadCount(peer));
            // A channel article shows its title in the notification, not the header.
            String articleTitle = Article.title(text);
            String source = Poll.isPoll(text) ? Poll.preview(text) : text;
            String body = articleTitle != null ? articleTitle
                    : stripMarkdownMarkers(RichText.toPlain(source == null ? "" : source.trim()));
            if (body.isEmpty()) body = ctx.getString(R.string.notify_new_message);
            if (body.length() > 300) body = body.substring(0, 300) + "…";

            int id = idFor(peer);
            Intent intent = new Intent(ctx, ChatKitChatActivity.class);
            // Unique action+data keeps PendingIntents of different chats/reminders
            // separate even when a 32-bit hashCode collides.
            intent.setAction(ACTION_OPEN_CHAT);
            intent.setData(Uri.parse("hydra://notify/chat/" + Uri.encode(peer)));
            intent.putExtra(ChatKitChatActivity.EXTRA_PEER, peer);
            intent.putExtra(ChatKitChatActivity.EXTRA_TITLE, title);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, intent, pendingFlags());

            Bitmap senderIcon = senderLargeIcon(ctx, peer);
            long nowTs = System.currentTimeMillis();
            androidx.core.app.Person mePerson = new androidx.core.app.Person.Builder()
                    .setName(ctx.getString(R.string.app_name))
                    .build();
            androidx.core.app.Person senderPerson = new androidx.core.app.Person.Builder()
                    .setName(title)
                    .setIcon(senderIcon != null ? IconCompat.createWithBitmap(senderIcon) : null)
                    .build();
            NotificationCompat.MessagingStyle style = new NotificationCompat.MessagingStyle(mePerson);
            boolean groupConv = false;
            try {
                groupConv = ChatStore.isChannel(peer)
                        || com.haligali.messenger.model.ChatType.GROUP.equals(ChatStore.typeOf(peer));
            } catch (Throwable ignored) {}
            if (groupConv) {
                style.setConversationTitle(title);
                style.setGroupConversation(true);
            }
            style.addMessage(body, nowTs, senderPerson);
            NotificationCompat.Builder builder =
                    new NotificationCompat.Builder(ctx, muted ? CHANNEL_SILENT : CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_hy)
                    .setColor(ContextCompat.getColor(ctx, R.color.hg_primary))
                    .setLargeIcon(senderIcon)
                    .setStyle(style)
                    .setNumber(unread)
                    .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                    .setGroup(GROUP)
                    .setGroupSummary(false)
                    .setGroupAlertBehavior(muted ? NotificationCompat.GROUP_ALERT_SUMMARY
                            : NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(muted ? NotificationCompat.PRIORITY_LOW : NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(muted ? 0 : NotificationCompat.DEFAULT_ALL)
                    .setSilent(muted)
                    .setWhen(nowTs)
                    .setShowWhen(true)
                    .setOnlyAlertOnce(false)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setSortKey(peer == null ? "" : peer);
            addQuickActions(ctx, builder, peer, id);
            Notification n = builder.build();
            NotificationManagerCompat.from(ctx).notify(id, n);
            updateSummary(ctx);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "failed: " + t);
        }
    }

    /**
     * A room invitation: its own notification, so an invite is never mixed
     * with a new post of that room. A tap opens the chat list, where the
     * invitation card waits with Accept and Decline.
     */
    public static void showChannelInvite(@NonNull Context ctx, @NonNull String room, @NonNull String inviterJid,
                                         @NonNull String channelName) {
        showRoomInvite(ctx, room, inviterJid, channelName, "channel");
    }

    public static void showRoomInvite(@NonNull Context ctx, @NonNull String room, @Nullable String inviterJid,
                                      @Nullable String roomName, @NonNull String kind) {
        try {
            init(ctx);
            if (!canNotify(ctx)) return;
            String inviter = XmppManager.displayName(inviterJid);
            if (inviter == null || inviter.trim().isEmpty()) inviter = inviterJid == null ? "" : inviterJid;
            String name = roomName == null || roomName.trim().isEmpty()
                    ? XmppManager.displayName(room) : roomName;
            boolean group = "group".equalsIgnoreCase(kind);
            String body = ctx.getString(group
                    ? R.string.notify_group_invite_body
                    : R.string.notify_channel_invite_body, inviter, name);

            int id = INVITE_ID_BASE + Math.abs(("invite:" + room).hashCode() % 10000);
            Intent intent = new Intent(ctx, ChatsActivity.class);
            intent.setAction(ACTION_OPEN_INVITE);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, intent, pendingFlags());

            Notification n = new NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_hy)
                    .setColor(ContextCompat.getColor(ctx, R.color.hg_primary))
                    .setLargeIcon(senderLargeIcon(ctx,
                            inviterJid != null && !inviterJid.isEmpty() ? inviterJid : room))
                    .setContentTitle(ctx.getString(group
                            ? R.string.notify_group_invite_title
                            : R.string.notify_channel_invite_title))
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .setSortKey("invite:" + room)
                    .build();
            NotificationManagerCompat.from(ctx).notify(id, n);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "invite notification failed: " + t);
        }
    }

    /** A message reminder: tap opens the chat on that message. */
    public static void showReminder(@Nullable Context ctx, @Nullable ReminderStore.Item it) {
        if (ctx == null || it == null || it.peer == null || it.peer.isEmpty()) return;
        try {
            init(ctx);
            if (!canNotify(ctx)) return;
            String title = it.title == null ? "" : it.title.trim();
            if (title.isEmpty()) title = XmppManager.displayName(it.peer);
            if (title == null || title.trim().isEmpty()) title = ctx.getString(R.string.remind_notify_title);
            String body = it.preview == null ? "" : it.preview.trim();
            if (body.isEmpty()) body = ctx.getString(R.string.remind_notify_title);
            int id = REMINDER_ID_BASE + Math.abs((it.id == null ? "" : it.id).hashCode() % 10000);

            Intent intent = new Intent(ctx, ChatKitChatActivity.class);
            intent.setAction(ACTION_OPEN_REMINDER);
            intent.setData(Uri.parse("hydra://notify/reminder/" + Uri.encode(it.id == null ? "" : it.id)));
            intent.putExtra(ChatKitChatActivity.EXTRA_PEER, it.peer);
            intent.putExtra(ChatKitChatActivity.EXTRA_TITLE, title);
            if (it.msgId != null && !it.msgId.isEmpty()) {
                intent.putExtra(ChatKitChatActivity.EXTRA_FOCUS_ID, it.msgId);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, id, intent, pendingFlags());

            Notification n = new NotificationCompat.Builder(ctx, CHANNEL_REMINDERS)
                    .setSmallIcon(R.drawable.ic_stat_hy)
                    .setColor(ContextCompat.getColor(ctx, R.color.hg_primary))
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setLargeIcon(appLargeIcon(ctx))
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setDefaults(NotificationCompat.DEFAULT_ALL)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .build();
            NotificationManagerCompat.from(ctx).notify(id, n);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "reminder failed: " + t);
        }
    }

    /** Cancel a chat notification (e.g. when the conversation is opened). */
    public static void clear(@NonNull Context ctx, @Nullable String peer) {
        if (peer == null) return;
        try {
            NotificationManagerCompat.from(ctx).cancel(idFor(peer));
            updateSummary(ctx);
        } catch (Throwable ignored) {}
    }

    /** Recompute the group summary / launcher badge from the current unread state. */
    public static void refreshSummary(@NonNull Context ctx) {
        try {
            init(ctx);
            updateSummary(ctx);
        } catch (Throwable ignored) {}
    }

    private static void updateSummary(Context ctx) {
        try {
            if (!canNotify(ctx)) return;
            int total = ChatStore.totalUnread();
            NotificationManagerCompat nm = NotificationManagerCompat.from(ctx);
            if (total <= 0) {
                nm.cancel(SUMMARY_ID);
                return;
            }
            Intent intent = new Intent(ctx, ChatsActivity.class);
            intent.setAction(ACTION_OPEN_CHATS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(ctx, SUMMARY_ID, intent, pendingFlags());

            Notification summary = new NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_stat_hy)
                    .setColor(ContextCompat.getColor(ctx, R.color.hg_primary))
                    .setLargeIcon(appLargeIcon(ctx))
                    .setContentTitle(ctx.getString(R.string.notify_summary_title))
                    .setContentText(ctx.getString(R.string.notify_unread, total))
                    .setNumber(total)
                    .setBadgeIconType(NotificationCompat.BADGE_ICON_SMALL)
                    .setGroup(GROUP)
                    .setGroupSummary(true)
                    .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                    .build();
            nm.notify(SUMMARY_ID, summary);
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "summary failed: " + t);
        }
    }

    /** App/chat icon shown in the expanded notification; status bar uses the mono v2 glyph. */
    /** Circular sender photo for the notification large icon (heads-up/shade),
     *  falling back to the app icon. Kicks off an avatar fetch when uncached so
     *  the next notification already carries the photo. */
    private static Bitmap senderLargeIcon(Context ctx, String peerJid) {
        try {
            Bitmap bmp = peerJid == null ? null : AvatarStore.load(ctx, peerJid);
            if (bmp == null) {
                DiagLog.i("NOTIFY", "avatar icon miss peer=" + peerJid + " (fetching)");
                if (peerJid != null && !peerJid.isEmpty()) {
                    try { XmppManager.get(ctx).fetchAvatar(peerJid); } catch (Throwable ignored) {}
                }
                return appLargeIcon(ctx);
            }
            int sizePx = Math.round(ctx.getResources().getDisplayMetrics().density * 56f);
            if (sizePx < 96) sizePx = 96;
            int side = Math.min(bmp.getWidth(), bmp.getHeight());
            if (side <= 0) return appLargeIcon(ctx);
            Bitmap square = Bitmap.createBitmap(bmp, (bmp.getWidth() - side) / 2,
                    (bmp.getHeight() - side) / 2, side, side);
            Bitmap scaled = square.getWidth() == sizePx ? square
                    : Bitmap.createScaledBitmap(square, sizePx, sizePx, true);
            if (scaled != square && square != bmp) square.recycle();
            Bitmap out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas = new android.graphics.Canvas(out);
            android.graphics.Path circle = new android.graphics.Path();
            circle.addCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, android.graphics.Path.Direction.CW);
            canvas.clipPath(circle);
            canvas.drawBitmap(scaled, 0, 0, null);
            if (scaled != bmp) scaled.recycle();
            DiagLog.i("NOTIFY", "avatar icon hit peer=" + peerJid);
            return out;
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "avatar icon failed peer=" + peerJid + ": " + t);
            return appLargeIcon(ctx);
        }
    }

    private static Bitmap appLargeIcon(Context ctx) {
        try {
            // New v2 app icon (round variant): the old foreground-only bitmap is
            // transparent white and practically invisible on a light shade.
            Bitmap src = BitmapFactory.decodeResource(ctx.getResources(), R.mipmap.ic_launcher_round);
            if (src == null) src = BitmapFactory.decodeResource(ctx.getResources(), R.mipmap.ic_launcher);
            if (src == null) src = BitmapFactory.decodeResource(ctx.getResources(), R.drawable.hydra_brand);
            if (src == null) return null;
            int sizePx = Math.round(ctx.getResources().getDisplayMetrics().density * 56f);
            if (sizePx < 96) sizePx = 96;
            int w = Math.max(1, src.getWidth());
            int h = Math.max(1, src.getHeight());
            int dstW, dstH;
            if (w >= h) { dstW = sizePx; dstH = Math.max(1, Math.round(sizePx * (float) h / w)); }
            else { dstH = sizePx; dstW = Math.max(1, Math.round(sizePx * (float) w / h)); }
            return Bitmap.createScaledBitmap(src, dstW, dstH, true);
        } catch (Throwable t) { return null; }
    }

    private static int idFor(String peer) {
        int h = peer == null ? 0 : peer.hashCode();
        return ID_BASE + Math.abs(h % 50000);
    }

    private static int pendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
    }

    /** RemoteInput fills the reply PendingIntent, so it must be mutable on 12+. */
    private static int replyPendingFlags() {
        return PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                        ? PendingIntent.FLAG_MUTABLE : 0);
    }

    /**
     * Quick actions under the notification: inline reply (direct chats only —
     * a channel reply would post to the whole channel) and "mark read".
     */
    private static void addQuickActions(Context ctx, NotificationCompat.Builder b,
                                        String peer, int notificationId) {
        if (peer == null) return;
        try {
            boolean channel = ChatStore.isChannel(peer);
            if (!channel) {
                Intent reply = new Intent(ctx, NotificationActionReceiver.class);
                reply.setAction(NotificationActionReceiver.ACTION_REPLY);
                reply.putExtra(NotificationActionReceiver.EXTRA_PEER, peer);
                PendingIntent replyPi = PendingIntent.getBroadcast(ctx,
                        notificationId + 101, reply, replyPendingFlags());
                RemoteInput input = new RemoteInput.Builder(NotificationActionReceiver.KEY_REPLY_TEXT)
                        .setLabel(ctx.getString(R.string.notify_reply_hint))
                        .build();
                b.addAction(new NotificationCompat.Action.Builder(
                        R.drawable.ic_notif_reply,
                        ctx.getString(R.string.notify_action_reply), replyPi)
                        .addRemoteInput(input)
                        .setAllowGeneratedReplies(true)
                        .build());
            }
            Intent read = new Intent(ctx, NotificationActionReceiver.class);
            read.setAction(NotificationActionReceiver.ACTION_MARK_READ);
            read.putExtra(NotificationActionReceiver.EXTRA_PEER, peer);
            PendingIntent readPi = PendingIntent.getBroadcast(ctx,
                    notificationId + 102, read, pendingFlags());
            b.addAction(new NotificationCompat.Action.Builder(
                    R.drawable.ic_notif_check,
                    ctx.getString(R.string.notify_action_read), readPi).build());
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "quick actions failed: " + t);
        }
    }

    /** Strip paired markdown markers (**bold**, ~~strike~~, `code`) for one-line previews. */
    private static String stripMarkdownMarkers(String t) {
        if (t == null || t.isEmpty()) return t == null ? "" : t;
        String out = t;
        out = out.replaceAll("\\*\\*(.+?)\\*\\*", "$1");
        out = out.replaceAll("__([^_]+)__", "$1");
        out = out.replaceAll("~~(.+?)~~", "$1");
        out = out.replaceAll("`([^`]+)`", "$1");
        return out.trim();
    }
}
