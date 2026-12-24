package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.ChannelRoles;
import com.haligali.messenger.util.DeletedChatsStore;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.Crypto;
import com.haligali.messenger.util.Notifier;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.muc.MultiUserChatManager;
import org.jivesoftware.smackx.muc.Occupant;
import org.jivesoftware.smackx.delay.packet.DelayInformation;
import org.jxmpp.jid.EntityBareJid;
import org.jxmpp.jid.EntityFullJid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Resourcepart;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static com.haligali.messenger.XmppManager.COMMENTCFG_PREFIX;
import static com.haligali.messenger.XmppManager.CLEAR_PREFIX;
import static com.haligali.messenger.XmppManager.DEL_PREFIX;
import static com.haligali.messenger.XmppManager.EDIT_PREFIX;
import static com.haligali.messenger.XmppManager.ENC_PREFIX;
import static com.haligali.messenger.XmppManager.OMEMOCFG_PREFIX;
import static com.haligali.messenger.XmppManager.BRIDGE_ERR_PREFIX;
import static com.haligali.messenger.XmppManager.READ_PREFIX;
import static com.haligali.messenger.XmppManager.REACT_PREFIX;
import static com.haligali.messenger.XmppManager.REPOST_PREFIX;
import static com.haligali.messenger.XmppManager.VIEW_PREFIX;
import static com.haligali.messenger.XmppManager.VOTE_PREFIX;
import com.haligali.messenger.util.Str;

/**
 * MUC (XEP-0045) room management: joining, leaving, membership tracking,
 * MultiUserChat instance lifecycle.
 * <p>
 * Extracted from {@link XmppManager} (section 2.1.1.a of the remediation plan).
 * Holds all MUC-specific state and delegates to {@link XmppManager} for
 * connection, crypto, and store access.
 */
public final class MucManager {

    private final XmppManager xmpp;
    private final Context ctx;

    /** MultiUserChat instances that already carry our message listener. */
    private final Set<MultiUserChat> MUC_LISTENER_BOUND =
            Collections.synchronizedSet(
                    Collections.newSetFromMap(new IdentityHashMap<>()));

    private final ConcurrentHashMap<String, MultiUserChat> mucRooms =
            new ConcurrentHashMap<>();

    private volatile String lastMucJoinError = "";

    MucManager(XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
    }

    /**
     * Returns the {@link MultiUserChat} for a room, bound to the current connection.
     *
     * <p>A reconnect creates a new XMPP connection; a MUC instance cached from a dead
     * connection can never join again, so this refreshes the instance when needed.</p>
     *
     * @param roomJid room bare JID
     * @return MUC instance for the room, or {@code null} if it cannot be resolved
     */
    @NonNull public MultiUserChat mucFor(@NonNull String roomJid) {
        MultiUserChat muc = mucRooms.get(roomJid);
        if (xmpp.conn != null) {
            try {
                MultiUserChatManager mgr =
                        MultiUserChatManager.getInstanceFor(xmpp.conn);
                MultiUserChat fresh =
                        mgr.getMultiUserChat(JidCreate.entityBareFrom(roomJid));
                if (fresh != null && fresh != muc) {
                    mucRooms.put(roomJid, fresh);
                    muc = fresh;
                }
            } catch (Throwable t) {
                // An unparseable/broken room JID (or a dead connection) leaves
                // the cached instance in place; without the log the join just
                // silently never happens.
                DiagLog.w("MUC", "mucFor failed room=" + roomJid + ": " + t);
            }
        }
        return muc;
    }

    void trackRoom(String roomJid, MultiUserChat muc) { mucRooms.put(roomJid, muc); }

    void forgetRoom(String roomJid) { mucRooms.remove(roomJid); }

