package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.ui.RichText;
import com.haligali.messenger.util.ClearedStore;
import com.haligali.messenger.util.DeletedChatsStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.MediaStore;
import com.haligali.messenger.util.Notifier;
import com.haligali.messenger.util.OmemoSupport;

import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smack.packet.XmlElement;
import org.jivesoftware.smack.packet.StandardExtensionElement;
import org.jivesoftware.smackx.delay.packet.DelayInformation;
import org.jxmpp.jid.EntityFullJid;
import org.jxmpp.jid.Jid;

import org.json.JSONObject;

import java.security.GeneralSecurityException;
import java.security.PublicKey;

/**
 * Processing of incoming XMPP message stanzas. Extracted from
 * {@link XmppManager} (section 2.1.1.d of the remediation plan).
 * <p>
 * Holds no connection state — all XmppManager members are accessed through the
 * owning {@link XmppManager} instance, which keeps the same public API as thin
 * delegates. Call sites are unchanged.
 */
public final class MessageProcessor {

    private final XmppManager xmpp;
    private final Context ctx;

    MessageProcessor(XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
    }

    /** Main entry point: process one incoming stanza (live, MAM replay or carbon). */
    public void processStanza(@NonNull Stanza stanza, @Nullable String stableId, long timestampOverride,
                              boolean archived, boolean timestampKnown, boolean archiveTimeline,
                              boolean fromArchive) {
        if (!(stanza instanceof Message)) return;
        Message m = (Message) stanza;
        // A stanza error echoes the original body. It is a delivery failure,
        // not an incoming message: storing its body polluted chats and made
        // room control bodies (HGENC1:on) look like new events.
        if (m.getType() == Message.Type.error) {
            com.haligali.messenger.util.DiagLog.w("SEND", "stanza error from=" + m.getFrom()
                    + " id=" + m.getStanzaId() + " err=" + m.getError() + " body=" + m.getBody());
            // A rejected stanza must not keep looking "sent" (single ✓): mark the
            // local outgoing copy failed so the UI shows "!" and the user can retry.
            String failedId = m.getStanzaId();
            if (failedId != null && !failedId.isEmpty()) {
                boolean marked = com.haligali.messenger.data.ChatStore.markFailedById(failedId);
                com.haligali.messenger.util.DiagLog.w("SEND", "delivery rejected id=" + failedId
                        + " markedFailed=" + marked);
            }
            return;
        }
        // Server room-lifecycle notifications travel as headline messages from
        // events@<domain>. They are consumed by XmppManager.roomEventsListener;
        // storing them here created a bogus "events" chat full of raw JSON,
        // unread badges and push notifications.
        if (m.getType() == Message.Type.headline) return;
        org.jxmpp.jid.Jid evFrom = m.getFrom();
        if (evFrom != null && evFrom.getLocalpartOrNull() != null
                && "events".equalsIgnoreCase(evFrom.getLocalpartOrNull().toString())) return;
        // XEP-0184 delivery receipts: <received xmlns='urn:xmpp:receipts' id='...'/>
        // Smack parses this as DeliveryReceipt (not a generic extension), and
        // its manager listener normally applies it; handling both shapes here
        // keeps the checkmark working even if the manager missed the stanza.
        try {
            org.jivesoftware.smackx.receipts.DeliveryReceipt receipt =
                    m.getExtension(org.jivesoftware.smackx.receipts.DeliveryReceipt.class);
            String deliveredId = receipt == null ? null : receipt.getId();
            if (deliveredId == null || deliveredId.isEmpty()) {
                org.jivesoftware.smack.packet.XmlElement re = m.getExtensionElement("received", "urn:xmpp:receipts");
                if (re instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                    deliveredId = ((org.jivesoftware.smack.packet.StandardExtensionElement) re).getAttributeValue("id");
                }
            }
            if (deliveredId != null && !deliveredId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.markDelivered(deliveredId);
                com.haligali.messenger.util.DiagLog.i("RECV", "delivery receipt id=" + deliveredId);
            }
        } catch (Throwable receiptErr) {
            com.haligali.messenger.util.DiagLog.w("RECV", "receipt parse failed: " + receiptErr);
        }
        // Chat markers: <displayed xmlns='urn:xmpp:chat-markers:0' id='...'/>
        // smack-experimental registers a typed provider for these, so reading
        // only StandardExtensionElement silently missed every displayed marker
        // (the two green ticks never appeared on the sender).
        try {
            org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements.DisplayedExtension displayed =
                    m.getExtension(org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements.DisplayedExtension.class);
            String readId = displayed == null ? null : displayed.getId();
            if (readId == null || readId.isEmpty()) {
                org.jivesoftware.smack.packet.XmlElement de = m.getExtensionElement("displayed", "urn:xmpp:chat-markers:0");
                if (de instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                    readId = ((org.jivesoftware.smack.packet.StandardExtensionElement) de).getAttributeValue("id");
                }
            }
            if (readId != null && !readId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.markReadById(readId);
                com.haligali.messenger.util.DiagLog.i("RECV", "displayed marker id=" + readId);
            }
        } catch (Throwable ignored) {}
        // Chat states
        try {
            String fromBare = m.getFrom() != null ? xmpp.bare(m.getFrom().toString()) : "";
            if (!fromBare.isEmpty()) {
                if (m.getExtensionElement("composing", "http://jabber.org/protocol/chatstates") != null) {
                    com.haligali.messenger.data.ChatStore.setTyping(fromBare, true);
                } else if (m.getExtensionElement("paused", "http://jabber.org/protocol/chatstates") != null
                        || m.getExtensionElement("active", "http://jabber.org/protocol/chatstates") != null
                        || m.getExtensionElement("gone", "http://jabber.org/protocol/chatstates") != null) {
                    com.haligali.messenger.data.ChatStore.setTyping(fromBare, false);
                }
            }
        } catch (Throwable ignored) {}

        String body = m.getBody();
        // PEP/pubsub control stanzas (type=normal, no body) are extremely chatty
        // (key announcements, presence floods). They aren't chat messages and
        // logging every one buries real send/recv markers, so skip them.
        boolean noiseStanza = (body == null || body.isEmpty()) && m.getType() != org.jivesoftware.smack.packet.Message.Type.chat
                && m.getType() != org.jivesoftware.smack.packet.Message.Type.groupchat;
        if (!noiseStanza) {
            String preview = body == null ? "null" : (body.length() > 14 ? body.substring(0, 14) : body);
            com.haligali.messenger.util.DiagLog.i("RECV", "raw from=" + m.getFrom() + " to=" + m.getTo()
                    + " type=" + m.getType() + " id=" + (stableId != null ? stableId : m.getStanzaId())
                    + " body=" + preview);
        }
        Jid from = m.getFrom();
        Jid to = m.getTo();
        String fromBare = from != null ? xmpp.bare(from.toString()) : "";
        String toBare = to != null ? xmpp.bare(to.toString()) : "";
        String self = xmpp.ownBareJid();
        boolean outgoing = fromBare.equalsIgnoreCase(self);
        String peer = xmpp.normalizeJid(outgoing ? toBare : fromBare);
        boolean conference = xmpp.isConferenceJid(peer);
        // Read markers broadcast in a room have no body. Never let one turn
        // into an empty chat post or an unread counter bump.
        if (conference && (body == null || body.isEmpty())) return;
        String mucNick = null;
        if (conference && from != null) {
            try {
                String fs = from.toString();
                int slash = fs.indexOf('/');
                if (slash >= 0 && slash + 1 < fs.length()) mucNick = fs.substring(slash + 1);
            } catch (Throwable ignored) {}
        }
        // Carbon copies of our own stanzas (XEP-0280) must never be processed
        // or answered: they are echoes, not new messages. MAM copies are a
        // different thing and must be processed (see fromArchive).
        if (xmpp.isOwnCarbonCopy(outgoing, fromArchive)) {
            return;
        }
        // Skip messages to/from ourselves (self-messages, MAM echoes of our own
        // stanzas with an empty/to-self recipient) — they must never create a
        // "chat with alice" inside alice's app.
        if (peer.isEmpty() || peer.equalsIgnoreCase(self) || fromBare.equalsIgnoreCase(toBare)) return;
        if (conference) {
            // A room stanza always comes from the room occupant JID, so the
            // direct from==self test above is false. The sender is us when the
            // occupant nick is our room nickname; otherwise our own posts read
            // as incoming unread messages (and carry no author on replay).
            try {
                String ownNick = (xmpp.username == null || xmpp.username.trim().isEmpty()) ? "user" : xmpp.username.trim();
                if (mucNick != null && mucNick.equalsIgnoreCase(ownNick)) outgoing = true;
            } catch (Throwable ignored) {}
        }
        // A chat the user explicitly deleted must never be recreated by an
        // archive replay. A LIVE message from that peer, however, is a new
        // conversation start: resurrect the chat instead of silently eating
        // every future message from them (users reported messages from old
        // contacts vanishing after the chat had been deleted long before).
        if (ctx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, peer)) {
            if (archived || outgoing) return;
            com.haligali.messenger.util.DeletedChatsStore.forget(ctx, peer);
            com.haligali.messenger.util.DiagLog.i("RECV", "resurrected deleted peer on live message peer=" + peer);
        }
        // Blocked peers (XEP-0191): drop before retraction/control handling —
        // a blocked user must not edit, delete, react, or message into view.
        if (!outgoing && !xmpp.isConferenceJid(peer) && xmpp.isBlockedPeer(peer)) {
            com.haligali.messenger.util.DiagLog.i("BLOCK", "dropped incoming from blocked peer=" + peer);
            return;
        }
        // Messages the user cleared must not come back from live delivery or
        // server archive replay. Old server entries stay stored server-side but
        // are filtered per participant instead of re-entering this chat.
        // This runs BEFORE any decryption: an OMEMO/legacy ciphertext has a
        // single-use key, so decrypting a cleared replay can only burn work and
        // report a false "key is broken" failure (seen as a storm of "could not
        // decrypt" while the archive sync walked a cleared chat).
        long clearCheckTimestamp = timestampOverride;
        if (clearCheckTimestamp <= 0L) {
            try {
                DelayInformation di = DelayInformation.from(m);
                if (di != null && di.getStamp() != null) clearCheckTimestamp = di.getStamp().getTime();
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("CLEAR", "delay info parse failed: " + t);
            }
        }
        if (clearCheckTimestamp <= 0L && !archived) clearCheckTimestamp = System.currentTimeMillis();
        if (clearCheckTimestamp > 0L
                && ClearedStore.isCleared(ctx, peer, clearCheckTimestamp)) {
            com.haligali.messenger.util.DiagLog.i("CLEAR", "skip cleared message peer=" + peer
                    + " timestamp=" + clearCheckTimestamp + " id=" + (stableId != null ? stableId : m.getStanzaId()));
            return;
        }
        // Call signaling is a plaintext control body between two users. It
        // must reach the call manager and never become a chat message, an
        // unread counter or a reaction target. Only LIVE stanzas may start a
        // call: archived/MAM replays and history syncs must never resurrect
        // old offers as phantom calls.
        if (body != null && body.startsWith(xmpp.CALL_PREFIX)) {
            // Ignore offers that arrive during the first seconds after a
            // (re)connect: that is the offline/MAM sync window, not a live call.
            // The window only guards against archived/stale offers being
            // replayed on reconnect. Answers and hang-ups for a call we just
            // started are live and must always pass through.
            boolean isOffer = false;
            try {
                String payload = body.substring(xmpp.CALL_PREFIX.length()).trim();
                isOffer = "offer".equals(new JSONObject(payload).optString("a", ""));
            } catch (Exception ignored) {}
            boolean initialSyncWindow = isOffer && System.currentTimeMillis()
                    - com.haligali.messenger.XmppManager.lastConnectedAt < 15_000L;
            if (!outgoing && !conference && !archived && !fromArchive && !initialSyncWindow) {
                long callTs = timestampOverride > 0L ? timestampOverride : xmpp.tsOf(m);
                try {
                    com.haligali.messenger.call.CallManager.get(ctx)
                            .onSignal(peer, body.substring(xmpp.CALL_PREFIX.length()).trim(), callTs);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CALL", "signal handling failed: " + t);
                }
            }
            return;
        }
        // OMEMO stanzas must never fall through to plain handling: their
        // <body> is the standard "your client doesn't seem to support
        // OMEMO" fallback text. Storing it pollutes the chat AND, sharing
        // the stanza id, makes the later decrypted copy a dedupe skip —
        // the real text was lost (seen with dslonim -> alice while
        // alice -> dslonim decrypted fine). Decrypt directly here: this
        // covers the listener-order race and MAM replay, which never
        // passes through Smack's OMEMO listener at all. On failure the
        // fallback becomes an honest placeholder that a later successful
        // decrypt replaces in place.
        if (!xmpp.isConferenceJid(peer) && com.haligali.messenger.util.OmemoSupport.hasOmemoElement(m)) {
            String sid = stableId != null ? stableId : m.getStanzaId();
            com.haligali.messenger.model.Msg existing = sid == null ? null : ChatStore.getMessage(peer, sid);
            boolean realStored = existing != null && existing.text != null
                    && !isHealableOmemoPlaceholder(existing.text);
            if (realStored) return; // OMEMO listener already delivered the plaintext
            if (com.haligali.messenger.util.OmemoSupport.get().tryDecrypt(m, outgoing ? self : fromBare)) return;
            // Честный placeholder: старое сообщение могло быть не зашифровано на это устройство,
            // либо локальная OMEMO-сессия устарела/повреждена.
            body = com.haligali.messenger.util.Str.get(R.string.msg_omemo_decode_failed);
        }
        // Standard retraction (XEP-0424/0425): carries no body, so it must be
        // handled before the empty-body return below. Same gating as the
        // HGDEL1 control: in rooms only the author or a manager may retract;
        // in DM a peer can only retract incoming (their own) messages.
        {
            String[] retract = xmpp.parseRetract(m);
            if (retract != null && retract[0] != null && !retract[0].isEmpty()) {
                String targetId = retract[0];
                boolean allowed;
                if (xmpp.isConferenceJid(peer)) {
                    allowed = xmpp.retractionAllowed(peer, m, targetId);
                } else {
                    allowed = true;
                    try {
                        com.haligali.messenger.model.Msg target =
                                com.haligali.messenger.data.ChatStore.getMessage(peer, targetId);
                        if (target != null && target.outgoing) allowed = false;
                    } catch (Throwable t) {
                        // Fail closed: applying a retraction we cannot authorise
                        // would erase a message we may have sent ourselves.
                        allowed = false;
                        com.haligali.messenger.util.DiagLog.w("DELETE",
                                "retraction authorisation failed, dropped id=" + targetId + ": " + t);
                    }
                }
                if (allowed) {
                    com.haligali.messenger.data.ChatStore.deleteMessageForAll(peer, targetId);
                    com.haligali.messenger.util.DiagLog.i("DELETE",
                            "standard retraction applied peer=" + peer + " id=" + targetId
                            + " moderated=" + retract[1]);
                } else {
                    com.haligali.messenger.util.DiagLog.w("DELETE",
                            "standard retraction dropped peer=" + peer + " id=" + targetId);
                }
                return;
            }
        }
        // Room OMEMO posts carry no <body> (only the <encrypted> element). If the
        // OMEMO MUC listener could not decrypt one (older client, missing device
        // list), it used to vanish without a trace. Store a visible placeholder
        // so the user sees that a message arrived; the listener heals it in place
        // if decryption succeeds later.
        if ((body == null || body.isEmpty()) && xmpp.isConferenceJid(peer)
                && com.haligali.messenger.util.OmemoSupport.hasOmemoElement(m)) {
            // Archived (MAM) room OMEMO posts never pass Smack's live OMEMO
            // listener, so decrypt them here directly. Without this every
            // archived encrypted group post stayed as the "не удалось
            // расшифровать" placeholder forever.
            if (archived || fromArchive) {
                String decrypted = xmpp.decryptArchivedMucOmemo(peer, m);
                if (decrypted != null) body = decrypted;
            }
        }
        if ((body == null || body.isEmpty()) && xmpp.isConferenceJid(peer)
                && com.haligali.messenger.util.OmemoSupport.hasOmemoElement(m)) {
            String sid = stableId != null ? stableId : m.getStanzaId();
            if (sid != null && !sid.isEmpty()
                    && !com.haligali.messenger.data.ChatStore.hasMessage(peer, sid) && !com.haligali.messenger.data.ChatStore.isDeletedId(sid)) {
                // Честный placeholder: сообщение могло быть не зашифровано на это устройство или сессия устарела.
                com.haligali.messenger.model.Msg ph =
                        new com.haligali.messenger.model.Msg(peer, false, com.haligali.messenger.util.Str.get(R.string.msg_omemo_decode_failed), true);
                ph.id = sid;
                long ts = xmpp.tsOf(m);
                ph.timestamp = ts > 0L ? ts : System.currentTimeMillis();
                try {
                    if (m.getFrom() != null) {
                        String fs = m.getFrom().toString();
                        int slash = fs.indexOf('/');
                        if (slash >= 0 && slash + 1 < fs.length()) ph.author = fs.substring(slash + 1);
                    }
                } catch (Throwable ignored) {}
                if (com.haligali.messenger.data.ChatStore.addMessage(ph)) xmpp.emitMessage(ph);
                com.haligali.messenger.util.DiagLog.w("OMEMO",
                        "room omemo undecrypted, placeholder stored room=" + peer + " id=" + sid);
            }
            return;
        }
        if (body == null || body.isEmpty()) return;

