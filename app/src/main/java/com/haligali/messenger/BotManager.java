package com.haligali.messenger;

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

    private final XmppManager xmpp;
    private final Context ctx;

    BotManager(XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
    }

    /** Bot inline-keyboard callback: tell the bot peer which button was pressed (plain control, like HGDEL1). */
    public void sendCallbackTo(String peer, String msgId, String data) {
        if (peer == null || msgId == null || data == null) return;
        xmpp.sendControlReliableAsync(peer, "HGCB1:" + msgId + ":" + data, "BOTBTN");
    }

    /** Send a BotFather command as the signed-in owner (profile management in the app). */
    public boolean sendBotFatherCommand(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        return xmpp.sendMessage("botfather@localhost", text);
    }

    /** Report a message to the moderation queue (BotFather stores it for the admin panel). */
    public void reportMessage(Msg msg, String reason, String comment) {
        if (msg == null || msg.peer == null) return;
        String room = XmppManager.isConferenceJid(msg.peer) ? msg.peer : "";
        String preview = "";
        try {
            preview = RichText.toPlain(msg.text == null ? "" : msg.text)
                    .replace("\n", " ").trim();
            if (preview.length() > 200) preview = preview.substring(0, 200);
        } catch (Throwable ignored) {}
        sendReportJson(msg.peer, room, msg.id == null ? "" : msg.id, preview, reason, comment);
    }

    /** Report a whole user/channel (no specific message). True when queued to the bot. */
    public boolean reportTarget(String targetJid, String roomJid, String reason, String comment) {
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
            xmpp.sendControlReliableAsync("botfather@localhost", "HGREPORT1:" + o.toString(), "REPORT");
            return true;
        } catch (Throwable t) {
            DiagLog.w("REPORT", "build failed: " + t);
            return false;
        }
    }

    /** Rate a bot 1..5; BotFather stores one rating per user (HGRATE1 control). */
    public void sendBotRating(String botName, int score) {
        if (botName == null || score < 1 || score > 5) return;
        String clean = botName.trim().toLowerCase(java.util.Locale.ROOT);
        int at = clean.indexOf('@');
        if (at > 0) clean = clean.substring(0, at);
        if (clean.isEmpty()) return;
        xmpp.sendControlReliableAsync("botfather@localhost", "HGRATE1:" + clean + ":" + score, "RATE");
    }
}