    /**
     * Checks whether an incoming MUC message is our own reflection.
     *
     * @param muc MUC the message came from
     * @param msg incoming stanza
     * @return {@code true} if the sender is this account (by occupant JID or nick)
     */
    public boolean isOwnMucMessage(@NonNull MultiUserChat muc, @Nullable Message msg) {
        try {
            if (msg == null || msg.getFrom() == null) return false;
            String own = xmpp.ownBareJid();
            String occupantJid = null;
            try {
                Occupant occ =
                        muc.getOccupant((EntityFullJid) msg.getFrom());
                if (occ != null && occ.getJid() != null) occupantJid = occ.getJid().toString();
            } catch (Throwable ignored) {
                // Runs for every room stanza; a room that withholds occupant
                // JIDs (semi-anonymous) is normal, not an error.
            }
            String ownNick = null;
            try {
                Resourcepart nickPart = muc.getNickname();
                if (nickPart != null) ownNick = nickPart.toString();
            } catch (Throwable ignored) {
                // Nickname unavailable while the room is still joining.
            }
            String fromStr = msg.getFrom().toString();
            String fromResource = null;
            int slash = fromStr.indexOf('/');
            if (slash >= 0 && slash + 1 < fromStr.length()) fromResource = fromStr.substring(slash + 1);
            return isOwnMucSender(own, fromStr, occupantJid, ownNick, fromResource);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Pure own-reflection rule used by {@link #isOwnMucMessage}: real JID, nick, or bare JID match. */
    static boolean isOwnMucSender(@Nullable String ownBare, @Nullable String msgFrom,
                                  @Nullable String occupantJid, @Nullable String ownNick,
                                  @Nullable String fromResource) {
        if (ownBare == null || ownBare.isEmpty()) return false;
        if (occupantJid != null && !occupantJid.isEmpty()
                && bare(occupantJid).equalsIgnoreCase(bare(ownBare))) return true;
        if (ownNick != null && fromResource != null && ownNick.equalsIgnoreCase(fromResource)) return true;
        return msgFrom != null && bare(msgFrom).equalsIgnoreCase(bare(ownBare));
    }

    /**
     * Joins a room as an explicit user action (Join button / deeplink / invite).
     *
     * <p>Marks the room as member locally, clears deleted-chat marker and stores room type.</p>
     *
     * @param roomJid room bare JID
     * @return {@code true} if join succeeded
     */
    public boolean joinRoomAsMember(@NonNull String roomJid) {
        boolean ok = joinChannel(roomJid);
        if (ok) {
            if (ctx != null) {
                try {
                    DeletedChatsStore.forget(ctx, roomJid);
                } catch (Throwable t) {
                    DiagLog.w("MUC", "deleted-chat marker not cleared room=" + roomJid + ": " + t);
                }
                ChatType storedType = ChatStore.typeOf(roomJid);
                ChatType detectedType = xmpp.detectRoomType(roomJid);
                if (storedType != detectedType
                        && (detectedType == ChatType.CHANNEL
                            || detectedType == ChatType.GROUP)) {
                    ChatStore.setType(roomJid, detectedType);
                    DiagLog.i("MUC",
                            "room kind set on joinAsMember room=" + roomJid + " type=" + detectedType);
                }
            }
            markRoomMember(roomJid);
            try {
                xmpp.syncArchiveForChat(roomJid);
            } catch (Throwable t) {
                DiagLog.w("MUC", "archive sync after join failed room=" + roomJid + ": " + t);
            }
            xmpp.emitSocialChanged();
        }
        return ok;
    }

    void markRoomMember(String roomJid) {
        if (roomJid == null || ctx == null) return;
        try {
            ChatStore.init(ctx);
            ChannelSettings.setMember(ctx, roomJid, true);
        } catch (Throwable t) {
            DiagLog.w("MUC", "mark member failed " + roomJid + ": " + t);
        }
    }

    /**
     * One-time migration: grants local membership to rooms already present in chat list.
     *
     * <p>Needed for accounts that joined rooms before membership tracking existed.</p>
     */
    public void migrateRoomMembership() {
        if (ctx == null) return;
        try {
            SharedPreferences prefs = xmpp.prefs;
            if (prefs.getBoolean("room_member_migrated_v1", false)) return;
            prefs.edit().putBoolean("room_member_migrated_v1", true).apply();
            ChatStore.init(ctx);
            for (String p : ChatStore.roomPeers()) {
                if (p == null || p.isEmpty()) continue;
                if (DeletedChatsStore.isDeleted(ctx, p)) continue;
                ChannelSettings.setMember(ctx, p, true);
            }
            DiagLog.i("MUC", "room membership migrated");
        } catch (Throwable t) {
            DiagLog.w("MUC", "room membership migration failed: " + t);
        }
    }

    /**
     * Returns whether this account is recorded as a room member.
     *
     * @param roomJid room bare JID
     * @return {@code true} when local membership is present
     */
    public boolean isRoomMember(@Nullable String roomJid) {
        if (roomJid == null || roomJid.trim().isEmpty()) return false;
        try {
            migrateRoomMembership();
        } catch (Throwable t) {
            DiagLog.w("MUC", "membership migration failed: " + t);
        }
        try {
            if (ctx != null && ChannelSettings.isMember(ctx, roomJid)) return true;
        } catch (Throwable t) {
            DiagLog.w("MUC", "stored membership unreadable room=" + roomJid + ": " + t);
        }
        try {
            if (ownOccupant(roomJid) != null) return true;
        } catch (Throwable t) {
            DiagLog.w("MUC", "occupant lookup failed room=" + roomJid + ": " + t);
        }
        return false;
    }

    /**
     * Joins a public or private MUC room on the current connection.
     *
     * <p>Adds message listener, performs MUC join (with nick conflict handling) and
     * updates local room membership state on success.</p>
     *
     * @param roomJid room bare JID
     * @return {@code true} if the room is joined
     */
    public boolean joinChannel(@Nullable String roomJid) {
        if (xmpp.conn == null || roomJid == null) return false;
        ChatStore.init(ctx);
        // A declined invitation means the user explicitly refused access;
        // never (re)join a declined room, even on login re-sync.
        if (ctx != null && com.haligali.messenger.util.ChannelInviteStore.isDeclined(ctx, roomJid)) {
            com.haligali.messenger.util.DiagLog.i("MUC", "join skipped, declined room=" + roomJid);
            return false;
        }
        if (ctx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, roomJid)) {
            com.haligali.messenger.util.DiagLog.i("MUC", "join skipped, chat deleted room=" + roomJid);
            return false;
        }
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            String resource = (xmpp.username == null || xmpp.username.trim().isEmpty()) ? "user" : xmpp.username;
            // Bind the message listener exactly once per MultiUserChat instance:
            // re-adding on every joinChannel call multiplied handling of every
            // stanza. Binding before join also keeps the listener if this join
            // attempt fails (a later successful join then delivers through it).
            boolean bindListener;
            synchronized (MUC_LISTENER_BOUND) { bindListener = MUC_LISTENER_BOUND.add(muc); }
            if (bindListener) {
            try {
                muc.addParticipantListener(presence -> {
                    try {
                        if (presence == null) return;
                        if (presence.getType() != org.jivesoftware.smack.packet.Presence.Type.unavailable) return;
                        String nick = presence.getFrom() != null && presence.getFrom().getResourceOrEmpty() != null
                                ? presence.getFrom().getResourceOrEmpty().toString() : "";
                        if (nick.isEmpty()) return;
                        xmpp.fireRoomOccupantLeft(roomJid, nick);
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "occupant-left handling failed room=" + roomJid + ": " + t);
                    }
                });
            } catch (Throwable t) {
                DiagLog.w("MUC", "presence listener bind failed " + roomJid + ": " + t);
            }
            muc.addMessageListener(msg -> {
                try {
                    if (msg == null) return;
                    if (msg.getType() == org.jivesoftware.smack.packet.Message.Type.error) {
                        com.haligali.messenger.util.DiagLog.w("MUC", "room send error room=" + roomJid
                                + " from=" + msg.getFrom() + " id=" + msg.getStanzaId()
                                + " err=" + msg.getError() + " body=" + msg.getBody());
                        return;
                    }
                    // Standard retraction has no body: handle it before the
                    // body checks (same gate as HGDEL1: author or manager).
                    {
                        String[] retract = xmpp.parseRetract(msg);
                        if (retract != null && retract[0] != null && !retract[0].isEmpty()) {
                            if (xmpp.retractionAllowed(roomJid, msg, retract[0])) {
                                ChatStore.deleteMessageForAll(roomJid, retract[0]);
                                com.haligali.messenger.util.DiagLog.i("DELETE",
                                        "MUC standard retraction applied room=" + roomJid
                                        + " id=" + retract[0] + " moderated=" + retract[1]);
                            } else {
                                com.haligali.messenger.util.DiagLog.w("DELETE",
                                        "MUC standard retraction dropped room=" + roomJid + " id=" + retract[0]);
                            }
                            return;
                        }
                    }
                    if (msg.getBody() == null) return;
                    String sid = msg.getStanzaId();
                    String mucBody = msg.getBody();
                    if (mucBody != null && mucBody.startsWith(DEL_PREFIX)) {
                        String targetId = mucBody.substring(DEL_PREFIX.length()).trim();
                        boolean allowed = !targetId.isEmpty()
                                && xmpp.retractionAllowed(roomJid, msg, targetId);
                        if (allowed) {
                            ChatStore.deleteMessageForAll(roomJid, targetId);
                            com.haligali.messenger.util.DiagLog.i("DELETE", "MUC retraction applied room=" + roomJid + " id=" + targetId);
                        } else {
                            com.haligali.messenger.util.DiagLog.w("DELETE", "MUC retraction dropped room=" + roomJid + " from=" + msg.getFrom() + " id=" + targetId);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(REACT_PREFIX)) {
                        String rest = mucBody.substring(REACT_PREFIX.length());
                        int sep = rest.indexOf(':');
                        String senderKey = msg.getFrom() != null ? msg.getFrom().toString() : null;
                        if (sep > 0 && senderKey != null) {
                            String targetId = rest.substring(0, sep).trim();
                            String emoji = rest.substring(sep + 1).trim();
                            boolean changed = ChatStore.applyReaction(roomJid, targetId, senderKey, emoji, xmpp.myReactionKey(roomJid));
                            com.haligali.messenger.util.DiagLog.i("REACT", "MUC reaction room=" + roomJid + " id=" + targetId + " from=" + senderKey + " emoji=" + emoji + " changed=" + changed);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(READ_PREFIX)) {
                        String targetId = mucBody.substring(READ_PREFIX.length()).trim();
                        boolean own = isOwnMucMessage(muc, msg);
                        if (!own && !targetId.isEmpty()) {
                            ChatStore.markReadById(targetId);
                            DiagLog.i("READ", "bridge read receipt room=" + roomJid + " id=" + targetId);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(BRIDGE_ERR_PREFIX)) {
                        try {
                            org.json.JSONObject payload = new org.json.JSONObject(
                                    mucBody.substring(BRIDGE_ERR_PREFIX.length()).trim());
                            String targetId = payload.optString("id", "");
                            String op = payload.optString("op", "");
                            String err = payload.optString("error", "");
                            if (!targetId.isEmpty()
                                    && ("send".equals(op) || "media".equals(op) || "poll".equals(op))) {
                                com.haligali.messenger.model.Msg existing = ChatStore.getMessage(roomJid, targetId);
                                if (existing != null && existing.outgoing && !existing.deletedForAll) {
                                    ChatStore.updateMessageStatus(roomJid, targetId, -1);
                                }
                            }
                            DiagLog.w("BRIDGE", "send error room=" + roomJid + " op=" + op
                                    + " id=" + targetId + " err=" + err);
                            if (ctx != null && !err.isEmpty()) {
                                final String toast = "Telegram: " + err;
                                new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                                    try {
                                        android.widget.Toast.makeText(ctx, toast, android.widget.Toast.LENGTH_SHORT).show();
                                    } catch (Throwable t) {
                                        DiagLog.w("BRIDGE", "toast failed: " + t);
                                    }
                                });
                            }
                        } catch (Throwable t) {
                            DiagLog.w("BRIDGE", "bad HGBERR1 payload room=" + roomJid + ": " + t);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(VOTE_PREFIX)) {
                        String rest = mucBody.substring(VOTE_PREFIX.length());
                        int sep = rest.indexOf(':');
                        String senderKey = msg.getFrom() != null ? msg.getFrom().toString() : null;
                        if (sep > 0 && senderKey != null) {
                            String pollId = rest.substring(0, sep).trim();
                            String csv = rest.substring(sep + 1).trim();
                            if (!pollId.isEmpty()) {
                                com.haligali.messenger.util.PollStore.applyVote(pollId, senderKey, csv);
                                ChatStore.notifyPollChanged();
                                com.haligali.messenger.util.DiagLog.i("POLL", "MUC vote room=" + roomJid
                                        + " id=" + pollId + " from=" + senderKey + " choices=" + csv);
                            }
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(VIEW_PREFIX)) {
                        String postId = mucBody.substring(VIEW_PREFIX.length()).trim();
                        String senderKey = msg.getFrom() != null ? msg.getFrom().toString() : null;
                        if (!postId.isEmpty() && senderKey != null) {
                            int n = com.haligali.messenger.util.ViewStore.addViewer(ctx, postId, senderKey);
                            ChatStore.notifyPollChanged();
                            com.haligali.messenger.util.DiagLog.i("VIEW", "MUC view room=" + roomJid
                                    + " id=" + postId + " from=" + senderKey + " count=" + n);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(REPOST_PREFIX)) {
                        String rest = mucBody.substring(REPOST_PREFIX.length());
                        int sep = rest.indexOf(':');
                        String senderKey = msg.getFrom() != null ? msg.getFrom().toString() : null;
                        if (sep > 0 && senderKey != null) {
                            String targetId = rest.substring(0, sep).trim();
                            String target = rest.substring(sep + 1).trim();
                            boolean changed = ChatStore.applyRepost(roomJid, targetId, senderKey + "@" + target);
                            com.haligali.messenger.util.DiagLog.i("REPOST", "MUC repost room=" + roomJid + " id=" + targetId + " from=" + senderKey + " changed=" + changed);
                        }
                        return;
                    }
                    if (xmpp.isClearControlBody(mucBody)) {
                        long clearTs = 0L;
                        try {
                            clearTs = Long.parseLong(mucBody.substring(CLEAR_PREFIX.length()).trim());
                        } catch (NumberFormatException nfe) {
                            DiagLog.w("CLEAR", "malformed MUC clear control room=" + roomJid
                                    + " body=" + mucBody);
                        }
                        if (clearTs > 0L) xmpp.applyClearedChat(roomJid, clearTs);
                        com.haligali.messenger.util.DiagLog.i("CLEAR", "MUC clear control room=" + roomJid + " at=" + clearTs);
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(COMMENTCFG_PREFIX)) {
                        boolean enabled = mucBody.contains("comments=1");
                        boolean mgr = xmpp.isMucManagerSender(roomJid, msg);
                        com.haligali.messenger.util.DiagLog.i("COMMENT", "MUC config room=" + roomJid
                                + " enabled=" + enabled + " manager=" + mgr);
                        if (mgr && ctx != null) {
                            long cfgTs = xmpp.tsOf(msg);
                            if (cfgTs <= 0L) cfgTs = System.currentTimeMillis();
                            com.haligali.messenger.util.ChannelSettings.setCommentsEnabledFromConfig(
                                    ctx, roomJid, enabled, cfgTs);
                            try {
                                ChatStore.setType(roomJid, ChatStore.typeOf(roomJid));
                            } catch (Throwable t) {
                                DiagLog.w("MUC", "type refresh failed room=" + roomJid + ": " + t);
                            }
                            if (enabled) xmpp.joinDiscussionRoomIfCommentsEnabled(roomJid);
                        } else if (enabled) {
                            // A private discussion room may not answer disco#info
                            // to non-members; try its deterministic JID directly.
                            // A successful join is the proof that the room exists.
                            xmpp.discoverDiscussionRoomIfNeeded(roomJid);
                        }
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(OMEMOCFG_PREFIX)) {
                        boolean enabled = mucBody.contains("encrypted=1");
                        boolean mgr = xmpp.isMucManagerSender(roomJid, msg);
                        com.haligali.messenger.util.DiagLog.i("OMEMO", "MUC omemo config room=" + roomJid
                                + " enabled=" + enabled + " manager=" + mgr);
                        if (mgr && ctx != null) {
                            com.haligali.messenger.util.ChannelSettings.setEncrypted(ctx, roomJid, enabled);
                        }
                        return;
                    }
                    // Key-exchange / encryption-state control messages are 1:1 only.
                    // Never store or display them in group/channel chats.
                    if (mucBody != null && (mucBody.startsWith(Crypto.KEY_PREFIX) || mucBody.startsWith(ENC_PREFIX))) {
                        com.haligali.messenger.util.DiagLog.i("KEY", "ignored control message in MUC room=" + roomJid);
                        return;
                    }
                    if (mucBody != null && mucBody.startsWith(EDIT_PREFIX)) {
                        try {
                            org.json.JSONObject payload = new org.json.JSONObject(mucBody.substring(EDIT_PREFIX.length()).trim());
                            String targetId = payload.optString("id", "");
                            String newText = payload.optString("text", "");
                            if (!targetId.isEmpty() && !newText.trim().isEmpty()) {
                                com.haligali.messenger.model.Msg existing =
                                        ChatStore.getMessage(roomJid, targetId);
                                boolean ownEdit = isOwnMucMessage(muc, msg);
                                if (existing != null && !existing.deletedForAll && existing.outgoing == ownEdit) {
                                    ChatStore.editMessage(roomJid, targetId, newText);
                                    DiagLog.i("EDIT", "MUC edited room=" + roomJid + " id=" + targetId);
                                } else {
                                    DiagLog.w("EDIT", "MUC edit rejected room=" + roomJid
                                            + " id=" + targetId + " exists=" + (existing != null));
                                }
                            }
                        } catch (Throwable t) {
                            DiagLog.w("EDIT", "bad MUC HGEDIT1 payload room=" + roomJid + ": " + t);
                        }
                        return;
                    }
                    // Any other HG* control (polls, votes, channel/OMEMO config,
                    // clears, calls, bridge read/error from newer peers) is
                    // protocol metadata, never a user-visible chat message.
                    if (mucBody != null
                            && !com.haligali.messenger.util.MediaStore.isMediaBody(mucBody)
                            && !com.haligali.messenger.util.Poll.isPoll(mucBody)
                            && mucBody.matches("^HG[A-Z0-9]{2,}(?::|\\n)[\\s\\S]*$")) {
                        DiagLog.i("MUC", "ignored internal control room=" + roomJid
                                + " body=" + mucBody.substring(0, Math.min(24, mucBody.length())));
                        return;
                    }
                    if (ctx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, roomJid)) return;
                    if (sid != null && !sid.isEmpty() && ChatStore.isDeletedId(sid)) return;
                    if (sid != null && !sid.isEmpty()
                            && ChatStore.hasMessage(roomJid, sid)) return;
                    com.haligali.messenger.model.Msg m = new com.haligali.messenger.model.Msg();
                    m.peer = roomJid;
                    m.outgoing = isOwnMucMessage(muc, msg);
                    m.text = msg.getBody();
                    boolean mucMedia = com.haligali.messenger.util.MediaStore.isMediaBody(mucBody);
                    if (mucMedia) {
                        com.haligali.messenger.util.MediaStore.applyMediaBody(m, mucBody);
                        if (m.text == null || m.text.isEmpty()) m.text = com.haligali.messenger.util.MediaStore.displayLabel(m);
                    }
                    // History backfill from the bridge carries <delay> and a
                    // hg-ts fallback extension. Keep the original timestamp and
                    // mark it archived so old messages do not notify or bump unread.
                    long historyTs = xmpp.tsOf(msg);
                    boolean delayed = false;
                    try {
                        delayed = org.jivesoftware.smackx.delay.packet.DelayInformation.from(msg) != null;
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "delay parse failed room=" + roomJid + ": " + t);
                    }
                    if (historyTs <= 0L) {
                        try {
                            for (org.jivesoftware.smack.packet.XmlElement _e : msg.getExtensions()) {
                                if ("hg-ts".equals(_e.getElementName())
                                        && "urn:haligali:bridge:0".equals(_e.getNamespace())
                                        && _e instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                                    historyTs = Long.parseLong(
                                            ((org.jivesoftware.smack.packet.StandardExtensionElement) _e).getAttributeValue("ts"));
                                    delayed = true;
                                    break;
                                }
                            }
                        } catch (Throwable t) {
                            DiagLog.w("MUC", "hg-ts parse failed room=" + roomJid + ": " + t);
                        }
                    }
                    if (historyTs > 0L) {
                        m.timestamp = historyTs;
                        m.authoritativeTimestamp = true;
                    } else {
                        m.timestamp = System.currentTimeMillis();
                    }
                    m.id = sid;
                    m.archived = delayed;
                    try {
                        org.jxmpp.jid.Jid from = msg.getFrom();
                        if (from != null) {
                            String fs = from.toString();
                            int slash = fs.indexOf('/');
                            m.author = (slash >= 0 && slash + 1 < fs.length()) ? fs.substring(slash + 1) : null;
                        }
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "author parse failed room=" + roomJid + ": " + t);
                    }
                    // Telegram bridge sends the real sender name in hg-author;
                    // show it in the group author header instead of "telegram".
                    try {
                        for (org.jivesoftware.smack.packet.XmlElement _e : msg.getExtensions()) {
                            if ("hg-author".equals(_e.getElementName())
                                    && "urn:haligali:bridge:0".equals(_e.getNamespace())
                                    && _e instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                                String an = ((org.jivesoftware.smack.packet.StandardExtensionElement) _e).getAttributeValue("name");
                                if (an != null && !an.trim().isEmpty()) {
                                    m.author = an.trim();
                                    break;
                                }
                            }
                        }
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "bridge author parse failed room=" + roomJid + ": " + t);
                    }
                    try {
                        for (org.jivesoftware.smack.packet.XmlElement _e : msg.getExtensions()) {
                            if ("silent".equals(_e.getElementName()) && "urn:haligali:channel:0".equals(_e.getNamespace())) { m.silent = true; break; }
                        }
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "silent flag parse failed room=" + roomJid + ": " + t);
                    }
                    try {
                        xmpp.applyReplyMetadata(msg, m, roomJid);
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "reply metadata failed room=" + roomJid + ": " + t);
                    }
                    try {
                        xmpp.applyChannelCommentMetadata(msg, m, roomJid);
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "comment metadata failed room=" + roomJid + ": " + t);
                    }
                    m.expiresAt = xmpp.expiryOf(msg);
                    if (m.expiresAt <= 0L) m.expiresAt = xmpp.messageExpiry(roomJid, m.timestamp);
                    // Ensure the room has a proper type so channel posts reach the wall.
                    try {
                        com.haligali.messenger.model.ChatType rt = ChatStore.typeOf(roomJid);
                        if (rt != com.haligali.messenger.model.ChatType.CHANNEL
                                && rt != com.haligali.messenger.model.ChatType.GROUP) {
                            if (roomJid.toLowerCase().contains("hydranews")) {
                                ChatStore.setType(roomJid, com.haligali.messenger.model.ChatType.CHANNEL);
                            } else {
                                final String rj = roomJid;
                                new Thread(() -> {
                                    try {
                                        com.haligali.messenger.model.ChatType detected = xmpp.detectRoomType(rj);
                                        ChatStore.setType(rj, detected);
                                    } catch (Throwable t) {
                                        DiagLog.w("MUC", "room type detect failed room=" + rj + ": " + t);
                                    }
                                }, "room-type-detect").start();
                            }
                        }
                    } catch (Throwable t) {
                        DiagLog.w("MUC", "room type ensure failed room=" + roomJid + ": " + t);
                    }
                    ChatStore.addMessage(m);
                    // Plain MUC rooms (e.g. Telegram bridge) do not pass through
                    // MessageProcessor, so live incoming messages need their own
                    // notification call here. Skip MAM/history replays with <delay>.
                    if (!m.outgoing && ctx != null && !delayed && !m.archived) {
                        try {
                            String notifText = (m.text != null && !m.text.trim().isEmpty())
                                    ? m.text
                                    : com.haligali.messenger.util.MediaStore.displayLabel(m);
                            Notifier.show(ctx, roomJid, notifText, m.silent);
                        } catch (Throwable t) {
                            DiagLog.w("NOTIFY", "MUC notification failed room=" + roomJid + ": " + t);
                        }
                    }
                    if (mucMedia && m.mediaUrl != null && m.mediaKey != null) {
                        final com.haligali.messenger.model.Msg mediaMsg = m;
                        new Thread(() -> {
                            try {
                                java.io.File f = com.haligali.messenger.util.MediaStore.downloadDecrypted(
                                        ctx, mediaMsg.mediaUrl, mediaMsg.mediaKey,
                                        mediaMsg.fileName != null ? mediaMsg.fileName : mediaMsg.mediaKind);
                                mediaMsg.mediaLocalPath = f.getAbsolutePath();
                                if ("image".equals(mediaMsg.mediaKind)) {
                                    mediaMsg.imageUri = android.net.Uri.fromFile(f).toString();
                                }
                                com.haligali.messenger.data.ChatStore.updateMediaLocal(mediaMsg.id, mediaMsg.mediaLocalPath, mediaMsg.imageUri);
                            } catch (Throwable t) {
                                com.haligali.messenger.util.DiagLog.w("MEDIA", "muc media download failed: " + t);
                            }
                        }, "media-dl-muc-plain").start();
                    }
                    xmpp.emitMessage(m);
                    xmpp.scheduleAutoDelete(roomJid, m.id, m.expiresAt);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MUC", "muc message handling failed room=" + roomJid + ": " + t);
                }
            });
            }
            if (!muc.isJoined()) muc.join(org.jxmpp.jid.parts.Resourcepart.from(resource));
        } catch (Throwable t) {
            lastMucJoinError = String.valueOf(t);
            com.haligali.messenger.util.DiagLog.w("MUC", "join failed " + roomJid + ": " + t);
            return false;
        }
        try {
            org.jivesoftware.smackx.muc.MultiUserChat mucNow = mucRooms.get(roomJid);
            boolean joined = mucNow != null && mucNow.isJoined();
            if (joined) {
                xmpp.publishBookmarkAsync(roomJid);
                xmpp.onRoomJoined(roomJid);
            }
            return joined;
        } catch (Throwable t) {
            // The join itself succeeded; only the local bookkeeping after it
            // failed. Report it rather than pretending the room is joined.
            DiagLog.w("MUC", "post-join bookkeeping failed room=" + roomJid + ": " + t);
            return false;
        }
    }

    /**
     * Leaves a MUC room and clears local room/membership state.
     *
     * @param roomJid room bare JID
     * @return {@code true} if leave was completed (or room was already absent)
     */
    public boolean leaveChannel(@Nullable String roomJid) {
        if (roomJid == null) return false;
        try {
            MultiUserChat muc = mucFor(roomJid);
            if (muc != null && muc.isJoined()) {
                try {
                    muc.leave();
                } catch (Throwable t) {
                    DiagLog.w("MUC", "leave failed " + roomJid + ": " + t);
                }
            }
            mucRooms.remove(roomJid);
            xmpp.removeBookmarkAsync(roomJid);
            // Clear local membership flag so the room shows "Join" again instead of composer.
            forgetLocalMembership(roomJid);
            return true;
        } catch (Throwable t) {
            DiagLog.w("MUC", "leave failed " + roomJid + ": " + t);
            // Even on failure, clear local state so the user is not stuck as a "member".
            mucRooms.remove(roomJid);
            forgetLocalMembership(roomJid);
            return true;
        }
    }

    /**
     * Drop the local traces of a room we are leaving.
     *
     * <p>Best effort by design: the user asked to leave, so every step is
     * attempted even if an earlier one throws. Each failure is logged because a
     * missed marker brings the chat back after the next MAM sync.</p>
     */
    private void forgetLocalMembership(String roomJid) {
        if (ctx == null) return;
        try {
            ChannelSettings.setMember(ctx, roomJid, false);
        } catch (Throwable t) {
            DiagLog.w("MUC", "membership flag not cleared room=" + roomJid + ": " + t);
        }
        try {
            DeletedChatsStore.markDeleted(ctx, roomJid);
        } catch (Throwable t) {
            DiagLog.w("MUC", "deleted-chat marker not set room=" + roomJid + ": " + t);
        }
    }

    /**
     * Returns this account's occupant in the room.
     *
     * @param roomJid room bare JID
     * @return own {@link Occupant}, or {@code null} when unavailable
     */
    @Nullable public Occupant ownOccupant(@NonNull String roomJid) {
        try {
            MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return null;
            String own = xmpp.ownBareJid();
            if (own == null || own.isEmpty()) return null;
            return ChannelRoles.ownOccupant(muc, own);
        } catch (Throwable ignored) {
            // Hot path, called from list adapters on every bind: a lookup
            // failure means "no occupant data", not an error worth a log line
            // per row.
        }
        return null;
    }

    /**
     * Checks whether this account currently has participant/owner/admin voice in room.
     *
     * @param roomJid room bare JID
     * @return {@code true} when self occupant can speak as participant/moderator
     */
    public boolean isOwnParticipant(@NonNull String roomJid) {
        try {
            Occupant me = ownOccupant(roomJid);
            return me != null
                    && me.getRole() == org.jivesoftware.smackx.muc.MUCRole.participant;
        } catch (Throwable ignored) {
            // Hot path: "we do not know" is the safe answer for a permission check.
            return false;
        }
    }

    /**
     * Checks whether the MUC instance is currently joined.
     *
     * @param roomJid room bare JID
     * @return {@code true} when joined
     */
    public boolean isJoinedToRoom(@NonNull String roomJid) {
        try {
            MultiUserChat muc = mucFor(roomJid);
            return muc != null && muc.isJoined();
        } catch (Throwable ignored) {
            // Hot path: treat an unusable room object as "not joined".
            return false;
        }
    }

    /**
     * Checks whether this account is present in the room as any occupant.
     *
     * @param roomJid room bare JID
     * @return {@code true} when self occupant exists
     */
    public boolean isSelfOccupant(@NonNull String roomJid) {
        try {
            return ownOccupant(roomJid) != null;
        } catch (Throwable ignored) {
            // Hot path: no occupant info means we cannot claim presence.
            return false;
        }
    }

    /**
     * Checks whether a JID belongs to a MUC conference service.
     *
     * @param jid JID string
     * @return {@code true} for conference JIDs (e.g. {@code @conference.*})
     */
    public static boolean isConferenceJid(@Nullable String jid) {
        if (jid == null) return false;
        return jid.toLowerCase(java.util.Locale.ROOT).contains("conference");
    }

    static String bare(String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        return slash >= 0 ? jid.substring(0, slash) : jid;
    }

    /**
     * Returns the last MUC join error message (for UI display).
     *
     * @return last join error, or {@code null} if none
     */
    @Nullable public String getLastMucJoinError() {
        return lastMucJoinError;
    }
}