        // Shared clear-history control from either participant. It is not a chat
        // message; apply a monotonically increasing per-chat clearing marker.
        if (xmpp.isClearControlBody(body)) {
            long clearTimestamp = 0L;
            try {
                clearTimestamp = Long.parseLong(body.substring(xmpp.CLEAR_PREFIX.length()).trim());
            } catch (NumberFormatException nfe) {
                // A control without a usable stamp falls back to the stanza
                // time below; say so, since it decides how much is wiped.
                com.haligali.messenger.util.DiagLog.w("CLEAR",
                        "unparseable clear stamp, using stanza time: " + body);
            }
            if (clearTimestamp <= 0L) clearTimestamp = timestampOverride;
            // The sender's clock can be behind ours. A live clear must remove
            // everything this device already shows, and a replayed one (MAM or
            // offline delivery) must keep the moment it was stored, not "now".
            long delayTs = xmpp.tsOf(m);
            if (timestampOverride > delayTs) delayTs = timestampOverride;
            if (delayTs > 0L) {
                if (delayTs > clearTimestamp) clearTimestamp = delayTs;
            } else if (!archived && System.currentTimeMillis() > clearTimestamp) {
                // Live clear with no stamps at all: wipe everything shown so far.
                // Archived replays must NEVER be inflated to "now" — that wiped
                // messages sent after the actual clear when MAM had no delay stamp.
                clearTimestamp = System.currentTimeMillis();
            }
            if (clearTimestamp <= 0L) clearTimestamp = System.currentTimeMillis();
            com.haligali.messenger.util.DiagLog.i("CLEAR", "control received peer=" + peer
                    + " at=" + clearTimestamp);
            xmpp.applyClearedChat(peer, clearTimestamp);
            return;
        }

