package com.haligali.messenger.ui;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.DraftStore;
import com.haligali.messenger.util.MediaStore;
import com.haligali.messenger.ui.RichText;

/**
 * Sending-side logic extracted from {@link ChatKitChatActivity} as part of
 * remediation {@code 2.1.3.a}.
 * <p>
 * Holds only the XMPP send operations and reply resolution. UI concerns
 * (toasts, input clearing, panel collapse, record UI reset) stay in the
 * activity and are reported back through {@link Callback}, so this class has
 * no direct dependency on Android views.
 */
public class MessageSender {
    public interface Callback {
        void onSent(boolean ok);
        void onError(String msg);
        void showToast(int resId);
        void showToast(String text);
    }

    private final Context ctx;
    private final XmppManager xmpp;
    private final String peer;
    private volatile boolean silentPost;
    private final Callback cb;
    private final Handler ui = new Handler(Looper.getMainLooper());

    public MessageSender(Context ctx, XmppManager xmpp, String peer, boolean silentPost, Callback cb) {
        this.ctx = ctx;
        this.xmpp = xmpp;
        this.peer = peer;
        this.silentPost = silentPost;
        this.cb = cb;
    }

    /** The silent-post toggle can change after the sender is constructed. */
    public void setSilentPost(boolean silent) {
        this.silentPost = silent;
    }

    /**
     * Send (or edit) a text message. Returns the reply id+preview used.
     *
     * <p>{@code html} is the safe HTML subset already produced by
     * {@link RichText#toHtml(CharSequence)} at the call site. Serializing it a
     * second time here escaped the tags ({@code <b>} became {@code &lt;b&gt;}),
     * so formatted text reached both sides as visible markup instead of bold /
     * italic. Keep the single serialization at the call site.
     */
    @NonNull public String[] sendText(@Nullable String html, @Nullable Msg editingMsg, @NonNull Msg replyTarget, @NonNull Callback cb) {
        final String finalHtml = html == null ? "" : html.trim();
        String[] reply = captureReplyForSend(replyTarget);

        if (editingMsg != null) {
            final Msg target = editingMsg;
            final String editedText = html;
            new Thread(() -> {
                boolean ok = xmpp.editMessage(peer, target.id, editedText);
                try { xmpp.sendChatState(peer, "active"); } catch (Throwable t) { DiagLog.w("SEND", "chatState after send: " + t); }
                // Callback touches the input/UI, so BOTH callbacks must run on
                // the main thread (calling onError from this worker crashed with
                // CalledFromWrongThreadException).
                ui.post(() -> {
                    cb.onSent(ok);
                    if (!ok) cb.onError(ctx.getString(R.string.err_no_connection));
                });
            }, "send-edit").start();
            return reply;
        }

        new Thread(() -> {
            boolean ok = xmpp.sendMessage(peer, finalHtml, reply[0], reply[1], silentPost);
            // A message that stays in the resend queue is not a failed send:
            // the bubble shows the clock and the text must not come back into
            // the input, or the user types it twice.
            boolean queued = !ok && xmpp.wasLastSendQueued();
            try { xmpp.sendChatState(peer, "active"); } catch (Throwable t) { DiagLog.w("SEND", "chatState after send: " + t); }
            if (ok) com.haligali.messenger.util.Metrics.messageSent();
            ui.post(() -> {
                cb.onSent(ok || queued);
                if (!ok && !queued) cb.onError(null); // reason shown by XmppManager.onError()
            });
        }, "send-text").start();
        return reply;
    }

    /** Send a media attachment. */
    public void sendMedia(@NonNull Uri uri, @NonNull String kind, @NonNull String caption, boolean noCompress) {
        sendMedia(uri, kind, caption, noCompress, null, null, cb);
    }

