package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;

import com.haligali.messenger.model.Msg;
import com.haligali.messenger.ui.RichText;
import com.haligali.messenger.util.DiagLog;

import org.json.JSONObject;

/**
 * Bot-related XMPP operations: BotFather commands, reports, ratings and
 * inline-keyboard callbacks. Extracted from {@link XmppManager}
 * (section 2.1.1.b of the remediation plan).
 * <p>
 * Holds no connection state of its own — all stanzas go through the owning
 * {@link XmppManager} (which keeps the same public API as thin delegates).
 */
public final class BotManager {

    /** Minimal transport used by BotManager; lets unit tests observe stanzas. */
    interface Transport {
        void sendControlReliableAsync(@NonNull String peer, @NonNull String body, @NonNull String tag);
        boolean sendMessage(@NonNull String toBareJid, @NonNull String text);
    }

    private final XmppManager xmpp;
    private final Context ctx;
    private final Transport transport;

    BotManager(@NonNull XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
        this.transport = new Transport() {
            @Override public void sendControlReliableAsync(@NonNull String peer, @NonNull String body, @NonNull String tag) {
                BotManager.this.xmpp.sendControlReliableAsync(peer, body, tag);
            }
            @Override public boolean sendMessage(@NonNull String toBareJid, @NonNull String text) {
                return BotManager.this.xmpp.sendMessage(toBareJid, text);
            }
        };
    }

    /** Test seam: run the manager against a fake transport without XMPP. */
    BotManager(@NonNull Transport transport) {
        this.xmpp = null;
        this.ctx = null;
        this.transport = transport;
    }

    /**
     * Sends a bot inline-keyboard callback to a bot peer.
     *
     * <p>Delivers a plain control stanza ({@code HGCB1:<msgId>:<data>}), same
     * transport shape as other bot controls.</p>
     *
     * @param peer  bare JID of the bot
     * @param msgId original message id the button belongs to
     * @param data  callback payload from the button
     */
    public void sendCallbackTo(@Nullable String peer, @Nullable String msgId, @Nullable String data) {
        if (peer == null || msgId == null || data == null) return;
        transport.sendControlReliableAsync(peer, "HGCB1:" + msgId + ":" + data, "BOTBTN");
    }

    /**
     * Sends a BotFather command as the signed-in owner.
     *
     * @param text command text (e.g. {@code /newbot ...})
     * @return {@code true} if the message was accepted for sending
     */
    public boolean sendBotFatherCommand(@Nullable String text) {
        if (text == null || text.trim().isEmpty()) return false;
        return transport.sendMessage("botfather_bot@localhost", text);
    }

    /**
     * Reports a specific message to the moderation queue (BotFather stores it for the admin panel).
     *
     * @param msg     message to report (peer/id/text are used)
     * @param reason  short reason code (e.g. {@code spam}, {@code other})
     * @param comment optional user comment
     */
    public void reportMessage(@Nullable Msg msg, @NonNull String reason, @NonNull String comment) {
        if (msg == null || msg.peer == null) return;
        String room = XmppManager.isConferenceJid(msg.peer) ? msg.peer : "";
        String preview = "";
        try {
            preview = RichText.toPlain(msg.text == null ? "" : msg.text)
                    .replace("\n", " ").trim();
            if (preview.length() > 200) preview = preview.substring(0, 200);
        } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("BOT", "ignored: " + t); }
        sendReportJson(msg.peer, room, msg.id == null ? "" : msg.id, preview, reason, comment);
    }

    /**
     * Reports a user or channel without binding to a specific message.
     *
     * @param targetJid reported user/channel JID
     * @param roomJid   room context, or empty string when not applicable
     * @param reason    short reason code
     * @param comment   optional user comment
     * @return {@code true} when the report was queued/sent to BotFather
     */
    public boolean reportTarget(@Nullable String targetJid, @Nullable String roomJid, @NonNull String reason, @NonNull String comment) {
        if (targetJid == null || targetJid.isEmpty()) return false;
        return sendReportJson(targetJid, roomJid == null ? "" : roomJid, "", "", reason, comment);
    }

    private boolean sendReportJson(String targetJid, String roomJid, String messageId,
                                   String preview, String reason, String comment) {
        try {
            JSONObject o = new JSONObject();
            o.put("targetJid", targetJid);
            o.put("roomJid", roomJid == null ? "" : roomJid);
            o.put("messageId", messageId == null ? "" : messageId);
            o.put("preview", preview == null ? "" : preview);
            o.put("reason", reason == null ? "other" : reason);
            o.put("comment", comment == null ? "" : comment);
            // Reliable: sent now when online, queued in hg_pending_controls
            // otherwise and flushed after login — BotFather always gets it.
            transport.sendControlReliableAsync("botfather_bot@localhost", "HGREPORT1:" + o.toString(), "REPORT");
            return true;
        } catch (Throwable t) {
            DiagLog.w("REPORT", "build failed: " + t);
            return false;
        }
    }

    /**
     * Sends a bot rating (1..5) to BotFather.
     *
     * <p>BotFather stores one rating per user ({@code HGRATE1} control).</p>
     *
     * @param botName bot name or JID
     * @param score   rating in range 1..5
     */
    public void sendBotRating(@Nullable String botName, int score) {
        if (botName == null || score < 1 || score > 5) return;
        String clean = botName.trim().toLowerCase(java.util.Locale.ROOT);
        int at = clean.indexOf('@');
        if (at > 0) clean = clean.substring(0, at);
        if (clean.isEmpty()) return;
        transport.sendControlReliableAsync("botfather_bot@localhost", "HGRATE1:" + clean + ":" + score, "RATE");
    }

    /**
     * Sends a bot review/comment to BotFather (HGREVIEW1 control).
     *
     * @param botName bot name or JID
     * @param text    review text (up to 500 chars)
     */
    public void sendBotReview(@Nullable String botName, @Nullable String text) {
        if (botName == null || text == null) return;
        String clean = botName.trim().toLowerCase(java.util.Locale.ROOT);
        int at = clean.indexOf('@');
        if (at > 0) clean = clean.substring(0, at);
        if (clean.isEmpty()) return;
        String body = text.trim();
        if (body.isEmpty()) return;
        if (body.length() > 500) body = body.substring(0, 500);
        transport.sendControlReliableAsync("botfather_bot@localhost", "HGREVIEW1:" + clean + ":" + body, "REVIEW");
    }
}