        // Room config controls (MUC): never show as chat messages. Live MUC
        // messages are applied in the MUC listener; MAM/history replay lands
        // here instead and must apply the comments switch too (the room is
        // moderated, so the server archive only holds accepted manager stanzas).
        if (body.startsWith(xmpp.COMMENTCFG_PREFIX)) {
            if (xmpp.isConferenceJid(peer) && ctx != null) {
                boolean enabled = body.contains("comments=1");
                long cfgTs = xmpp.tsOf(m);
                if (cfgTs <= 0L) cfgTs = timestampOverride;
                if (cfgTs <= 0L && !archived) cfgTs = System.currentTimeMillis();
                boolean mgr = xmpp.isMucManagerSender(peer, m);
                boolean serverAcceptedArchive = (archived || fromArchive) && xmpp.isConferenceJid(peer);
                if (mgr || serverAcceptedArchive) {
                    com.haligali.messenger.util.ChannelSettings.setCommentsEnabledFromConfig(
                            ctx, peer, enabled, cfgTs);
                    try { com.haligali.messenger.data.ChatStore.setType(peer, com.haligali.messenger.data.ChatStore.typeOf(peer)); } catch (Throwable ignored) {}
                    if (enabled) xmpp.joinDiscussionRoomIfCommentsEnabled(peer);
                    com.haligali.messenger.util.DiagLog.i("COMMENT", "config applied peer=" + peer
                            + " enabled=" + enabled + " ts=" + cfgTs + " mgr=" + mgr
                            + " archive=" + serverAcceptedArchive);
                } else {
                    com.haligali.messenger.util.DiagLog.w("COMMENT", "config dropped peer=" + peer
                            + " from=" + m.getFrom());
                }
            }
            return;
        }
        if (body.startsWith(xmpp.OMEMOCFG_PREFIX)) {
            com.haligali.messenger.util.DiagLog.i("MUC", "room config control swallowed peer=" + peer
                    + " type=omemo");
            return;
        }