    /** Send a media attachment with a reply quote and an explicit callback. */
    public void sendMedia(@NonNull Uri uri, @NonNull String kind, @NonNull String caption, boolean noCompress,
                          @NonNull String replyId, @NonNull String replyPrev, @NonNull Callback cb) {
        new Thread(() -> {
            try {
                Uri sendUri = uri;
                long dur = 0;
                String sendKind = kind;
                if (MediaStore.KIND_IMAGE.equals(kind) && !noCompress) {
                    Uri compressed = null;
                    try { compressed = MediaStore.compressImage(ctx, uri, 1600, 82); } catch (Throwable ignored) {}
                    if (compressed != null && readable(compressed)) sendUri = compressed;
                    else sendUri = uri;
                } else if (MediaStore.KIND_VIDEO.equals(kind) || MediaStore.KIND_AUDIO.equals(kind)) {
                    dur = readDurationMs(sendUri);
                }
                DiagLog.i("UI", "sendMedia kind=" + sendKind + " noCompress=" + noCompress
                        + " uri=" + (sendUri == null ? "null" : sendUri.getScheme()));
                xmpp.sendMedia(peer, sendUri, sendKind, caption, dur, null, silentPost, noCompress,
                        replyId, replyPrev);
                com.haligali.messenger.util.Metrics.messageSent();
                ui.post(() -> cb.onSent(true));
            } catch (Throwable t) {
                DiagLog.e("UI", "sendMedia failed: " + t);
                ui.post(() -> cb.onError("Не отправлено: " + (t.getMessage() == null ? t.toString() : t.getMessage())));
            }
        }, "send-media").start();
    }

    /** Send a voice recording preview file. */
    public void sendRecording(@NonNull Uri uri, long duration, @NonNull String waveform) {
        sendRecording(uri, duration, waveform, null, null, cb);
    }

    /** Send a voice recording with a reply quote and an explicit callback. */
    public void sendRecording(@NonNull Uri uri, long duration, @NonNull String waveform,
                              @NonNull String replyId, @NonNull String replyPrev, @NonNull Callback cb) {
        new Thread(() -> {
            xmpp.sendMedia(peer, uri, MediaStore.KIND_VOICE, "", duration, waveform,
                    false, false, replyId, replyPrev);
            com.haligali.messenger.util.Metrics.messageSent();
            ui.post(() -> cb.onSent(true));
        }, "send-voice").start();
    }

    /** Send a sticker. */
    public void sendSticker(@Nullable String value) {
        if (value == null || value.isEmpty()) return;
        xmpp.sendMessage(peer, value);
    }

    /** Resolve the reply id + preview for the current reply target. */
    @NonNull public String[] captureReplyForSend(@Nullable Msg replyTarget) {
        if (replyTarget == null) return new String[]{null, null};
        String id = replyTarget.id;
        String prev = replyAuthor(replyTarget) + "\u241F" + msgPreview(replyTarget);
        return new String[]{id, prev};
    }

    public void clearDraft() {
        DraftStore.clear(ctx, peer);
    }

    private boolean readable(Uri u) {
        if (u == null) return false;
        try {
            android.content.res.AssetFileDescriptor afd = ctx.getContentResolver().openAssetFileDescriptor(u, "r");
            if (afd == null) return false;
            try { afd.close(); } catch (Throwable ignored) {}
            return true;
        } catch (Throwable t) { return false; }
    }

    private long readDurationMs(Uri uri) {
        android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? 0 : Long.parseLong(d);
        } catch (Throwable t) { return 0; }
        finally { try { mmr.release(); } catch (Throwable ignored) {} }
    }

    private String replyAuthor(Msg msg) {
        if (msg == null) return ctx.getString(R.string.msg_reply_quote);
        return XmppManager.replyAuthorName(msg, peer);
    }

    private String msgPreview(Msg msg) {
        if (msg == null) return "";
        if (msg.deletedForAll) return ctx.getString(R.string.msg_reply_message);
        if (msg.mediaKind != null && !"text".equals(msg.mediaKind)) {
            String label = MediaStore.displayLabel(msg);
            return label != null ? label : ctx.getString(R.string.msg_reply_message);
        }
        if (msg.text != null && !msg.text.isEmpty()) return RichText.toPlain(msg.text).replace("\n", " ");
        return ctx.getString(R.string.msg_reply_message);
    }
}
