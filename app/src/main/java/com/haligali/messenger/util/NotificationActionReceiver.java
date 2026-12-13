package com.haligali.messenger.util;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import androidx.core.app.RemoteInput;

import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;

/**
 * Handles the quick actions on a message notification.
 *
 * <p>{@link #ACTION_REPLY} carries the text typed straight into the notification
 * (inline reply), sends it and marks the chat read. {@link #ACTION_MARK_READ}
 * only clears the unread state. Both are broadcasts so they also work while the
 * app is in the background.</p>
 */
public class NotificationActionReceiver extends BroadcastReceiver {

    public static final String ACTION_REPLY = "com.haligali.messenger.notif.REPLY";
    public static final String ACTION_MARK_READ = "com.haligali.messenger.notif.MARK_READ";
    public static final String EXTRA_PEER = "peer";
    public static final String KEY_REPLY_TEXT = "reply_text";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (ctx == null || intent == null) return;
        String action = intent.getAction();
        String peer = intent.getStringExtra(EXTRA_PEER);
        if (peer == null || peer.trim().isEmpty()) return;
        try {
            ChatStore.init(ctx);
            if (ACTION_REPLY.equals(action)) {
                CharSequence typed = readReplyText(intent);
                String text = typed == null ? "" : typed.toString().trim();
                DiagLog.i("NOTIFY", "inline reply peer=" + peer + " len=" + text.length());
                if (!text.isEmpty()) {
                    try {
                        boolean sent = XmppManager.get(ctx).sendMessage(peer, text);
                        DiagLog.i("NOTIFY", "inline reply sent=" + sent);
                    } catch (Throwable t) {
                        DiagLog.w("NOTIFY", "inline reply failed: " + t);
                    }
                }
                markRead(ctx, peer);
            } else if (ACTION_MARK_READ.equals(action)) {
                DiagLog.i("NOTIFY", "mark read peer=" + peer);
                markRead(ctx, peer);
            }
        } catch (Throwable t) {
            DiagLog.w("NOTIFY", "action failed: " + t);
        }
    }

    private static CharSequence readReplyText(Intent intent) {
        try {
            Bundle results = RemoteInput.getResultsFromIntent(intent);
            if (results == null) return null;
            return results.getCharSequence(KEY_REPLY_TEXT);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void markRead(Context ctx, String peer) {
        try {
            ChatStore.markRead(peer);
        } catch (Throwable ignored) {}
        try {
            Notifier.clear(ctx, peer);
        } catch (Throwable ignored) {}
    }
}