        // Shared encryption on/off control from the other participant.
        // Encrypted TEXT bodies share the same wire prefix followed by
        // ciphertext, so only an exact on/off suffix is a control message;
        // anything else must fall through to the decrypt branch below.
        if (body.startsWith(xmpp.ENC_PREFIX)) {
            String encSuffix = body.substring(xmpp.ENC_PREFIX.length()).trim();
            if ("on".equalsIgnoreCase(encSuffix) || "off".equalsIgnoreCase(encSuffix)) {
                if (xmpp.isConferenceJid(peer)) {
                    com.haligali.messenger.util.DiagLog.i("CRYPTO", "ignored HGENC1 control in conference peer=" + peer);
                    return;
                }
                boolean on = "on".equalsIgnoreCase(encSuffix);
                if (ctx != null) {
                    com.haligali.messenger.util.ChannelSettings.setChatEncryption(ctx, peer, on);
                }
                com.haligali.messenger.util.DiagLog.i("CRYPTO", "encryption state received peer=" + peer
                        + " on=" + on);
                xmpp.emitEncryptionChanged(peer, on);
                return;
            }
        }

        // Message retraction (delete-for-all) from the other participant.
        if (body.startsWith(xmpp.DEL_PREFIX)) {
            String targetId = body.substring(xmpp.DEL_PREFIX.length()).trim();
            if (xmpp.isConferenceJid(peer)) {
                // Room retractions delivered through MAM (offline sync) land
                // here, not in the MUC listener: gate them the same way a
                // live reflection is gated (manager, or the message author).
                // Dropping them silently left deleted posts alive forever.
                if (!targetId.isEmpty() && xmpp.retractionAllowed(peer, m, targetId)) {
                    com.haligali.messenger.data.ChatStore.deleteMessageForAll(peer, targetId);
                    com.haligali.messenger.util.DiagLog.i("DELETE",
                            "archived retraction applied peer=" + peer + " id=" + targetId);
                } else if (!targetId.isEmpty()) {
                    com.haligali.messenger.util.DiagLog.w("DELETE",
                            "archived retraction dropped peer=" + peer + " from=" + m.getFrom() + " id=" + targetId);
                }
                return;
            }
            if (!targetId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.deleteMessageForAll(peer, targetId);
                com.haligali.messenger.util.DiagLog.i("DELETE", "retraction received peer=" + peer + " id=" + targetId);
            }
            return;
        }

        // Synced emoji reaction / repost counters (1-1 path). Room reactions
        // arrive here too via the global stanza listener, but only the MUC
        // listener knows the occupant JID, so just swallow them here instead
        // of falling through to store+notify as a plain message. Archive
        // replays have no MUC listener, so apply them here with the same
        // occupant key the live path uses (room/nick) — otherwise reactions
        // disappeared whenever history came from the room archive.
        if (body.startsWith(xmpp.REACT_PREFIX)) {
            String rest = body.substring(xmpp.REACT_PREFIX.length());
            int sep = rest.indexOf(':');
            if (xmpp.isConferenceJid(peer)) {
                String nick = xmpp.mucSenderNick(m);
                if (sep > 0 && nick != null && !nick.isEmpty()) {
                    String targetId = rest.substring(0, sep).trim();
                    String emoji = rest.substring(sep + 1).trim();
                    if (!targetId.isEmpty()) {
                        boolean changed = com.haligali.messenger.data.ChatStore.applyReaction(
                                peer, targetId, peer + "/" + nick, emoji, xmpp.myReactionKey(peer));
                        com.haligali.messenger.util.DiagLog.i("REACT",
                                "archived MUC reaction room=" + peer + " id=" + targetId
                                        + " from=" + nick + " emoji=" + emoji + " changed=" + changed);
                    }
                }
                return;
            }
            if (sep > 0) {
                String targetId = rest.substring(0, sep).trim();
                String emoji = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty() && !fromBare.isEmpty()) {
                    boolean changed = com.haligali.messenger.data.ChatStore.applyReaction(
                            peer, targetId, fromBare, emoji, xmpp.ownBareJid());
                    com.haligali.messenger.util.DiagLog.i("REACT", "reaction peer=" + peer + " id=" + targetId
                            + " from=" + fromBare + " emoji=" + emoji + " changed=" + changed);
                }
            }
            return;
        }
        if (body.startsWith(xmpp.VIEW_PREFIX)) {
            // Same reasoning as reactions: an archived room view counter has to
            // be replayed with the live occupant key (room/nick), otherwise the
            // same reader is counted twice after every history sync.
            String postId = body.substring(xmpp.VIEW_PREFIX.length()).trim();
            if (xmpp.isConferenceJid(peer)) {
                String nick = xmpp.mucSenderNick(m);
                if (!postId.isEmpty() && nick != null && !nick.isEmpty()) {
                    int n = com.haligali.messenger.util.ViewStore.addViewer(ctx, postId, peer + "/" + nick);
                    com.haligali.messenger.data.ChatStore.notifyPollChanged();
                    com.haligali.messenger.util.DiagLog.i("VIEW",
                            "archived MUC view room=" + peer + " id=" + postId + " from=" + nick + " count=" + n);
                }
                return;
            }
            if (!postId.isEmpty() && !fromBare.isEmpty()) {
                int n = com.haligali.messenger.util.ViewStore.addViewer(ctx, postId, fromBare);
                com.haligali.messenger.data.ChatStore.notifyPollChanged();
                com.haligali.messenger.util.DiagLog.i("VIEW", "view peer=" + peer + " id=" + postId
                        + " from=" + fromBare + " count=" + n);
            }
            return;
        }
        if (body.startsWith(xmpp.VOTE_PREFIX)) {
            String rest = body.substring(xmpp.VOTE_PREFIX.length());
            int sep = rest.indexOf(':');
            if (xmpp.isConferenceJid(peer)) {
                // Archived room votes use the live occupant key for the same
                // reason as reactions: one voter must stay one entry.
                String nick = xmpp.mucSenderNick(m);
                if (sep > 0 && nick != null && !nick.isEmpty()) {
                    String pollId = rest.substring(0, sep).trim();
                    String csv = rest.substring(sep + 1).trim();
                    if (!pollId.isEmpty()) {
                        com.haligali.messenger.util.PollStore.applyVote(pollId, peer + "/" + nick, csv);
                        com.haligali.messenger.data.ChatStore.notifyPollChanged();
                        com.haligali.messenger.util.DiagLog.i("POLL",
                                "archived MUC vote room=" + peer + " id=" + pollId
                                        + " from=" + nick + " choices=" + csv);
                    }
                }
                return;
            }
            if (sep > 0) {
                String pollId = rest.substring(0, sep).trim();
                String csv = rest.substring(sep + 1).trim();
                if (!pollId.isEmpty() && !fromBare.isEmpty()) {
                    com.haligali.messenger.util.PollStore.applyVote(pollId, fromBare, csv);
                    com.haligali.messenger.data.ChatStore.notifyPollChanged();
                    com.haligali.messenger.util.DiagLog.i("POLL", "vote peer=" + peer + " id=" + pollId
                            + " from=" + fromBare + " choices=" + csv);
                }
            }
            return;
        }
        if (body.startsWith(xmpp.REPOST_PREFIX)) {
            String rest = body.substring(xmpp.REPOST_PREFIX.length());
            int sep = rest.indexOf(':');
            if (xmpp.isConferenceJid(peer)) {
                // Archived room reposts: keep the same identity the live MUC
                // listener uses (room/nick), not the bare JID.
                String nick = xmpp.mucSenderNick(m);
                if (sep > 0 && nick != null && !nick.isEmpty()) {
                    String targetId = rest.substring(0, sep).trim();
                    String repostTarget = rest.substring(sep + 1).trim();
                    if (!targetId.isEmpty()) {
                        String key = peer + "/" + nick + "@" + repostTarget;
                        boolean changed = com.haligali.messenger.data.ChatStore.applyRepost(peer, targetId, key);
                        com.haligali.messenger.util.DiagLog.i("REPOST",
                                "archived MUC repost room=" + peer + " id=" + targetId
                                        + " from=" + nick + " target=" + repostTarget + " changed=" + changed);
                    }
                }
                return;
            }
            if (sep > 0) {
                String targetId = rest.substring(0, sep).trim();
                String target = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty() && !fromBare.isEmpty()) {
                    String key = fromBare + "@" + target;
                    boolean changed = com.haligali.messenger.data.ChatStore.applyRepost(peer, targetId, key);
                    com.haligali.messenger.util.DiagLog.i("REPOST", "repost peer=" + peer + " id=" + targetId
                            + " from=" + fromBare + " target=" + target + " changed=" + changed);
                }
            }
            return;
        }

        // Edited message from the other participant (or own carbon copy).
        if (body.startsWith(xmpp.EDIT_PREFIX)) {
            try {
                org.json.JSONObject payload = new org.json.JSONObject(body.substring(xmpp.EDIT_PREFIX.length()).trim());
                String targetId = payload.optString("id", "");
                String newText = payload.optString("text", "");
                if (!targetId.isEmpty() && !newText.trim().isEmpty()) {
                    com.haligali.messenger.model.Msg existing =
                            com.haligali.messenger.data.ChatStore.getMessage(peer, targetId);
                    // Only the original author can edit: the control stanza's
                    // direction must match the stored message's direction.
                    if (existing != null && !existing.deletedForAll && existing.outgoing == outgoing) {
                        com.haligali.messenger.data.ChatStore.editMessage(peer, targetId, newText);
                        com.haligali.messenger.util.DiagLog.i("EDIT", "edited peer=" + peer + " id=" + targetId);
                    } else {
                        com.haligali.messenger.util.DiagLog.w("EDIT", "edit rejected peer=" + peer
                                + " id=" + targetId + " exists=" + (existing != null));
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("EDIT", "bad HGEDIT1 payload: " + t);
            }
            return;
        }

        // Bridge read-receipt control. Archive replays bring these through
        // MessageProcessor; never show them as chat messages.
        if (body.startsWith(xmpp.READ_PREFIX)) {
            String targetId = body.substring(xmpp.READ_PREFIX.length()).trim();
            if (xmpp.isConferenceJid(peer) && !outgoing && !targetId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.markReadById(targetId);
                com.haligali.messenger.util.DiagLog.i("READ",
                        "archived bridge read receipt room=" + peer + " id=" + targetId);
            }
            return;
        }
        // Bridge send-error control (HGBERR1:{json}): mark failed, never store.
        if (body.startsWith(xmpp.BRIDGE_ERR_PREFIX)) {
            if (xmpp.isConferenceJid(peer) && outgoing) {
                try {
                    org.json.JSONObject payload = new org.json.JSONObject(
                            body.substring(xmpp.BRIDGE_ERR_PREFIX.length()).trim());
                    String targetId = payload.optString("id", "");
                    String op = payload.optString("op", "");
                    if (!targetId.isEmpty()
                            && ("send".equals(op) || "media".equals(op) || "poll".equals(op))) {
                        com.haligali.messenger.model.Msg existing =
                                com.haligali.messenger.data.ChatStore.getMessage(peer, targetId);
                        if (existing != null && existing.outgoing && !existing.deletedForAll) {
                            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, targetId, -1);
                        }
                    }
                    com.haligali.messenger.util.DiagLog.w("BRIDGE",
                            "archived send error room=" + peer + " op=" + op
                                    + " id=" + targetId + " err=" + payload.optString("error", ""));
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("BRIDGE",
                            "bad archived HGBERR1 payload room=" + peer + ": " + t);
                }
            }
            return;
        }
        // Any other internal HG* control in a room (polls, votes, config,
        // clear, calls, read/error echoes) is protocol metadata, never a
        // user-visible message. HGMEDIA1 media descriptors are allowed through.
        if (xmpp.isConferenceJid(peer)
                && !com.haligali.messenger.util.MediaStore.isMediaBody(body)
                && !com.haligali.messenger.util.Poll.isPoll(body)
                && body.matches("^HG[A-Z0-9]{2,}(?::|\\n)[\\s\\S]*$")) {
            com.haligali.messenger.util.DiagLog.i("RECV",
                    "ignored internal HG control room=" + peer
                            + " body=" + body.substring(0, Math.min(24, body.length())));
            return;
        }

        // key exchange control message (not shown to user)
        if (body.startsWith(com.haligali.messenger.util.Crypto.KEY_PREFIX)) {
            // Key exchange is 1:1 only; never process/store in group/channel chats.
            if (xmpp.isConferenceJid(peer)) {
                com.haligali.messenger.util.DiagLog.i("KEY", "ignored HGKEY1 control in conference peer=" + peer);
                return;
            }
            // Our own announcement comes back as a carbon copy of the sent message.
            // Treating it as "the peer sent us a key" stored our own key under the
            // peer's JID, which then made their messages undecryptable and fed the
            // announcement ping-pong.
            if (outgoing) {
                com.haligali.messenger.util.DiagLog.i("KEY", "ignoring own key announcement echoed as carbon");
                return;
            }
            String pub = body.substring(com.haligali.messenger.util.Crypto.KEY_PREFIX.length()).trim();
            try {
                com.haligali.messenger.util.Crypto.parsePublicKey(pub); // validate
                boolean archivedKey = archived || fromArchive;
                if (archivedKey && xmpp.hasKeyFor(peer)) {
                    // Replayed archive entries must never replace the current key
                    // with an older one (gap pages can arrive out of order).
                    return;
                }
                if (archivedKey && timestampOverride > 0L) {
                    long prevKeyTs = xmpp.keyPrefs.getLong("keyts:" + peer, 0L);
                    if (timestampOverride < prevKeyTs) return;
                    xmpp.keyPrefs.edit().putLong("keyts:" + peer, timestampOverride).apply();
                } else if (!archivedKey) {
                    xmpp.keyPrefs.edit().remove("keyts:" + peer).apply();
                }
                boolean changed = xmpp.storeContactKey(peer, pub);
                if (changed) {
                    com.haligali.messenger.util.DiagLog.i("KEY", "stored new key from " + peer);
                    // Reciprocate exactly once; never answer replay traffic.
                    if (!archivedKey) xmpp.announceKey(peer, true);
                    xmpp.emitKeyUpdate(peer);
                } else if (!archivedKey && xmpp.shouldReplyKeyAnnouncement(peer)) {
                    // The peer may have lost *our* key while theirs is unchanged
                    // here, so answer back once; the 5-minute floor and 10s
                    // per-peer throttle prevent an endless announcement ping-pong.
                    // NOTE: do not trigger an archive resync from here. The
                    // archive is full of historical HGKEY1 announcements, and
                    // rewinding mam_since on each one replays up to 1000
                    // messages on the sync thread while the UI thread queries
                    // the same Room DB, which surfaces as a black screen /
                    // ANR right after login. New messages decrypt fine once
                    // the exchange completes; old placeholders stay as-is.
                    xmpp.announceKeyReply(peer);
                }
            } catch (GeneralSecurityException e) {
                com.haligali.messenger.util.DiagLog.w("CRYPTO", "announceKey failed peer=" + peer + ": " + e);
            }
            return;
        }

        // order protocol passthrough for shops (already encrypted by sendOrder)
        // -> fall through to normal handling

        boolean encrypted = false;
        String text = body;
        if (body.startsWith(com.haligali.messenger.util.Crypto.ENC_PREFIX)) {
            // Try the current key first, then previous keys kept in history:
            // after a peer reinstalls, archived ciphertext under the old
            // keypair must still decrypt instead of becoming a placeholder.
            java.util.List<PublicKey> senderKeys = xmpp.contactPublicKeys(xmpp.normalizeJid(peer));
            if (!senderKeys.isEmpty()) {
                GeneralSecurityException failure = null;
                boolean decrypted = false;
                int usedIndex = -1;
                for (int ki = 0; ki < senderKeys.size(); ki++) {
                    try {
                        text = xmpp.crypto.decryptFrom(body, senderKeys.get(ki));
                        decrypted = true;
                        usedIndex = ki;
                        break;
                    } catch (GeneralSecurityException e) {
                        failure = e; // wrong key version: try the next candidate
                    }
                }
                if (decrypted) {
                    encrypted = true;
                    com.haligali.messenger.util.DiagLog.i("CRYPTO", "decrypted ok peer=" + peer
                            + (usedIndex > 0 ? " via previous key #" + usedIndex : ""));
                } else {
                    com.haligali.messenger.util.DiagLog.w("CRYPTO", "decrypt failed peer=" + peer
                            + " archived=" + (archived || fromArchive) + ": " + failure);
                    if (archived || fromArchive) {
                        // Replay of ciphertext sent under an unknown keypair:
                        // it can never decrypt with the keys we hold. Keep the
                        // CURRENT stored key — deleting it here sabotaged live
                        // traffic and fed the announce ping-pong (each failed
                        // replay re-triggered a forced key exchange).
                        text = com.haligali.messenger.util.Str.get(R.string.msg_decode_retry_tap);
                    } else {
                        // Live failure under every known key: stale/foreign key.
                        // Keep the current key too — deleting it discarded the
                        // only copy of a key that still opens older archived
                        // messages once the sender rotates again. Re-request the
                        // peer key and let the next message use the fresh one.
                        xmpp.announceKey(peer, true);
                        text = com.haligali.messenger.util.Str.get(R.string.msg_decode_retry_tap);
                    }
                    encrypted = true;
                }
            } else {
                // We don't have their key yet. Ask immediately (bypass the 60s
                // rate limit) so the very next message can be decrypted.
                com.haligali.messenger.util.DiagLog.w("CRYPTO", "missing key for " + peer + ", requesting now");
                xmpp.announceKey(peer, true);
                text = com.haligali.messenger.util.Str.get(R.string.msg_waiting_key);
                encrypted = true;
            }
        }

        // Edit controls can arrive encrypted: senders encrypt HGEDIT1 like a
        // normal message (chatEncryption on by default), so the raw-body edit
        // branch above never matches and the decrypted control would be stored
        // as a new garbage message. Re-dispatch on the decrypted text here.
        // (Keep in sync with the raw HGEDIT1 branch: same guards and logging.)
        if (encrypted && text != null && text.startsWith(xmpp.EDIT_PREFIX)) {
            try {
                org.json.JSONObject payload = new org.json.JSONObject(text.substring(xmpp.EDIT_PREFIX.length()).trim());
                String targetId = payload.optString("id", "");
                String newText = payload.optString("text", "");
                if (!targetId.isEmpty() && !newText.trim().isEmpty()) {
                    com.haligali.messenger.model.Msg existing =
                            com.haligali.messenger.data.ChatStore.getMessage(peer, targetId);
                    if (existing != null && !existing.deletedForAll && existing.outgoing == outgoing) {
                        com.haligali.messenger.data.ChatStore.editMessage(peer, targetId, newText);
                        com.haligali.messenger.util.DiagLog.i("EDIT", "edited (encrypted) peer=" + peer + " id=" + targetId);
                    } else {
                        com.haligali.messenger.util.DiagLog.w("EDIT", "edit rejected (encrypted) peer=" + peer
                                + " id=" + targetId + " exists=" + (existing != null));
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("EDIT", "bad encrypted HGEDIT1 payload: " + t);
            }
            return;
        }
        // Same encrypted re-dispatch for the other DM controls: this client
        // sends them plaintext, but an encrypting peer must not leak them
        // into the thread as plain messages either.
        if (encrypted && text != null && text.startsWith(xmpp.DEL_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            String targetId = text.substring(xmpp.DEL_PREFIX.length()).trim();
            if (!targetId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.deleteMessageForAll(peer, targetId);
                com.haligali.messenger.util.DiagLog.i("DELETE", "retraction received (encrypted) peer=" + peer + " id=" + targetId);
            }
            return;
        }
        if (encrypted && text != null && text.startsWith(xmpp.REACT_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            String rest = text.substring(xmpp.REACT_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep > 0) {
                String targetId = rest.substring(0, sep).trim();
                String emoji = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty() && !fromBare.isEmpty()) {
                    boolean changed = com.haligali.messenger.data.ChatStore.applyReaction(
                            peer, targetId, fromBare, emoji, xmpp.ownBareJid());
                    com.haligali.messenger.util.DiagLog.i("REACT", "reaction (encrypted) peer=" + peer + " id=" + targetId
                            + " from=" + fromBare + " emoji=" + emoji + " changed=" + changed);
                }
            }
            return;
        }
        if (encrypted && text != null && text.startsWith(xmpp.VOTE_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            String rest = text.substring(xmpp.VOTE_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep > 0) {
                String pollId = rest.substring(0, sep).trim();
                String csv = rest.substring(sep + 1).trim();
                if (!pollId.isEmpty() && !fromBare.isEmpty()) {
                    com.haligali.messenger.util.PollStore.applyVote(pollId, fromBare, csv);
                    com.haligali.messenger.data.ChatStore.notifyPollChanged();
                    com.haligali.messenger.util.DiagLog.i("POLL", "vote (encrypted) peer=" + peer
                            + " id=" + pollId + " from=" + fromBare + " choices=" + csv);
                }
            }
            return;
        }
        if (encrypted && text != null && text.startsWith(xmpp.REPOST_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            String rest = text.substring(xmpp.REPOST_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep > 0) {
                String targetId = rest.substring(0, sep).trim();
                String target = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty() && !fromBare.isEmpty()) {
                    boolean changed = com.haligali.messenger.data.ChatStore.applyRepost(
                            peer, targetId, fromBare + "@" + target);
                    com.haligali.messenger.util.DiagLog.i("REPOST", "repost (encrypted) peer=" + peer + " id=" + targetId
                            + " from=" + fromBare + " target=" + target + " changed=" + changed);
                }
            }
            return;
        }
        if (encrypted && text != null && text.startsWith(xmpp.VIEW_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            String postId = text.substring(xmpp.VIEW_PREFIX.length()).trim();
            if (!postId.isEmpty() && !fromBare.isEmpty()) {
                int n = com.haligali.messenger.util.ViewStore.addViewer(ctx, postId, fromBare);
                com.haligali.messenger.data.ChatStore.notifyPollChanged();
                com.haligali.messenger.util.DiagLog.i("VIEW", "view (encrypted) peer=" + peer + " id=" + postId
                        + " from=" + fromBare + " count=" + n);
            }
            return;
        }
        if (encrypted && text != null && text.startsWith(xmpp.CLEAR_PREFIX)) {
            if (xmpp.isConferenceJid(peer)) return;
            // Same stamp resolution as the raw HGCLEAR1 branch above, on the
            // decrypted text instead of the wire body.
            long clearTimestamp = 0L;
            try {
                clearTimestamp = Long.parseLong(text.substring(xmpp.CLEAR_PREFIX.length()).trim());
            } catch (NumberFormatException nfe) {
                com.haligali.messenger.util.DiagLog.w("CLEAR",
                        "unparseable encrypted clear stamp, using stanza time: " + text);
            }
            if (clearTimestamp <= 0L) clearTimestamp = timestampOverride;
            long delayTs = xmpp.tsOf(m);
            if (timestampOverride > delayTs) delayTs = timestampOverride;
            if (delayTs > 0L) {
                if (delayTs > clearTimestamp) clearTimestamp = delayTs;
            } else if (!archived && System.currentTimeMillis() > clearTimestamp) {
                clearTimestamp = System.currentTimeMillis();
            }
            if (clearTimestamp <= 0L) clearTimestamp = System.currentTimeMillis();
            com.haligali.messenger.util.DiagLog.i("CLEAR", "control received (encrypted) peer=" + peer
                    + " at=" + clearTimestamp);
            xmpp.applyClearedChat(peer, clearTimestamp);
            return;
        }
        // Control messages must never leak into chat as visible text.
        if (encrypted && text != null && text.startsWith(com.haligali.messenger.util.Crypto.KEY_PREFIX)) {
            com.haligali.messenger.util.DiagLog.i("KEY", "ignored decrypted HGKEY1 control peer=" + peer);
            return;
        }
        if (encrypted && text != null && text.startsWith(com.haligali.messenger.util.Crypto.ENC_PREFIX)) {
            String encSuffix = text.substring(com.haligali.messenger.util.Crypto.ENC_PREFIX.length()).trim();
            if ("on".equalsIgnoreCase(encSuffix) || "off".equalsIgnoreCase(encSuffix)) {
                com.haligali.messenger.util.DiagLog.i("CRYPTO", "ignored decrypted HGENC1 control peer=" + peer);
                return;
            }
        }
        if (text != null && (text.startsWith(xmpp.COMMENTCFG_PREFIX) || text.startsWith(xmpp.OMEMOCFG_PREFIX))) {
            com.haligali.messenger.util.DiagLog.i("MUC", "ignored room config control after decrypt peer=" + peer);
            return;
        }
        if (text != null && xmpp.isConferenceJid(peer)
                && !com.haligali.messenger.util.MediaStore.isMediaBody(text)
                && !com.haligali.messenger.util.Poll.isPoll(text)
                && text.matches("^HG[A-Z0-9]{2,}(?::|\\n)[\\s\\S]*$")) {
            com.haligali.messenger.util.DiagLog.i("RECV",
                    "ignored internal HG control after decrypt room=" + peer);
            return;
        }

        String resolvedId = (stableId != null && !stableId.isEmpty()) ? stableId : m.getStanzaId();
        com.haligali.messenger.util.DiagLog.i("RECV", "peer=" + peer + " outgoing=" + outgoing
                + " len=" + text.length() + " encrypted=" + encrypted
                + " id=" + resolvedId);
        // Deleted messages must never come back from MAM/live delivery.
        if (resolvedId != null && !resolvedId.isEmpty() && com.haligali.messenger.data.ChatStore.isDeletedId(resolvedId)) {
            com.haligali.messenger.util.DiagLog.i("RECV", "skip deleted id=" + resolvedId + " peer=" + peer);
            return;
        }
        // Early dedupe for MAM re-sync: avoid re-decrypt/re-download side effects.
        // Exception: a stored placeholder ("no key yet" / decrypt failed) must be
        // replaced once the real text is available after key exchange.
        com.haligali.messenger.model.Msg existingMsg = (resolvedId != null && !resolvedId.isEmpty())
                ? com.haligali.messenger.data.ChatStore.getMessage(peer, resolvedId) : null;
        boolean existingIsPlaceholder = existingMsg != null && existingMsg.text != null
                && existingMsg.text.startsWith("\u26a0\ufe0f");
        if (existingMsg != null && !existingIsPlaceholder) {
            // The stored copy was created from the device clock (live delivery or a
            // local send). If the archive knows the real server time, adopt it so
            // the message moves to its correct place in the thread.
            if (timestampOverride > 0L && (timestampKnown
                    || (archiveTimeline && archived))) {
                // Old archived copies that were stored with a device-clock or invented
                // stamp get moved to the slot the archive timeline gives them.
                com.haligali.messenger.data.ChatStore.reconcileTimestamp(peer, resolvedId, timestampOverride);
            }
            // An archive copy of OUR OWN stanza is proof the server accepted it.
            // Without this, a lost XEP-0184 receipt kept the message "pending" and
            // ResendWorker re-sent the same stanza id for hours.
            if (outgoing && fromArchive) {
                com.haligali.messenger.data.ChatStore.markDelivered(resolvedId);
            }
            com.haligali.messenger.util.DiagLog.i("RECV", "skip already-stored id=" + resolvedId + " peer=" + peer);
            return;
        }
        if (existingIsPlaceholder) {
            com.haligali.messenger.util.DiagLog.i("RECV", "replacing placeholder id=" + resolvedId + " peer=" + peer);
        }
        Msg msgObj = new Msg(peer, outgoing, text, encrypted);
        msgObj.outgoing = outgoing;
        msgObj.archived = archived;
        if (conference && mucNick != null) msgObj.author = mucNick;
        // Restored from the archive: the server already accepted this stanza, so
        // it must not sit in the "pending" queue waiting for a receipt that will
        // never arrive.
        if (outgoing && fromArchive) msgObj.status = 1;
        msgObj.authoritativeTimestamp = timestampKnown && timestampOverride > 0L;
        if (stableId != null && !stableId.isEmpty()) msgObj.id = stableId;
        else if (m.getStanzaId() != null && !m.getStanzaId().isEmpty()) msgObj.id = m.getStanzaId();
        if (timestampOverride > 0L) msgObj.timestamp = timestampOverride;
        // keep original timestamp if present
        try {
            org.jivesoftware.smackx.delay.packet.DelayInformation di = org.jivesoftware.smackx.delay.packet.DelayInformation.from(m);
            if (di != null && di.getStamp() != null) {
                msgObj.timestamp = di.getStamp().getTime();
                msgObj.authoritativeTimestamp = true;
                // A live stanza carrying an old delay stamp is a sender-side queue
                // flush (or another client's offline resend), not a message composed
                // just now: place it at its original time without unread/notification
                // burst (same 5-minute rule as the MAM first-run cutoff).
                if (!outgoing && System.currentTimeMillis() - msgObj.timestamp > 5 * 60 * 1000L) {
                    msgObj.archived = true;
                }
            }
        } catch (Throwable ignored) {}
        msgObj.expiresAt = xmpp.expiryOf(m);
        if (msgObj.expiresAt <= 0L) msgObj.expiresAt = xmpp.messageExpiry(peer, msgObj.timestamp);
        // XEP-0461 reply + HG preview fallback
        xmpp.applyReplyMetadata(m, msgObj, peer);
        try { xmpp.applyChannelCommentMetadata(m, msgObj, peer); } catch (Throwable ignored) {}

        // Send read marker for live incoming messages in active chat.
        if (!outgoing) {
            try {
                String markerId = (stableId != null && !stableId.isEmpty()) ? stableId : m.getStanzaId();
                boolean markable = m.getExtensionElement("markable", "urn:xmpp:chat-markers:0") != null;
                boolean active = peer.equalsIgnoreCase(com.haligali.messenger.data.ChatStore.getActivePeer());
                // Room posts often arrive without the markable hint; while the
                // room is open on screen the user has seen them, so still send
                // the displayed marker and let the author get green ticks.
                boolean room = xmpp.isConferenceJid(peer);
                if ((markable || room) && active && markerId != null && !markerId.isEmpty()) {
                    xmpp.sendDisplayed(peer, markerId);
                } else if (room) {
                    com.haligali.messenger.util.DiagLog.i("READ",
                            "room marker skipped peer=" + peer + " markable=" + markable
                                    + " active=" + active + " id=" + markerId);
                }
            } catch (Throwable ignored) {}
        }

        // Media payload (encrypted E2EE body contains a small JSON descriptor).
        boolean isMedia = com.haligali.messenger.util.MediaStore.isMediaBody(text);
        if (isMedia) {
            com.haligali.messenger.util.MediaStore.applyMediaBody(msgObj, text);
            // Keep a human label as text for notifications / chat list.
            if (msgObj.text == null || msgObj.text.isEmpty()) {
                msgObj.text = com.haligali.messenger.util.MediaStore.displayLabel(msgObj);
            }
        }

        // Keep the two sides in sync even when a control message was missed:
        // an encrypted message means encryption is on. A plaintext message only
        // means "off" when the sender could have encrypted it (we already hold
        // their key) - otherwise it is just the first message before key
        // exchange, and flipping the state off here killed encryption by default.
        if (!outgoing && ctx != null && !com.haligali.messenger.data.ChatStore.isChannel(peer)
                && !XmppManager.isEmailPeer(peer)) {
            boolean wasCipher = body.startsWith(com.haligali.messenger.util.Crypto.ENC_PREFIX);
            if (encrypted && !com.haligali.messenger.util.ChannelSettings.chatEncryption(ctx, peer)) {
                com.haligali.messenger.util.ChannelSettings.setChatEncryption(ctx, peer, true);
                xmpp.emitEncryptionChanged(peer, true);
            } else if (!encrypted && !wasCipher
                    && !xmpp.hasKeyFor(peer)) {
                // We have no key yet: ask for one instead of turning encryption off.
                xmpp.announceKey(peer, true);
            } else if (!encrypted && !wasCipher && isBotPeer(peer)) {
                // Bots answer in plaintext and keep our key from the first
                // exchange. After an app reinstall the bot still holds the old
                // key, so it cannot read our encrypted commands and only sends
                // "cannot decrypt". Send our current key back (throttled) so
                // the next command reaches the bot.
                xmpp.announceKeyReply(peer);
            }
        }

        if (com.haligali.messenger.data.ChatStore.isDeleted(msgObj)) {
            com.haligali.messenger.util.DiagLog.i("RECV", "skip deleted msg peer=" + peer + " id=" + msgObj.id);
            return;
        }
        boolean added = com.haligali.messenger.data.ChatStore.addMessage(msgObj);
        if (added) {
            if (isMedia) {
                com.haligali.messenger.util.MediaStore.downloadMediaAsync(ctx, msgObj);
            }
            // A MAM backfill inserts many messages at once. Emitting each one made
            // the open chat rebuild itself dozens of times per sync, so the thread
            // visibly jumped around while history loaded. The batch notifies the
            // store listeners once at the end instead.
            if (!com.haligali.messenger.data.ChatStore.isBatching()) xmpp.emitMessage(msgObj);
            if (!outgoing && !archived) {
                com.haligali.messenger.util.Notifier.show(ctx, peer,
                        msgObj.text != null ? msgObj.text : com.haligali.messenger.util.MediaStore.displayLabel(msgObj));
            }
            xmpp.scheduleAutoDelete(peer, msgObj.id, msgObj.expiresAt);
        } else {
            com.haligali.messenger.util.DiagLog.i("RECV", "duplicate ignored peer=" + peer + " id=" + msgObj.id);
            // Repair: if the existing duplicate has no local media yet, download and attach.
            if (isMedia) {
                com.haligali.messenger.util.MediaStore.repairMediaAsync(ctx, peer, msgObj);
            }
        }
    }

    // ---- convenience overloads ----

    public void processStanza(@NonNull Stanza stanza) {
        processStanza(stanza, null, 0L, false, false);
    }

    public void processStanza(@NonNull Stanza stanza, @NonNull String stableId) {
        processStanza(stanza, stableId, 0L, false, false);
    }

    public void processStanza(@NonNull Stanza stanza, @NonNull String stableId, long timestampOverride) {
        processStanza(stanza, stableId, timestampOverride, false, timestampOverride > 0L);
    }

    public void processStanza(@NonNull Stanza stanza, @NonNull String stableId, long timestampOverride,
                              boolean archived) {
        processStanza(stanza, stableId, timestampOverride, archived, timestampOverride > 0L);
    }

    public void processStanza(@NonNull Stanza stanza, @NonNull String stableId, long timestampOverride,
                              boolean archived, boolean timestampKnown) {
        processStanza(stanza, stableId, timestampOverride, archived, timestampKnown, timestampKnown, false);
    }

    public void processStanza(@NonNull Stanza stanza, @NonNull String stableId, long timestampOverride,
                              boolean archived, boolean timestampKnown, boolean archiveTimeline) {
        processStanza(stanza, stableId, timestampOverride, archived, timestampKnown, archiveTimeline, false);
    }

    /** Bot accounts answer in plaintext and never speak OMEMO. */
    private static boolean isBotPeer(@NonNull String peer) {
        String bare = peer;
        int slash = bare.indexOf('/');
        if (slash >= 0) bare = bare.substring(0, slash);
        int at = bare.indexOf('@');
        String local = at >= 0 ? bare.substring(0, at) : bare;
        return local.endsWith("_bot") || local.equals("botfather") || local.equals("support");
    }

    /** Returns true when an OMEMO placeholder text can be replaced by a real decrypt. */
    static boolean isHealableOmemoPlaceholder(String text) {
        return text != null && (text.startsWith("\u26a0\ufe0f [не удалось расшифровать")
                || text.startsWith("\u26a0\ufe0f [OMEMO decryption failed")
                || text.startsWith("\u26a0\ufe0f [could not decrypt")
                || text.startsWith("\u26a0\ufe0f [decryption failed"));
    }
}
