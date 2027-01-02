package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import com.haligali.messenger.R;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Channel;
import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.ChannelRoles;
import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.Crypto;
import com.haligali.messenger.util.DiagLog;

import org.json.JSONObject;
import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.ConnectionConfiguration;
import org.jivesoftware.smack.ConnectionListener;
import org.jivesoftware.smack.StanzaListener;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.iqregister.AccountManager;
import org.jxmpp.jid.Jid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Localpart;
import org.jxmpp.jid.parts.Resourcepart;

import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Singleton wrapper around a Smack {@link XMPPTCPConnection}.
 *
 * Transport: classic XMPP (RFC 6120/6121) over TCP, TLS-if-possible, SASL.
 * E2EE: our own {@link Crypto} layer (AES-256-GCM + ECDH P-256); public keys
 * are exchanged with contacts inside ordinary XMPP {@code <message>} stanzas.
 */
public class XmppManager {

    /** Application-level shared clear-history control; server MAM filtering is per-chat. */
    public static final String CLEAR_PREFIX = "HGCLEAR1:";
    /** Control body: "HGENC1:on" or "HGENC1:off" announces the chat encryption state. */
    public static final String ENC_PREFIX = "HGENC1:";
    /** Control body: "HGDEL1:<message-id>" retracts (delete-for-all) a message. */
    public static final String DEL_PREFIX = "HGDEL1:";
    /** Control body: "HGREACT1:<msg-id>:<emoji>" sets sender's reaction (empty emoji clears). */
    public static final String REACT_PREFIX = "HGREACT1:";
    /** Control body: "HGREPOST1:<orig-msg-id>:<target-peer>" records a forward of origMsgId. */
    public static final String REPOST_PREFIX = "HGREPOST1:";
    /** Control body: "HGVOTE1:<poll-msg-id>:<option,option>" replaces the sender's poll vote. */
    public static final String VOTE_PREFIX = "HGVOTE1:";
    /** Control body: "HGVIEW1:<post-msg-id>" tells the room that this member saw the post. */
    public static final String VIEW_PREFIX = "HGVIEW1:";
    /** Control body: "HGEDIT1:{json id,text}" replaces the text of a sent message. */
    public static final String EDIT_PREFIX = "HGEDIT1:";
    /** Call signaling body: "HGCALL1\n{json}" (offer/answer/decline/busy/end). */
    public static final String CALL_PREFIX = "HGCALL1\n";
    /** Visible placeholder for a room OMEMO post this client could not decrypt. */
    public static final String OMEMO_PLACEHOLDER =
            "⚠️ [зашифрованное сообщение — не удалось расшифровать]";
    /** Control body: "HGCHANCFG1:comments=1|0;discussion=<jid>" toggles channel comments. */
    public static final String COMMENTCFG_PREFIX = "HGCHANCFG1:";
    /** Control body: "HGOMEMOCFG1:encrypted=1|0" toggles room encryption for all members. */
    public static final String OMEMOCFG_PREFIX = "HGOMEMOCFG1:";
    /** Control body: "HGREAD1:<msg-id>" read receipt for a bridged Telegram room. */
    public static final String READ_PREFIX = "HGREAD1:";
    /** Control body: "HGBERR1:{json id,op,error}" reports a bridge send failure. */
    public static final String BRIDGE_ERR_PREFIX = "HGBERR1:";
    private static final String CHANNEL_NS = "urn:haligali:channel:0";

    public interface XmppListener {
        void onConnected(String ownBareJid);
        void onDisconnected(String reason);
        void onMessage(Msg msg);
        void onKeyUpdate(String peer);
        void onError(String message);

        /** A friend request or channel invitation was added, accepted or declined. */
        default void onSocialChanged() {}

        /** The other side switched end-to-end encryption on or off for this chat. */
        default void onEncryptionChanged(String peer, boolean on) {}
    }

    private static XmppManager instance;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> keyAnnounceAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    @NonNull public static synchronized XmppManager get(@NonNull Context ctx) {
        if (instance == null) instance = new XmppManager(ctx.getApplicationContext());
        com.haligali.messenger.data.ChatStore.init(ctx.getApplicationContext());
        return instance;
    }

    // Not final: the presence listener (a field initializer) runs before the
    // constructor body assigns it, and it only reads ctx when a stanza arrives.
    Context ctx;
    private final CopyOnWriteArrayList<XmppListener> listeners = new CopyOnWriteArrayList<>();

    AbstractXMPPConnection conn;
    Crypto crypto = new Crypto();
    SharedPreferences prefs;      // account
    SharedPreferences keyPrefs;   // contact keys + own key
    // MUC state (MultiUserChat instances, join/leave/membership) lives in MucManager.
    private MucManager mucManager;
    // Bot-related XMPP operations (2.1.1.b); delegated to BotManager.
    private BotManager botManager;
    // Public room catalog extracted to RoomCatalogManager (2.1.1.c).
    private RoomCatalogManager roomCatalogManager;
    // Incoming-stanza processing extracted to MessageProcessor (2.1.1.d).
    private MessageProcessor messageProcessor;
    // Connection management extracted to ConnectionManager (2.1.1.e).
    private ConnectionManager connectionManager;

    // connection params
    public String host;
    public int port = 5222;
    public String domain;
    public String username;
    public String resource = "hydra-android";

    private XmppManager(Context ctx) {
        this.ctx = ctx;
        this.domain = XmppDefaults.XMPP_DOMAIN;
        this.host = XmppDefaults.XMPP_HOST;
        this.port = XmppDefaults.XMPP_PORT;
        this.prefs = ctx.getSharedPreferences("haligali_prefs", Context.MODE_PRIVATE);
        String savedUser = prefs.getString("username", "");
        if (savedUser != null && !savedUser.trim().isEmpty()) {
            String selfJid = savedUser.trim().contains("@")
                    ? savedUser.trim() : savedUser.trim() + "@" + domain;
            com.haligali.messenger.util.ProfileNameStore.setSelfJid(selfJid);
        }
        this.keyPrefs = ctx.getSharedPreferences("haligali_keys", Context.MODE_PRIVATE);
        // Migrate installs that still remember an older server address.
        this.prefs.edit()
                .putString("host", XmppDefaults.XMPP_HOST)
                .putInt("port", XmppDefaults.XMPP_PORT)
                .putString("domain", XmppDefaults.XMPP_DOMAIN)
                .apply();
        // A stable per-install resource. Using the same fixed resource on every
        // launch made a fresh session kick the previous one ("Replaced by new
        // connection"), which dropped live messages during reconnects.
        String savedResource = prefs.getString("resource", "");
        if (savedResource == null || savedResource.isEmpty()
                || savedResource.equals("hydra") || savedResource.equals("hydra-android")
                || savedResource.equals("haligali") || savedResource.equals("haligali-android")) {
            savedResource = "hydra-" + java.util.UUID.randomUUID().toString().substring(0, 8);
            prefs.edit().putString("resource", savedResource).apply();
        }
        this.resource = savedResource;
        this.mucManager = new MucManager(this);
        migrateRoomMembership();
        this.botManager = new BotManager(this);
        this.roomCatalogManager = new RoomCatalogManager(this);
        this.messageProcessor = new MessageProcessor(this);
        this.connectionManager = new ConnectionManager(this);
    }

    // ---------------- listeners ----------------

    public void addListener(@NonNull XmppListener l) { listeners.add(l); }
    public void removeListener(@NonNull XmppListener l) { listeners.remove(l); }

    /** Epoch millis of the most recent successful (re)connect; used to ignore
     *  call offers that arrive during the initial sync window. */
    public static volatile long lastConnectedAt = 0L;
    void emitConnected(String jid) {
        lastConnectedAt = System.currentTimeMillis();
        com.haligali.messenger.util.ProfileNameStore.setSelfJid(jid);
        for (XmppListener l : listeners) safe(() -> l.onConnected(jid));
    }
    void emitDisconnected(String r) { for (XmppListener l : listeners) safe(() -> l.onDisconnected(r)); }
    void emitMessage(Msg m) { for (XmppListener l : listeners) safe(() -> l.onMessage(m)); }
    void emitKeyUpdate(String p) { for (XmppListener l : listeners) safe(() -> l.onKeyUpdate(p)); }
    void emitError(String m) { for (XmppListener l : listeners) safe(() -> l.onError(m)); }
    void emitSocialChanged() { for (XmppListener l : listeners) safe(l::onSocialChanged); }
    void emitEncryptionChanged(String p, boolean on) {
        for (XmppListener l : listeners) safe(() -> l.onEncryptionChanged(p, on));
    }

    interface Run { void run(); }
    void safe(Run r) { try { r.run(); } catch (Throwable ignored) {} }

    // ---------------- crypto keys ----------------

    @NonNull public String ownPublicKeyB64() { return crypto.publicKeyB64(); }

    public boolean hasKeyFor(@NonNull String bareJid) {
        if (keyPrefs.getString("key:" + bareJid, null) != null) return true;
        // A key kept only in history still lets us encrypt/decrypt; treat it
        // as "having a key" so updates do not disable live traffic.
        String hist = keyPrefs.getString("keyhist:" + bareJid, null);
        if (hist == null || hist.trim().isEmpty()) return false;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(hist);
            String ownKey = crypto.publicKeyB64();
            for (int i = 0; i < arr.length(); i++) {
                String b64 = arr.optString(i, "");
                if (b64.isEmpty() || b64.equals(ownKey)) continue;
                try { com.haligali.messenger.util.Crypto.parsePublicKey(b64); return true; }
                catch (GeneralSecurityException ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "key history read failed: " + t);
        }
        return false;
    }

    @NonNull public String contactKeyB64(@NonNull String bareJid) {
        String cur = keyPrefs.getString("key:" + bareJid, null);
        if (cur != null) return cur;
        String hist = keyPrefs.getString("keyhist:" + bareJid, null);
        if (hist == null) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(hist);
            String ownKey = crypto.publicKeyB64();
            for (int i = 0; i < arr.length(); i++) {
                String b64 = arr.optString(i, "");
                if (b64.isEmpty() || b64.equals(ownKey)) continue;
                try { com.haligali.messenger.util.Crypto.parsePublicKey(b64); return b64; }
                catch (GeneralSecurityException ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "key history read failed: " + t);
        }
        return null;
    }

    PublicKey contactPublicKey(String bareJid) {
        String b64 = keyPrefs.getString("key:" + bareJid, null);
        if (b64 == null) {
            // Fall back to the newest usable key kept in history (e.g. after an
            // update that cleared the current slot). This keeps outgoing HGENC1
            // encryption working instead of failing closed.
            b64 = contactKeyB64(bareJid);
        }
        if (b64 == null) return null;
        if (b64.equals(crypto.publicKeyB64())) {
            // Corrupted entry from the old carbon-copy bug: this is our own key, not the peer's.
            com.haligali.messenger.util.DiagLog.w("KEY", "discarding own key stored for " + bareJid);
            keyPrefs.edit().remove("key:" + bareJid).apply();
            return null;
        }
        try { return Crypto.parsePublicKey(b64); } catch (GeneralSecurityException e) {
            com.haligali.messenger.util.DiagLog.w("KEY", "stored contact key is invalid for " + bareJid + ": " + e);
            return null;
        }
    }

    /** How many replaced peer keys stay available for archived ciphertext. */
    static final int MAX_CONTACT_KEY_HISTORY = 16;

    /**
     * Prepend a key to the history JSON array, dropping duplicates, the
     * excluded key (usually the new current key) and anything past the cap.
     * Shared by live key rotation and the one-time migration so an update can
     * never erase a key that still protects archived messages.
     */
    static String prependKeyHistory(String existingJson, String newKey, String excludeKey, int max) {
        try {
            org.json.JSONArray arr = new org.json.JSONArray();
            if (newKey != null && !newKey.isEmpty() && !newKey.equals(excludeKey)) arr.put(newKey);
            if (existingJson != null && !existingJson.isEmpty()) {
                org.json.JSONArray prev = new org.json.JSONArray(existingJson);
                for (int i = 0; i < prev.length() && arr.length() < max; i++) {
                    String p = prev.optString(i, "");
                    if (p.isEmpty() || p.equals(excludeKey)) continue;
                    boolean dup = false;
                    for (int j = 0; j < arr.length(); j++) {
                        if (p.equals(arr.optString(j, ""))) { dup = true; break; }
                    }
                    if (!dup) arr.put(p);
                }
            }
            return arr.toString();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "key history merge failed: " + t);
            return existingJson;
        }
    }

    /**
     * All keys tried when decrypting from a peer: current first, then previous
     * keys kept in {@code keyhist:<peer>} (JSON array). A peer who reinstalls
     * gets a new keypair; without history every archived HGENC1 message under
     * the old key became permanently undecryptable.
     */
    java.util.List<PublicKey> contactPublicKeys(String bareJid) {
        java.util.List<PublicKey> out = new java.util.ArrayList<>();
        PublicKey current = contactPublicKey(bareJid);
        if (current != null) out.add(current);
        String hist = keyPrefs.getString("keyhist:" + bareJid, null);
        if (hist != null && !hist.isEmpty()) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(hist);
                for (int i = 0; i < arr.length(); i++) {
                    String b64 = arr.optString(i, "");
                    if (b64.isEmpty() || b64.equals(crypto.publicKeyB64())) continue;
                    try {
                        PublicKey k = Crypto.parsePublicKey(b64);
                        boolean dup = false;
                        for (PublicKey existing : out) {
                            if (java.util.Arrays.equals(existing.getEncoded(), k.getEncoded())) { dup = true; break; }
                        }
                        if (!dup) out.add(k);
                    } catch (GeneralSecurityException ignored) {}
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("KEY", "contact key history unreadable for " + bareJid + ": " + t);
            }
        }
        return out;
    }

    /** @return true when the stored key actually changed (new peer or reinstall). */
    boolean storeContactKey(String bareJid, String pubB64) {
        String old = keyPrefs.getString("key:" + bareJid, null);
        if (pubB64.equals(old)) return false;
        android.content.SharedPreferences.Editor ed = keyPrefs.edit().putString("key:" + bareJid, pubB64);
        // Keep the replaced key decryptable for archived messages (history, newest first).
        if (old != null && !old.isEmpty() && !old.equals(pubB64) && !old.equals(crypto.publicKeyB64())) {
            String hist = keyPrefs.getString("keyhist:" + bareJid, null);
            String merged = prependKeyHistory(hist, old, pubB64, MAX_CONTACT_KEY_HISTORY);
            if (merged != null) ed.putString("keyhist:" + bareJid, merged);
            com.haligali.messenger.util.DiagLog.w("KEY",
                    "contact key changed peer=" + bareJid + " (previous key kept for old messages)");
        }
        ed.apply();
        return true;
    }

    // ---- MUC channels (XEP-0045) ----
    private volatile String lastMucJoinError = "";

    private org.jivesoftware.smackx.muc.MultiUserChat mucFor(String roomJid) {
        return mucManager.mucFor(roomJid);
    }

    /** True when a MUC stanza was sent by us (own reflection). */
    private boolean isOwnMucMessage(org.jivesoftware.smackx.muc.MultiUserChat muc,
                                    org.jivesoftware.smack.packet.Message msg) {
        return mucManager.isOwnMucMessage(muc, msg);
    }

    /** Explicit join by the user (Join button, deeplink, invite): join and remember membership. */
    public boolean joinRoomAsMember(@NonNull String roomJid) {
        return mucManager.joinRoomAsMember(roomJid);
    }

    private void markRoomMember(String roomJid) {
        mucManager.markRoomMember(roomJid);
    }

    /**
     * One-time migration: rooms already in this account's chat list were joined
     * by older builds (which joined every opened room automatically). Mark them
     * as members so existing chats keep working.
     */
    private void migrateRoomMembership() {
        mucManager.migrateRoomMembership();
    }

    /**
     * True when this account is a member of the room: joined before (local
     * flag), currently an occupant, or has a member/admin/owner affiliation.
     * Used to show the Join button only to non-members.
     */
    public boolean isRoomMember(@NonNull String roomJid) {
        return mucManager.isRoomMember(roomJid);
    }

    public boolean joinChannel(@NonNull String roomJid) {
        return mucManager.joinChannel(roomJid);
    }

    // ---- server bookmarks (XEP-0048 private XML; ejabberd mod_private) ----
    // Rooms joined on one device reappear on the next login (and on other
    // devices): every successful join/leave mirrors a bookmark to the
    // server, and syncBookmarks() merges server bookmarks that this device
    // does not know yet. Locally deleted chats always win.

    private final Object bookmarkLock = new Object();

    // Self-repair + room-photo dedupe (see onRoomJoined / fetchRoomAvatar).
    private static final java.util.Set<String> ROOM_REPAIR_INFLIGHT =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Set<String> ROOM_AVATAR_INFLIGHT =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private static final java.util.Map<String, Long> ROOM_AVATAR_MISS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> ROOM_AVATAR_LAST_FETCH =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, Long> LAST_ADMINS_ONLY_CHANGE =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<String> DISCUSSION_PROBE_INFLIGHT =
            java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    /**
     * Join the discussion room of a channel when its comments are enabled
     * locally. Channel members need the discussion room joined to see
     * comment counts/list and to be able to write comments.
     */
    void joinDiscussionRoomIfCommentsEnabled(String channelJid) {
        try {
            if (channelJid == null || ctx == null) return;
            if (!com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, channelJid)) return;
            String discussionJid = com.haligali.messenger.util.ChannelSettings.discussionJid(channelJid);
            if (discussionJid == null || discussionJid.isEmpty()) return;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(discussionJid);
            boolean joined = muc != null && muc.isJoined();
            if (!joined) joined = joinChannel(discussionJid);
            if (joined) syncArchiveForChat(discussionJid);
        } catch (Throwable t) {
            // A channel with comments enabled that silently fails here shows an
            // empty discussion thread with no hint why.
            DiagLog.w("COMMENT",
                    "discussion join for comments failed channel=" + channelJid + ": " + t);
        }
    }

    /**
     * Probe the deterministic discussion JID directly for channels whose local
     * comments flag is not authoritative. Private MUC rooms may deny disco#info
     * to non-members, but a normal join is allowed because the room is not
     * members-only. A successful join proves that the discussion room exists.
     */
    void discoverDiscussionRoomIfNeeded(String channelJid) {
        if (channelJid == null || ctx == null || !ChatStore.isChannel(channelJid)) return;
        boolean enabled = com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, channelJid);
        if (com.haligali.messenger.util.ChannelSettings.commentsExplicitlyDisabled(ctx, channelJid)) return;
        if (enabled) {
            joinDiscussionRoomIfCommentsEnabled(channelJid);
            return;
        }
        synchronized (DISCUSSION_PROBE_INFLIGHT) {
            if (!DISCUSSION_PROBE_INFLIGHT.add(channelJid)) return;
        }
        new Thread(() -> {
            try { ensureDiscussionRoom(channelJid, false); }
            catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("COMMENT", "discussion probe failed channel="
                        + channelJid + ": " + t);
            } finally {
                DISCUSSION_PROBE_INFLIGHT.remove(channelJid);
            }
        }, "comment-room-probe").start();
    }

    /**
     * After a successful join: fetch the room photo into the local cache and
     * repair rooms created with the old broken config submit. Such groups
     * stayed server-moderated, so an invited member joined as a visitor and
     * could not write. The owner/admin device silently unmoderates its own
     * open group; a plain member whose stored type says CHANNEL but who
     * actually joined as a participant gets retyped to GROUP.
     */
    void onRoomJoined(String roomJid) {
        if (roomJid == null) return;
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(roomJid)) {
            com.haligali.messenger.data.ChatStore.setType(roomJid,
                    com.haligali.messenger.model.ChatType.GROUP);
            try {
                if (ctx != null) {
                    com.haligali.messenger.util.ChannelSettings.setAdminsOnly(ctx, roomJid, false);
                }
            } catch (Throwable t) {
                DiagLog.w("MUC", "bridge room flags reset failed room=" + roomJid + ": " + t);
            }
            new Thread(() -> refreshBridgeRoomTitle(roomJid), "bridge-room-title").start();
        }
        if (ChatStore.isChannel(roomJid)) discoverDiscussionRoomIfNeeded(roomJid);
        else joinDiscussionRoomIfCommentsEnabled(roomJid);
        try {
            if (ctx != null) fetchRoomAvatar(roomJid);
        } catch (Throwable t) {
            // Cosmetic only: the room still opens, just with the initial letter.
            DiagLog.w("AVATAR", "room avatar fetch not started room=" + roomJid + ": " + t);
        }
        boolean added;
        synchronized (ROOM_REPAIR_INFLIGHT) { added = ROOM_REPAIR_INFLIGHT.add(roomJid); }
        // History of a room lives in the ROOM archive (XEP-0313 on the MUC
        // service), not in the user archive: without this request a joined
        // channel or group reopened empty on a fresh install.
        if (isConferenceJid(roomJid)) syncArchiveForRoom(roomJid);
        if (!added) return;
        final String room = roomJid;
        new Thread(() -> {
            try {
                com.haligali.messenger.model.ChatType type = ChatStore.typeOf(room);
                if (ChatStore.isBridgePeer(room) && type != com.haligali.messenger.model.ChatType.GROUP) {
                    // Imported Telegram rooms are always ordinary groups, never channels.
                    ChatStore.setType(room, com.haligali.messenger.model.ChatType.GROUP);
                    type = com.haligali.messenger.model.ChatType.GROUP;
                }
                if (type != com.haligali.messenger.model.ChatType.GROUP
                        && type != com.haligali.messenger.model.ChatType.CHANNEL) {
                    // Rooms synced from bookmarks / first join have no stored kind
                    // yet: without this they stayed DIRECT (no sender headers, no
                    // group permissions) until the user opened room settings.
                    com.haligali.messenger.model.ChatType detected = detectRoomType(room);
                    if (detected == com.haligali.messenger.model.ChatType.GROUP
                            || detected == com.haligali.messenger.model.ChatType.CHANNEL) {
                        ChatStore.setType(room, detected);
                        type = detected;
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "room kind detected room=" + room + " type=" + detected);
                    }
                } else if (type == com.haligali.messenger.model.ChatType.CHANNEL) {
                    // Repair poisoned CHANNEL records: explicit group invite or
                    // clearly unmoderated room (and not admins-only mode) means GROUP.
                    String invitedKind = "";
                    try { invitedKind = ctx == null ? "" : com.haligali.messenger.util.ChannelInviteStore.kind(ctx, room); } catch (Throwable ignored) {}
                    boolean adminsOnly = ctx != null
                            && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, room);
                    if ("group".equalsIgnoreCase(invitedKind)) {
                        ChatStore.setType(room, com.haligali.messenger.model.ChatType.GROUP);
                        type = com.haligali.messenger.model.ChatType.GROUP;
                        com.haligali.messenger.util.DiagLog.i("MUC", "room kind repaired on join (invite=group) room=" + room);
                    } else if (!adminsOnly) {
                        Boolean moderated = roomModeratedFlag(room);
                        if (moderated != null && !moderated.booleanValue()) {
                            ChatStore.setType(room, com.haligali.messenger.model.ChatType.GROUP);
                            type = com.haligali.messenger.model.ChatType.GROUP;
                            com.haligali.messenger.util.DiagLog.i("MUC", "room kind repaired on join (unmoderated) room=" + room);
                        }
                    }
                } else if (type == com.haligali.messenger.model.ChatType.GROUP
                        && !ChatStore.isBridgePeer(room)) {
                    // A GROUP that should be a CHANNEL: server reports moderated=true
                    // and we're not in admins-only mode. This happens when a channel
                    // was mistakenly typed as GROUP (old bug) or the stored type is stale.
                    // Only repair if we're a member (not banned) - otherwise the room
                    // type doesn't matter since we can't interact anyway.
                    String role = channelRole(room);
                    boolean member = "OWNER".equals(role) || "ADMIN".equals(role) || "SUBSCRIBER".equals(role);
                    if (member) {
                        Boolean moderated = roomModeratedFlag(room);
                        boolean adminsOnly = ctx != null
                                && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, room);
                        if (moderated != null && moderated.booleanValue() && !adminsOnly) {
                            ChatStore.setType(room, com.haligali.messenger.model.ChatType.CHANNEL);
                            type = com.haligali.messenger.model.ChatType.CHANNEL;
                            com.haligali.messenger.util.DiagLog.i("MUC", "room kind repaired on join (group->channel) room=" + room);
                        }
                    }
                }
                if (type == com.haligali.messenger.model.ChatType.GROUP) {
                    boolean adminsOnly = ctx != null
                            && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, room);
                    // Leave a just-applied admins-only toggle alone.
                    Long toggled = LAST_ADMINS_ONLY_CHANGE.get(room);
                    boolean recentlyToggled = toggled != null
                            && System.currentTimeMillis() - toggled < 5000L;
                    if (!adminsOnly && !recentlyToggled) {
                        // Only someone who can reconfigure the room (OWNER/ADMIN
                        // affiliation) may unmoderate it. An owner joining their
                        // own moderated group arrives as role moderator (not
                        // visitor), so drive the check off affiliation via
                        // channelRole, not occupant role.
                        String role = channelRole(room);
                        if ("OWNER".equals(role) || "ADMIN".equals(role)) {
                            boolean ok = setAdminsOnly(room, false);
                            com.haligali.messenger.util.DiagLog.i("MUC",
                                    "repaired moderated group room=" + room + " ok=" + ok);
                        }
                    }
                }
                // A stored CHANNEL is never retyped from the occupant role.
                // Channel and group are separate entities: a channel can be
                // unmoderated or give voice to subscribers, and its members
                // still have role participant. The bug that inferred GROUP
                // from "participant" silently turned public channels into
                // groups after every join.
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "room repair failed " + room + ": " + t);
            } finally {
                ROOM_REPAIR_INFLIGHT.remove(room);
            }
            // OMEMO: when joining an encrypted room, refresh device lists for
            // all occupants so that outgoing posts can be encrypted for every
            // member, and announce our key so members can encrypt for us.
            try {
                if (ctx != null
                        && com.haligali.messenger.util.ChannelSettings.encrypted(ctx, room)) {
                    com.haligali.messenger.util.OmemoSupport omemo =
                            com.haligali.messenger.util.OmemoSupport.get();
                    org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(room);
                    if (omemo.available && muc != null && muc.isJoined()) {
                        try {
                            omemo.manager().requestDeviceListUpdateFor(omemo.manager().getOwnJid());
                        } catch (Throwable t) {
                            // The room itself is joined and usable; only OMEMO
                            // setup for our own device list is incomplete.
                            com.haligali.messenger.util.DiagLog.w("OMEMO",
                                    "own device list refresh failed room=" + room + ": " + t);
                        }
                        for (org.jxmpp.jid.EntityFullJid e : muc.getOccupants()) {
                            try {
                                org.jivesoftware.smackx.muc.Occupant occ =
                                        muc.getOccupant(e);
                                org.jxmpp.jid.Jid real = occ != null ? occ.getJid() : null;
                                if (real == null || real.asBareJid() == null) continue;
                                try {
                                    omemo.manager().requestDeviceListUpdateFor(real.asBareJid());
                                } catch (Throwable ignored) {
                                    // One occupant's device list is unavailable:
                                    // encrypting for the others still works, and
                                    // logging per occupant would flood the log on
                                    // every join of a large room.
                                }
                            } catch (Throwable t) {
                                com.haligali.messenger.util.DiagLog.w("OMEMO",
                                        "occupant lookup failed room=" + room + ": " + t);
                            }
                        }
                    } else if (com.haligali.messenger.util.ChannelSettings.encrypted(ctx, room)) {
                        // Turns on OMEMO for a room whose key exchange is not
                        // ready: posts would go out unencrypted or fail.
                        com.haligali.messenger.util.DiagLog.w("OMEMO",
                                "encrypted room has no OMEMO session room=" + room
                                        + " available=" + omemo.available);
                    }
                    // Announce our custom-Crypto key to room occupants (HGKEY1)
                    // so they can set up ECDH for any non-OMEMO fallback path.
                    announceKey(room, true);
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("OMEMO",
                        "device list refresh after join failed room=" + room + ": " + t);
            }
        }, "room-repair").start();
    }

    void publishBookmarkAsync(String roomJid) {
        if (roomJid == null) return;
        final AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            synchronized (bookmarkLock) {
                try {
                    org.jivesoftware.smackx.bookmarks.BookmarkManager bm =
                            org.jivesoftware.smackx.bookmarks.BookmarkManager.getBookmarkManager(c);
                    if (!bm.isSupported()) {
                        com.haligali.messenger.util.DiagLog.i("BOOKMARK", "server without bookmark support");
                        return;
                    }
                    String name = null;
                    try { name = com.haligali.messenger.data.ChatStore.titleFor(roomJid); } catch (Throwable ignored) {}
                    if (name == null || name.trim().isEmpty()) {
                        int at = roomJid.indexOf('@');
                        name = at > 0 ? roomJid.substring(0, at) : roomJid;
                    }
                    bm.addBookmarkedConference(name, JidCreate.entityBareFrom(roomJid), true, null, null);
                    com.haligali.messenger.util.DiagLog.i("BOOKMARK", "published room=" + roomJid);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("BOOKMARK", "publish failed " + roomJid + ": " + t);
                }
            }
        }, "bookmark-publish").start();
    }

    void removeBookmarkAsync(String roomJid) {
        if (roomJid == null) return;
        final AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            synchronized (bookmarkLock) {
                try {
                    org.jivesoftware.smackx.bookmarks.BookmarkManager bm =
                            org.jivesoftware.smackx.bookmarks.BookmarkManager.getBookmarkManager(c);
                    bm.removeBookmarkedConference(JidCreate.entityBareFrom(roomJid));
                    com.haligali.messenger.util.DiagLog.i("BOOKMARK", "removed room=" + roomJid);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("BOOKMARK", "remove failed " + roomJid + ": " + t);
                }
            }
        }, "bookmark-remove").start();
    }

    /** Merge server-side bookmarks unknown on this device (joined rooms). */
    void syncBookmarks() {
        final AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        final long gen = ChatStore.currentGeneration();
        new Thread(() -> {
            try {
                java.util.List<org.jivesoftware.smackx.bookmarks.BookmarkedConference> list;
                synchronized (bookmarkLock) {
                    org.jivesoftware.smackx.bookmarks.BookmarkManager bm =
                            org.jivesoftware.smackx.bookmarks.BookmarkManager.getBookmarkManager(c);
                    if (!bm.isSupported()) return;
                    list = bm.getBookmarkedConferences();
                }
                if (list == null || ChatStore.currentGeneration() != gen) return;
                for (org.jivesoftware.smackx.bookmarks.BookmarkedConference bc : list) {
                    if (ChatStore.currentGeneration() != gen) return;
                    String roomJid = bc == null || bc.getJid() == null
                            ? null : bc.getJid().toString();
                    try {
                        if (roomJid == null) continue;
                        if (!isConferenceJid(roomJid)) continue;
                        if (ctx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, roomJid)) {
                            removeBookmarkAsync(roomJid);
                            continue;
                        }
                        boolean known = false;
                        for (String p : ChatStore.roomPeers()) if (p.equalsIgnoreCase(roomJid)) { known = true; break; }
                        if (known) continue;
                        ChatStore.ensureThread(roomJid, bc.getName());
                        markRoomMember(roomJid);
                        joinChannel(roomJid);
                        com.haligali.messenger.util.DiagLog.i("BOOKMARK", "synced room=" + roomJid);
                    } catch (Throwable t) {
                        // The bookmarked room stays in the sidebar but never
                        // receives anything if this join keeps failing.
                        DiagLog.w("BOOKMARK",
                                "bookmark sync join failed room=" + roomJid + ": " + t);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("BOOKMARK", "sync failed: " + t);
            }
        }, "bookmark-sync").start();
    }

    public void joinChannels() {
        ChatStore.init(ctx);
        repairRoomKindsV2();
        repairRoomKindsV4();
        repairRoomKindsV5();
        repairRoomKindsV6();
        // Rejoin every MUC room: channels AND groups. Without the join the
        // room has no MUC listener, so messages neither arrive nor can be
        // sent (sendChannelMessage requires muc.isJoined()).
        // PERF: Run joins in parallel with a small thread pool instead of
        // sequentially blocking on each MUC round-trip (which could take
        // seconds per room on slow connections).
        java.util.List<String> peers = new java.util.ArrayList<>(ChatStore.roomPeers());
        if (ctx != null) {
            peers.removeIf(p -> com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, p));
        }
        // A room the user only previews (not a member) is never joined on login.
        peers.removeIf(p -> !isRoomMember(p));
        final long joinGen = ChatStore.currentGeneration();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        for (String peer : peers) {
            final String room = peer;
            pool.submit(() -> {
                try {
                    if (ChatStore.currentGeneration() != joinGen) return;
                    joinChannel(room);
                } catch (Throwable ignored) {}
            });
        }
        pool.shutdown();
        // Rejoin discussion rooms for channels whose comments are enabled here.
        // Never create one at login: a subscriber must not become owner of a
        // discussion room the channel owner has not created yet.
        // The enabled flag also lives in a server-side room: if this device
        // has no local record (reinstall / data loss / relogin), the
        // discussion room's existence on the server restores it. An explicit
        // local OFF is respected and never overridden by the probe.
        if (ctx != null) {
            for (String peer : ChatStore.channelPeers()) {
                try {
                    if (com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, peer)) continue;
                    if (com.haligali.messenger.util.ChannelSettings.commentsExplicitlyDisabled(ctx, peer)) continue;
                    // Do not rely on disco#info: the discussion room is
                    // intentionally private/unlisted. ensureDiscussionRoom
                    // attempts a direct join and never creates when false.
                    ensureDiscussionRoom(peer, false);
                } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Refresh a bridge room's display title from server disco#info. Always
     * overwrites stale local titles that were persisted as the raw room JID
     * (e.g. "hydra-tg-s3973369202@conference.localhost") before the bridge
     * metadata existed.
     */
    public void refreshBridgeRoomTitle(@Nullable String roomJid) {
        if (roomJid == null || ctx == null || !ChatStore.isBridgePeer(roomJid)) return;
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        try {
            RoomPreview rp = roomPreview(roomJid);
            if (rp == null || rp.name == null) return;
            String name = rp.name.trim();
            if (name.isEmpty() || name.equalsIgnoreCase(roomJid)
                    || name.equalsIgnoreCase(displayName(roomJid))) return;
            String current = ChatStore.titleFor(roomJid);
            if (current == null || !current.trim().equals(name)) {
                ChatStore.setTitle(roomJid, name);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("BRIDGE",
                    "room title refresh failed room=" + roomJid + ": " + t);
        }
    }

    /**
     * Materialize an imported Telegram bridge room on this device: create the
     * local group thread, mark membership, join the MUC (so messages/avatars
     * arrive), resolve its human title and cache its vCard photo. Safe to call
     * repeatedly from a background thread.
     */
    public void ensureBridgeRoom(@Nullable String roomJid) {
        if (roomJid == null || ctx == null || !ChatStore.isBridgePeer(roomJid)) return;
        try {
            ChatStore.init(ctx);
            ChatStore.ensureThread(roomJid, null, com.haligali.messenger.model.ChatType.GROUP);
            com.haligali.messenger.util.ChannelSettings.setMember(ctx, roomJid, true);
            com.haligali.messenger.util.ChannelSettings.setAdminsOnly(ctx, roomJid, false);
            AbstractXMPPConnection c = conn;
            if (c != null && c.isAuthenticated() && !isJoinedToRoom(roomJid)) {
                joinChannel(roomJid);
            }
            refreshBridgeRoomTitle(roomJid);
            if (roomPhotoNeedsSync(roomJid)) {
                try { fetchRoomAvatar(roomJid); } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("AVATAR",
                            "bridge room avatar fetch failed room=" + roomJid + ": " + t);
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("BRIDGE",
                    "ensureBridgeRoom failed room=" + roomJid + ": " + t);
        }
    }

    @NonNull public String createChannel(@NonNull String name) { return createRoom(name, false, null); }

    /** Create a channel with an explicit @username (room localpart), or null when taken/invalid. */
    @NonNull public String createChannel(@NonNull String name, @NonNull String username) { return createRoom(name, false, username); }

    /** Group chat: same MUC room without moderation, so every member can post. */
    @NonNull public String createGroup(@NonNull String name) { return createRoom(name, true, null); }

    /** Create a group chat with an explicit @username (room localpart), or null when taken/invalid. */
    @NonNull public String createGroup(@NonNull String name, @NonNull String username) { return createRoom(name, true, username); }

    private String createRoom(String name, boolean group, String explicitUsername) {
        if (conn == null || name == null || name.trim().isEmpty()) return null;
        ChatStore.init(ctx);
        try {
            boolean explicit = explicitUsername != null && !explicitUsername.trim().isEmpty();
            String slug;
            if (explicit) {
                slug = com.haligali.messenger.util.Usernames.normalize(explicitUsername)
                        .replaceAll("[^a-z0-9_]", "");
                if (slug.isEmpty()) return null;
            } else {
                slug = name.toLowerCase().replaceAll("[^a-z0-9]", "");
                if (slug.isEmpty()) slug = "ch" + System.currentTimeMillis();
            }
            String roomJid = slug + "@conference." + domain;
            // Avoid colliding with an existing room (channel vs group slug clash).
            // An explicitly chosen username is never silently suffixed: the
            // caller validates availability up front and must retry differently.
            try {
                for (String existing : listChannels()) {
                    if (roomJid.equalsIgnoreCase(existing)) {
                        if (explicit) return null;
                        slug = slug + (System.currentTimeMillis() % 100000);
                        roomJid = slug + "@conference." + domain;
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return null;
            if (!muc.isJoined()) {
                String creatorNickname = this.username != null ? this.username : "user";
                muc.create(org.jxmpp.jid.parts.Resourcepart.from(creatorNickname));
            }
            // Channels are moderated (owner/admins publish); group chats are
            // open (every participant posts). Both start published in the
            // catalog; an admin can unpublish or make the room private later.
            try {
                // Take the server's own form and change only these answers.
                // MucConfigFormManager builds a fresh partial form, which
                // ejabberd rejects wholesale — the room then kept the server
                // default (moderated), so "groups" silently became channels
                // and invited members could not write.
                org.jivesoftware.smackx.xdata.form.FillableForm form =
                        muc.getConfigurationForm().getFillableForm();
                // Some fields (e.g. muc#roomconfig_mam on ejabberd) may be
                // absent from the server form: one raw setAnswer threw and
                // aborted the whole configuration, leaving the room at server
                // defaults (moderated => a group turned into a channel).
                // formAnswer skips unknown fields and still sends the form.
                formAnswer(form, "muc#roomconfig_moderatedroom", !group);
                formAnswer(form, "muc#roomconfig_publicroom", true);
                formAnswer(form, "muc#roomconfig_membersonly", false);
                formAnswer(form, "muc#roomconfig_roomname", name.trim());
                // Rooms created without an explicit answer here stay
                // non-persistent: ejabberd never stores them in muc_room, so
                // the room and its whole MAM archive vanish on restart.
                formAnswer(form, "muc#roomconfig_persistentroom", true);
                formAnswer(form, "muc#roomconfig_mam", true);
                if (group) {
                    // Groups must expose real JIDs or membership/OMEMO role
                    // checks for occupants cannot work.
                    // Semi-anonymous rooms hide occupant JIDs, which breaks the
                    // membership/role checks this app relies on.
                    formAnswer(form, "muc#roomconfig_whois", "anyone");
                }
                muc.sendConfigurationForm(form);
                com.haligali.messenger.util.DiagLog.i("MUC",
                        "room configured group=" + group + " room=" + roomJid);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "configure room failed: " + t);
            }
            mucManager.trackRoom(roomJid, muc);
            if (ctx != null) com.haligali.messenger.util.DeletedChatsStore.forget(ctx, roomJid);
            joinChannel(roomJid);
            com.haligali.messenger.util.DeletedChatsStore.forget(ctx, roomJid);
            com.haligali.messenger.model.ChatType type = group
                    ? com.haligali.messenger.model.ChatType.GROUP
                    : com.haligali.messenger.model.ChatType.CHANNEL;
            ChatStore.ensureThread(roomJid, name, type);
            ChatStore.setType(roomJid, type);
            markRoomMember(roomJid);
            if (ctx != null) {
                com.haligali.messenger.util.ChannelSettings.setPublished(ctx, roomJid, true);
                com.haligali.messenger.util.ChannelSettings.setAdminsOnly(ctx, roomJid, false);
            }
            // Channels get comments enabled by default so readers can discuss posts.
            if (!group) {
                try { setChannelCommentsEnabled(roomJid, true); } catch (Throwable ignored) {}
            }
            return roomJid;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "create room failed: " + t);
            return null;
        }
    }

    /** Best-effort list of public MUC rooms on the conference service. */
    @NonNull public java.util.List<String> listChannels() {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null) return out;
        ChatStore.init(ctx);
        try {
            org.jivesoftware.smackx.muc.MultiUserChatManager mgr =
                    org.jivesoftware.smackx.muc.MultiUserChatManager.getInstanceFor(conn);
            org.jxmpp.jid.DomainBareJid service =
                    org.jxmpp.jid.impl.JidCreate.domainBareFrom("conference." + domain);
            for (org.jivesoftware.smackx.muc.HostedRoom r : mgr.getRoomsHostedBy(service).values()) {
                try {
                    if (r != null && r.getJid() != null) out.add(r.getJid().toString());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "list failed: " + t);
        }
        return out;
    }

    /** Rich catalog of public MUC rooms: name, description, member count. */
    /** ejabberd disco#items appends occupant info to room names ("name (2)",
     *  "name (private, 1)"); the roomconfig name carries no such suffix.
     *  Strip it so catalogs and settings show the real room name. */
    @NonNull public static String cleanRoomDisplayName(@Nullable String name) {
        if (name == null) return "";
        return name.replaceAll("\\s*\\((?:private,\\s*)?\\d+\\)\\s*$", "").trim();
    }

    @NonNull public java.util.List<Channel> listChannelCatalog() {
        ChatStore.init(ctx);
        java.util.List<Channel> out = new java.util.ArrayList<>();
        if (conn == null) return applyPanelCatalogCache(filterCatalogRooms(withLocalChannels(out)));
        try {
            org.jivesoftware.smackx.muc.MultiUserChatManager mgr =
                    org.jivesoftware.smackx.muc.MultiUserChatManager.getInstanceFor(conn);
            org.jxmpp.jid.DomainBareJid service =
                    org.jxmpp.jid.impl.JidCreate.domainBareFrom("conference." + domain);
            // PERF: getRoomsHostedBy() is fast (one disco#items query).
            // DO NOT call getRoomInfo() per room here — that causes N+1
            // network round-trips (one per room) and makes the catalog
            // painfully slow when there are many public rooms.
            // Room details (description, subscriber count) are fetched
            // lazily when the user opens the channel settings or taps a card.
            for (org.jivesoftware.smackx.muc.HostedRoom r : mgr.getRoomsHostedBy(service).values()) {
                try {
                    if (r == null || r.getJid() == null) continue;
                    // ejabberd includes owners' private rooms in disco#items as
                    // "<title> (private, N)": never expose them in the public catalog.
                    String rawCatalogName = r.getName() == null ? "" : r.getName();
                    if (rawCatalogName.toLowerCase(java.util.Locale.ROOT).contains("(private")) continue;
                    String catalogJid = r.getJid().toString();
                    if (ChatStore.isBridgePeer(catalogJid)) continue;
                    // Private (invite-only) or unpublished rooms must never appear
                    // in the public catalog, even if the conference service lists
                    // them with a "(private, N)" marker that slipped past the
                    // name filter above.
                    try {
                        if (ctx != null && (!com.haligali.messenger.util.ChannelSettings.published(ctx, catalogJid)
                                || com.haligali.messenger.util.ChannelSettings.inviteOnly(ctx, catalogJid))) continue;
                    } catch (RuntimeException ignored) {}
                    Channel ch = new Channel();
                    ch.jid = catalogJid;
                    String nm = r.getName();
                    if (nm == null || nm.trim().isEmpty()) {
                        String local = ch.jid;
                        int at = local.indexOf('@');
                        if (at > 0) local = local.substring(0, at);
                        nm = local;
                    }
                    ch.name = cleanRoomDisplayName(nm);
                    // Prefer the title stored on this device: the conference service may
                    // report a different/default name and "rename" channels on its own.
                    try {
                        for (com.haligali.messenger.model.Conversation cc : ChatStore.conversations()) {
                            if (cc != null && cc.peer != null && cc.peer.equalsIgnoreCase(ch.jid)
                                    && cc.title != null && !cc.title.trim().isEmpty()) {
                                ch.name = cleanRoomDisplayName(cc.title);
                                break;
                            }
                        }
                    } catch (Throwable ignored) {}
                    // Skip per-room getRoomInfo() — causes N+1 round-trips.
                    // subscriberCount and description will be populated when user opens the room.
                    if (ch.description == null || ch.description.isEmpty()) {
                        String d = com.haligali.messenger.util.ChannelSettings.description(ctx, ch.jid);
                        if (d != null && !d.isEmpty()) ch.description = d;
                    }
                    // Local tag mirror (panel tags are merged by the catalog
                    // screen; this keeps own rooms searchable offline).
                    try {
                        java.util.List<String> lt = com.haligali.messenger.util.ChannelSettings.tags(ctx, ch.jid);
                        if (!lt.isEmpty()) ch.tags = lt;
                    } catch (Throwable ignored) {}
                    try { if (isRoomMember(ch.jid)) ch.subscribed = true; } catch (Throwable ignored) {}
                    out.add(ch);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "catalog list failed: " + t);
        }
        return applyPanelCatalogCache(filterCatalogRooms(withLocalChannels(out)));
    }

    /**
     * The catalog shows real channels/groups only. A channel's comments live in
     * a sibling public room {@code <channel>_comments} (see
     * {@link ChannelSettings#isDiscussionJid}); without this filter such a room
     * is returned by disco#items and appears in the catalog as a separate
     * channel/group, with its comments showing up as posts of that room.
     */
    @NonNull
    static java.util.List<Channel> filterCatalogRooms(@NonNull java.util.List<Channel> rooms) {
        java.util.List<Channel> out = new java.util.ArrayList<>(rooms.size());
        for (Channel ch : rooms) {
            if (ch == null || ch.jid == null) continue;
            if (com.haligali.messenger.util.ChannelSettings.isDiscussionJid(ch.jid)) continue;
            out.add(ch);
        }
        return out;
    }

    /** Overlay cached panel tags/subscriber counts on every catalog row. */
    private java.util.List<Channel> applyPanelCatalogCache(java.util.List<Channel> list) {
        if (ctx == null || list == null) return list;
        for (Channel ch : list) {
            if (ch == null || ch.jid == null) continue;
            try {
                java.util.List<String> pt = com.haligali.messenger.util.ChannelSettings.panelTags(ctx, ch.jid);
                if (!pt.isEmpty()) ch.tags = new java.util.ArrayList<>(pt);
                int subs = com.haligali.messenger.util.ChannelSettings.panelSubscribers(ctx, ch.jid);
                if (subs >= 0) ch.subscriberCount = subs;
            } catch (Throwable t) {}
        }
        return list;
    }

    /**
     * The server lists only public, listed rooms. A channel the user already
     * has must still show up in the catalog when the room is private or hidden,
     * or when the conference service does not answer at all, so the channels
     * stored on this device are merged into the server list.
     */
    private java.util.List<Channel> withLocalChannels(java.util.List<Channel> remote) {
        java.util.List<Channel> out = new java.util.ArrayList<>(remote);
        // Сервер доступен — не вписываем в каталог локальные "призраки",
        // которых больше нет в списке комнат конференции (удалены с сервера).
        boolean serverReachable = conn != null;
        try {
            for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                if (c == null || c.peer == null) continue;
                if (ChatStore.isBridgePeer(c.peer)) continue;
                if (!ChatStore.isChannel(c.peer)
                        && !c.peer.toLowerCase().contains("conference")) continue;
                // Уже в серверном списке — не дублируем.
                boolean known = false;
                for (Channel ch : out) {
                    if (ch != null && ch.jid != null && ch.jid.equalsIgnoreCase(c.peer)) {
                        known = true;
                        break;
                    }
                }
                if (known) continue;
                // Private/unpublished rooms are never part of the public catalog.
                try {
                    if (ctx != null && (!com.haligali.messenger.util.ChannelSettings.published(ctx, c.peer)
                            || com.haligali.messenger.util.ChannelSettings.inviteOnly(ctx, c.peer))) continue;
                } catch (RuntimeException ignored) {}
                // Сервер отвечает, а комнаты нет в его списке — значит она
                // удалена с сервера, не добавляем в каталог.
                if (serverReachable) continue;
                // Never force CHANNEL here: private/hidden groups are absent
                // from the server list and were re-poisoned on every catalog
                // open. Kind comes from detectRoomType/invite data only.
                Channel ch = new Channel();
                ch.jid = c.peer;
                String title = c.title == null ? "" : c.title.trim();
                if (title.isEmpty()) title = displayName(c.peer);
                ch.name = title;
                try { ch.subscribed = isRoomMember(c.peer); } catch (Throwable ignored) { ch.subscribed = false; }
                String d = com.haligali.messenger.util.ChannelSettings.description(ctx, ch.jid);
                if (d != null && !d.trim().isEmpty()) ch.description = d.trim();
                try {
                    java.util.List<String> lt = com.haligali.messenger.util.ChannelSettings.tags(ctx, ch.jid);
                    if (!lt.isEmpty()) ch.tags = lt;
                } catch (Throwable ignored) {}
                out.add(ch);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "catalog local merge failed: " + t);
        }
        return out;
    }

    public boolean sendChannelMessage(@NonNull String roomJid, @NonNull String text) {
        return sendChannelMessage(roomJid, text, false);
    }

    public boolean sendChannelMessage(@NonNull String roomJid, @NonNull String text, boolean silent) {
        return sendChannelMessage(roomJid, text, silent, null);
    }

    public boolean sendChannelMessage(@NonNull String roomJid, @NonNull String text, boolean silent, @NonNull String[] errorOut) {
        return sendChannelMessage(roomJid, text, silent, errorOut, null, null);
    }

    /**
     * MUC send shared by channels and group chats (both are XEP-0045 rooms;
     * the only difference is moderation). {@code replyToId}/{@code replyPreview}
     * add the same XEP-0461 + hg-reply extensions the direct path uses, so a
     * quote reply inside a group is not silently dropped.
     */
    public boolean sendChannelMessage(@Nullable String roomJid, @Nullable String text, boolean silent, @Nullable String[] errorOut,
                                      @Nullable String replyToId, @NonNull String replyPreview) {
        if (roomJid == null || text == null) { if (errorOut != null && errorOut.length > 0) errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_empty_data); return false; }
        ChatStore.init(ctx);
        // Optimistic local echo for rooms too: joining a room or the OMEMO
        // probe can take seconds, and the post must be visible right away.
        String stanzaId = java.util.UUID.randomUUID().toString();
        long optimisticExpiresAt = messageExpiry(roomJid, System.currentTimeMillis());
        com.haligali.messenger.model.Msg optimistic =
                new com.haligali.messenger.model.Msg(roomJid, true, text, false);
        optimistic.id = stanzaId;
        optimistic.timestamp = System.currentTimeMillis();
        // Same queued clock as a direct chat: the post must not look sent
        // while there is no connection.
        optimistic.status = com.haligali.messenger.model.Msg.STATUS_QUEUED;
        optimistic.silent = silent;
        if (replyToId != null && !replyToId.isEmpty()) {
            optimistic.replyToId = replyToId;
            optimistic.replyPreview = replyPreview;
        }
        if (com.haligali.messenger.util.ChannelSettings.signatureEnabled(ctx, roomJid))
            optimistic.author = username;
        optimistic.expiresAt = optimisticExpiresAt;
        boolean addedOptimistic = ChatStore.addMessage(optimistic);
        if (addedOptimistic) emitMessage(optimistic);
        connectionManager.ensureConnectedQuietly();
        if (conn == null || !hasActiveNetwork()) {
            // Keep the bubble queued (clock) instead of deleting it: the text
            // stays visible and resendPendingNow() posts it after reconnect.
            lastSendQueued.set(Boolean.TRUE);
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "no connection, room post queued id=" + stanzaId + " room=" + roomJid);
            if (errorOut != null && errorOut.length > 0) errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_no_connection);
            return false;
        }
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) {
                ChatStore.deleteMessageLocal(roomJid, stanzaId);
                if (errorOut != null && errorOut.length > 0) errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_room_unavailable);
                return false;
            }
            if (!muc.isJoined()) joinChannel(roomJid);
            if (!muc.isJoined()) {
                // Stale MultiUserChat from a previous connection: drop and retry once.
                mucManager.forgetRoom(roomJid);
                muc = mucFor(roomJid);
                if (muc != null && !muc.isJoined()) joinChannel(roomJid);
            }
            if (muc == null || !muc.isJoined()) {
                ChatStore.deleteMessageLocal(roomJid, stanzaId);
                if (errorOut != null && errorOut.length > 0) {
                    String why = lastMucJoinError == null ? "" : lastMucJoinError.trim();
                    errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_join_channel_failed) + (why.isEmpty() ? "" : ": " + why);
                }
                return false;
            }
            boolean groupRoom = !ChatStore.isChannel(roomJid);
            boolean encrypted = com.haligali.messenger.util.ChannelSettings.encrypted(ctx, roomJid);
            if (encrypted) {
                // Per-channel OMEMO: encrypt the post for every room occupant.
                // When the channel has encryption enabled, a post must never go
                // out as plain text: if OMEMO is unavailable the message is not
                // sent at all and the caller is told why (see channel settings).
                // Try the actual send even when the disco probe is negative: the
                // probe can be stale after reconnect/config changes while OMEMO
                // still works. sendOmemoToMuc is fail-safe and returns false.
                boolean omemoOk = com.haligali.messenger.util.OmemoSupport.get()
                        .mucSupportsOmemo(muc);
                if (!omemoOk) {
                    com.haligali.messenger.util.DiagLog.w("MUC",
                            "OMEMO probe negative for " + roomJid
                                    + (groupRoom ? ", group send will fail closed" : ", trying send anyway"));
                }
                // Group: never send OMEMO into a room that is not configured
                // for it. Other clients cannot decrypt such a post, while the
                // sender still stores it locally and sees it as delivered.
                try {
                    long expiresAt = messageExpiry(roomJid, System.currentTimeMillis());
                    if ((omemoOk || !groupRoom) && com.haligali.messenger.util.OmemoSupport.get()
                            .sendOmemoToMuc(conn, muc, text, stanzaId, expiresAt)) {
                        optimistic.encrypted = true;
                        optimistic.status = 0;
                        optimistic.expiresAt = expiresAt;
                        ChatStore.updateMessageStatus(roomJid, stanzaId, 0);
                        scheduleAutoDelete(roomJid, stanzaId, expiresAt);
                        return true;
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MUC",
                            "OMEMO MUC send threw " + roomJid + ": " + t);
                }
                // Fail closed: when the room has encryption enabled, a post
                // must never silently go out as plaintext just because OMEMO
                // is unavailable (missing bundles, strangers without OMEMO,
                // non-anonymous room, etc.). Drop the optimistic bubble and
                // tell the user instead.
                com.haligali.messenger.util.DiagLog.w("MUC",
                        "OMEMO unavailable for room " + roomJid + ", not sending plaintext");
                ChatStore.deleteMessageLocal(roomJid, stanzaId);
                if (errorOut != null && errorOut.length > 0) {
                    errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_group_enc_unavailable);
                }
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_group_enc_unavailable));
                return false;
            }
            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            // Without a body the server drops the post: the article never reached
            // the channel and only looked sent on this device.
            mb.setBody(text);
            long expiresAt = messageExpiry(roomJid, System.currentTimeMillis());
            if (expiresAt > 0L) {
                try { mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                        "expire", EXPIRE_NS).addAttribute("at", String.valueOf(expiresAt)).build()); }
                catch (Throwable t) {
                    // A post without its expiry notice never disappears on the
                    // peer, so the failure is worth naming.
                    com.haligali.messenger.util.DiagLog.w("SEND", "expiry not attached: " + t);
                }
            }
            if (silent) {
                try { mb.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("silent", "urn:haligali:channel:0")); } catch (Throwable ignored) {}
            }
            addCommentsBlock(mb, roomJid);
            addReplyBlock(mb, replyToId, roomJid, replyPreview);
            muc.sendMessage(mb);
            // Sent, not delivered: inside a room a green double tick means
            // another member read the post (see the displayed marker below).
            optimistic.status = 0;
            optimistic.expiresAt = expiresAt;
            ChatStore.updateMessageStatus(roomJid, stanzaId, 0);
            scheduleAutoDelete(roomJid, stanzaId, expiresAt);
            return true;
        } catch (Throwable t) {
            ChatStore.deleteMessageLocal(roomJid, stanzaId);
            com.haligali.messenger.util.DiagLog.w("MUC", "send failed " + roomJid + ": " + t);
            if (errorOut != null && errorOut.length > 0) {
                String msg = t == null ? "" : String.valueOf(t.getMessage());
                if (msg == null || msg.trim().isEmpty()) msg = String.valueOf(t);
                errorOut[0] = msg;
            }
            return false;
        }
    }

    /** Invite a friend to a channel and grant membership (needed for members-only rooms). */
    public boolean inviteToChannel(@NonNull String roomJid, @NonNull String inviteeBareJid) {
        return inviteToChannel(roomJid, inviteeBareJid, null);
    }

    /** Like {@link #inviteToChannel(String, String)}, but writes the failure reason into
     *  {@code errorOut[0]} so the UI can show it instead of a bare "failed" toast. */
    public boolean inviteToChannel(@Nullable String roomJid, @NonNull String inviteeBareJid, @Nullable String[] errorOut) {
        if (conn == null || roomJid == null) {
            if (errorOut != null && errorOut.length > 0) errorOut[0] = "no connection";
            return false;
        }
        String invitee = bare(inviteeBareJid);
        if (invitee.isEmpty()) {
            if (errorOut != null && errorOut.length > 0) errorOut[0] = "empty address";
            return false;
        }
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) {
                if (errorOut != null && errorOut.length > 0) errorOut[0] = "room unavailable";
                return false;
            }
            if (!muc.isJoined()) joinChannel(roomJid);
            if (!com.haligali.messenger.util.Permissions.canInvite(channelRole(roomJid))) {
                if (errorOut != null && errorOut.length > 0) errorOut[0] = com.haligali.messenger.util.Str.get(R.string.xmpp_no_rights);
                return false;
            }
            org.jxmpp.jid.EntityBareJid jid =
                    org.jxmpp.jid.impl.JidCreate.entityBareFrom(invitee);
            // Grant membership only for invite-only (members-only) rooms. For
            // public rooms membership must be established by accepting the
            // invitation — granting it at invite time would mark the invitee a
            // member before they accept, letting them write without joining.
            boolean inviteOnly = ctx != null
                    && ChannelSettings.inviteOnly(ctx, roomJid);
            if (inviteOnly) {
                muc.grantMembership(jid.asBareJid());
            }
            // Carry the room kind in the invite reason so the other device
            // does not have to guess channel vs group from occupant roles.
            String kind = ChatStore.typeOf(roomJid) == com.haligali.messenger.model.ChatType.GROUP
                    ? "hggroup" : "hgchannel";
            muc.invite(jid, kind);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "invite failed " + invitee + ": " + t);
            if (errorOut != null && errorOut.length > 0) errorOut[0] = String.valueOf(t);
            return false;
        }
    }

    private static final java.util.concurrent.ScheduledExecutorService AUTO_DELETE_EXEC =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor();

    private static final String EXPIRE_NS = "urn:haligali:expire:0";

    static long expiryOf(org.jivesoftware.smack.packet.Message message) {
        if (message == null) return 0L;
        try {
            org.jivesoftware.smack.packet.XmlElement e = message.getExtensionElement("expire", EXPIRE_NS);
            if (e instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                String at = ((org.jivesoftware.smack.packet.StandardExtensionElement) e).getAttributeValue("at");
                long value = Long.parseLong(at == null ? "0" : at);
                return value > 0L ? value : 0L;
            }
        } catch (Throwable ignored) {}
        return 0L;
    }

    private static void addExpiry(org.jivesoftware.smack.packet.Message message, long expiresAt) {
        if (message == null || expiresAt <= 0L) return;
        try {
            message.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                            "expire", EXPIRE_NS)
                    .addAttribute("at", String.valueOf(expiresAt))
                    .build());
        } catch (Throwable ignored) {}
    }

    void scheduleAutoDelete(String roomJid, String msgId, long expiresAt) {
        if (expiresAt <= 0L || msgId == null) return;
        long delay = expiresAt - System.currentTimeMillis();
        if (delay < 0) delay = 0;
        AUTO_DELETE_EXEC.schedule(() -> {
            try { deleteMessageForAll(roomJid, msgId); } catch (Throwable ignored) {}
        }, delay, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    long messageExpiry(String peer, long timestamp) {
        int seconds = com.haligali.messenger.util.ChannelSettings.autoDeleteSeconds(ctx, peer);
        return seconds > 0 ? timestamp + seconds * 1000L : 0L;
    }

    /** Re-arm local expiration jobs after process restart. */
    public void restoreAutoDeleteTimers() {
        try {
            for (com.haligali.messenger.model.Msg m : ChatStore.expiringMessages()) {
                scheduleAutoDelete(m.peer, m.id, m.expiresAt);
            }
        } catch (Throwable t) {
            // Expiring messages stay on disk forever without these timers:
            // the user's "disappearing" chat quietly stops disappearing.
            com.haligali.messenger.util.DiagLog.w("EXPIRE",
                    "auto-delete timers not restored: " + t);
        }
    }

    /** Bare JIDs of channel members (owner/admin list may be unavailable to subscribers). */
    /** Expected permission denial (e.g. a member asking for the admin lists). */
    private static boolean isForbiddenError(Throwable t) {
        if (t == null) return false;
        String s = String.valueOf(t);
        if (s.contains("forbidden") || s.contains("Требуются права")) return true;
        Throwable c = t.getCause();
        return c != null && c != t && isForbiddenError(c);
    }

    /** Owners of a room (affiliation), bare JIDs. */
    @NonNull public java.util.List<String> channelOwners(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null || roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            for (org.jivesoftware.smackx.muc.Affiliate a : muc.getOwners()) {
                try {
                    org.jxmpp.jid.Jid j = a.getJid();
                    if (j != null) out.add(j.asBareJid().toString());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            if (!isForbiddenError(t)) {
                com.haligali.messenger.util.DiagLog.w("MUC", "owners failed " + roomJid + ": " + t);
            }
        }
        return out;
    }

    /** Bare JIDs of currently present room occupants (real JID when the room is not anonymous). */
    @NonNull public java.util.List<String> roomOccupantBareJids(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null || roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            for (org.jxmpp.jid.EntityFullJid full : muc.getOccupants()) {
                try {
                    org.jivesoftware.smackx.muc.Occupant occ = muc.getOccupant(full);
                    String bare = null;
                    if (occ != null && occ.getJid() != null) {
                        String js = occ.getJid().toString();
                        if (!js.startsWith(roomJid)) bare = occ.getJid().asBareJid().toString();
                    }
                    // Never synthesise nick@domain: an anonymous/stale occupant
                    // would show up as a real participant forever.
                    if (bare != null && !out.contains(bare)) out.add(bare);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "occupants failed " + roomJid + ": " + t);
        }
        return out;
    }

    @NonNull public java.util.List<String> channelMembers(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null || roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            for (org.jivesoftware.smackx.muc.Affiliate a : muc.getMembers()) {
                try {
                    org.jxmpp.jid.Jid j = a.getJid();
                    if (j != null) out.add(j.asBareJid().toString());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            if (!isForbiddenError(t)) {
                com.haligali.messenger.util.DiagLog.w("MUC", "members failed " + roomJid + ": " + t);
            }
        }
        return out;
    }

    /**
     * Public room metadata for the pre-join preview (XEP-0045 disco#info):
     * name, description and occupant count straight from the server, without
     * joining. Every field is best-effort: private rooms may refuse disco to
     * non-members, in which case callers keep their local fallbacks.
     * Blocking call — use from a background thread.
     */
    public static class RoomPreview {
        public String name = "";
        public String description = "";
        public int occupants = -1;
    }

    @NonNull public RoomPreview roomPreview(@Nullable String roomJid) {
        RoomPreview out = new RoomPreview();
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated() || roomJid == null || roomJid.trim().isEmpty()) return out;
        try {
            org.jivesoftware.smackx.disco.ServiceDiscoveryManager sdm =
                    org.jivesoftware.smackx.disco.ServiceDiscoveryManager.getInstanceFor(c);
            org.jivesoftware.smackx.disco.packet.DiscoverInfo info =
                    sdm.discoverInfo(org.jxmpp.jid.impl.JidCreate.entityBareFrom(roomJid.trim()));
            if (info == null) return out;
            // Identity name (category=conference) is the room's canonical title.
            try {
                for (org.jivesoftware.smackx.disco.packet.DiscoverInfo.Identity id : info.getIdentities()) {
                    if (id != null && id.getName() != null && !id.getName().trim().isEmpty()) {
                        out.name = id.getName().trim();
                        break;
                    }
                }
            } catch (Throwable ignored) {}
            // muc#roominfo_* form fields (ejabberd fills name/description/occupants).
            try {
                java.util.List<org.jivesoftware.smackx.xdata.packet.DataForm> forms =
                        info.getExtensions(org.jivesoftware.smackx.xdata.packet.DataForm.class);
                if (!forms.isEmpty()) {
                    org.jivesoftware.smackx.xdata.packet.DataForm form = forms.get(0);
                    String n = formFieldValue(form, "muc#roominfo_name");
                    if (n != null && !n.trim().isEmpty()) out.name = n.trim();
                    String d = formFieldValue(form, "muc#roominfo_description");
                    if (d != null && !d.trim().isEmpty()) out.description = d.trim();
                    String o = formFieldValue(form, "muc#roominfo_occupants");
                    if (o != null) {
                        try { out.occupants = Integer.parseInt(o.trim()); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "room preview disco failed " + roomJid + ": " + t);
        }
        return out;
    }

    private static String formFieldValue(org.jivesoftware.smackx.xdata.packet.DataForm form, String fieldName) {
        try {
            org.jivesoftware.smackx.xdata.FormField field = form.getField(fieldName);
            if (field == null) return null;
            java.util.List<String> values = field.getValuesAsString();
            if (values == null || values.isEmpty()) return null;
            return values.get(0);
        } catch (Throwable ignored) { return null; }
    }

    /** Join a channel the user was invited to and put it into the chat list. */
    public boolean acceptChannelInvite(@NonNull String roomJid) {
        return acceptChannelInvite(roomJid, null);
    }

    /** Like {@link #acceptChannelInvite(String)}, with an explicit room kind when the caller knows it. */
    public boolean acceptChannelInvite(@Nullable String roomJid, @NonNull com.haligali.messenger.model.ChatType kindHint) {
        if (roomJid == null || roomJid.trim().isEmpty()) return false;
        ChatStore.init(ctx);
        String room = roomJid.trim();
        if (ctx != null) com.haligali.messenger.util.DeletedChatsStore.forget(ctx, room);
        joinChannel(room);
        boolean joined = false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(room);
            joined = muc != null && muc.isJoined();
        } catch (Throwable ignored) {}
        if (!joined) return false;
        com.haligali.messenger.util.DeletedChatsStore.forget(ctx, room);
        com.haligali.messenger.model.ChatType kind = kindHint;
        if (kind != com.haligali.messenger.model.ChatType.CHANNEL
                && kind != com.haligali.messenger.model.ChatType.GROUP) {
            String invitedKind = ctx == null ? ""
                    : com.haligali.messenger.util.ChannelInviteStore.kind(ctx, room);
            if ("group".equals(invitedKind)) kind = com.haligali.messenger.model.ChatType.GROUP;
            else if ("channel".equals(invitedKind)) kind = com.haligali.messenger.model.ChatType.CHANNEL;
        }
        if (kind != com.haligali.messenger.model.ChatType.CHANNEL
                && kind != com.haligali.messenger.model.ChatType.GROUP) {
            kind = detectRoomType(room);
        }
        ChatStore.ensureThread(room, XmppManager.displayName(room), kind);
        ChatStore.setType(room, kind);
        markRoomMember(room);
        com.haligali.messenger.util.ChannelInviteStore.remove(ctx, room);
        com.haligali.messenger.util.ChannelInviteStore.clearDeclined(ctx, room);
        emitSocialChanged();
        return true;
    }

    /** Forget an invitation without joining the channel. The user explicitly
     *  declined: mark the room as declined and leave it if we are joined, so
     *  the declined room cannot be accessed or written to anymore. */
    public void declineChannelInvite(@Nullable String roomJid) {
        if (roomJid == null) return;
        String room = roomJid.trim();
        // Leave the room if we are currently an occupant (declined = no access).
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(room);
            if (muc != null && muc.isJoined()) {
                try {
                    muc.leave();
                } catch (Throwable t) {
                    // A failed leave keeps us occupying a room the user declined.
                    com.haligali.messenger.util.DiagLog.w("MUC",
                            "leave on decline failed room=" + room + ": " + t);
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "decline cleanup failed room=" + room + ": " + t);
        }
        com.haligali.messenger.util.ChannelInviteStore.remove(ctx, room);
        com.haligali.messenger.util.ChannelInviteStore.addDeclined(ctx, room);
        // Drop any local membership flag for a declined room.
        try { com.haligali.messenger.util.ChannelSettings.setMember(ctx, room, false); } catch (Throwable ignored) {}
        emitSocialChanged();
    }

    // --- Server invite links -------------------------------------------------
    // Blocking IQ round-trips against the session manager; call off the UI
    // thread only. Tokens are secrets: they are never written to logs (the
    // room, the operation and the outcome are).

    private static final String INVITE_NS = "urn:haligali:invites:0";

    /** One server-side invite as the list operation reports it (hash only). */
    public static final class ServerInvite {
        public final String hash;
        public final String creator;
        public final long created;
        public final long expires;
        public final int maxUses;
        public final int uses;
        public final boolean revoked;
        public final boolean requestNeeded;

        ServerInvite(String hash, String creator, long created, long expires,
                     int maxUses, int uses, boolean revoked, boolean requestNeeded) {
            this.hash = hash;
            this.creator = creator;
            this.created = created;
            this.expires = expires;
            this.maxUses = maxUses;
            this.uses = uses;
            this.revoked = revoked;
            this.requestNeeded = requestNeeded;
        }
    }

    /** One pending join request behind a request-needed link. */
    public static final class PendingInvite {
        public final String user;
        public final long at;
        public final String hash;

        PendingInvite(String user, long at, String hash) {
            this.user = user;
            this.at = at;
            this.hash = hash;
        }
    }

    /** Create a server invite link for a room the caller owns/administers.
     *  Returns the plaintext token exactly once, or "" on failure. */
    @NonNull public String createServerInvite(@NonNull String roomJid, int days, int maxUses, boolean requestNeeded) {
        String xml = sendInviteIq("create", new String[][]{
                {"room", bare(roomJid)},
                {"days", String.valueOf(days)},
                {"maxuses", String.valueOf(maxUses)},
                {"requestneeded", requestNeeded ? "1" : "0"}});
        String token = inviteAttr(xml, "token");
        DiagLog.i("INVITE", "create room=" + roomJid + " ok=" + !token.isEmpty());
        return token;
    }

    /** Redeem a link for the signed-in account: "approved", "pending", or ""
     *  when the link is unknown/dead. A direct approval also grants room
     *  membership server-side, which is what admits the caller. */
    @NonNull public String redeemServerInvite(@NonNull String roomJid, @Nullable String token) {
        if (token == null || token.trim().isEmpty()) return "";
        String xml = sendInviteIq("redeem", new String[][]{
                {"room", bare(roomJid)},
                {"token", token.trim()}});
        String status = inviteAttr(xml, "status");
        DiagLog.i("INVITE", "redeem room=" + roomJid + " status=" + status);
        return status;
    }

    /** Revoke a server invite link by its plaintext token. */
    public boolean revokeServerInvite(@Nullable String token) {
        if (token == null || token.trim().isEmpty()) return false;
        String xml = sendInviteIq("revoke", new String[][]{{"token", token.trim()}});
        boolean ok = xml != null && xml.contains("<revoked");
        DiagLog.i("INVITE", "revoke ok=" + ok);
        return ok;
    }

    /** Server-side invite metadata for a room (token hashes only). Empty on failure. */
    @NonNull public java.util.List<ServerInvite> listServerInvites(@NonNull String roomJid) {
        java.util.List<ServerInvite> out = new java.util.ArrayList<>();
        String xml = sendInviteIq("list", new String[][]{{"room", bare(roomJid)}});
        if (xml == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<invite\\b([^>]*)>").matcher(xml);
        while (m.find()) {
            String a = m.group(1);
            out.add(new ServerInvite(
                    inviteAttr(a, "hash"), inviteAttr(a, "creator"),
                    inviteLong(a, "created"), inviteLong(a, "expires"),
                    (int) inviteLong(a, "maxuses"), (int) inviteLong(a, "uses"),
                    inviteBool(a, "revoked"), inviteBool(a, "requestneeded")));
        }
        DiagLog.i("INVITE", "list room=" + roomJid + " count=" + out.size());
        return out;
    }

    /** Pending join requests for a room (admins only). Empty on failure. */
    @NonNull public java.util.List<PendingInvite> listPendingInvites(@NonNull String roomJid) {
        java.util.List<PendingInvite> out = new java.util.ArrayList<>();
        String xml = sendInviteIq("pending", new String[][]{{"room", bare(roomJid)}});
        if (xml == null) return out;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<request\\b([^>]*)>").matcher(xml);
        while (m.find()) {
            String a = m.group(1);
            out.add(new PendingInvite(inviteAttr(a, "user"), inviteLong(a, "at"), inviteAttr(a, "hash")));
        }
        DiagLog.i("INVITE", "pending room=" + roomJid + " count=" + out.size());
        return out;
    }

    /** Approve a pending join request; also grants room membership. */
    public boolean approveServerInvite(@NonNull String roomJid, @NonNull String userBare) {
        String xml = sendInviteIq("approve", new String[][]{
                {"room", bare(roomJid)}, {"user", bare(userBare)}});
        boolean ok = xml != null && xml.contains("<approved");
        DiagLog.i("INVITE", "approve room=" + roomJid + " ok=" + ok);
        return ok;
    }

    /** Reject a pending join request and refund its link use. */
    public boolean rejectServerInvite(@NonNull String roomJid, @NonNull String userBare) {
        String xml = sendInviteIq("reject", new String[][]{
                {"room", bare(roomJid)}, {"user", bare(userBare)}});
        boolean ok = xml != null && xml.contains("<rejected");
        DiagLog.i("INVITE", "reject room=" + roomJid + " ok=" + ok);
        return ok;
    }

    /** Minimal IQ result holder so Smack 4.5 doesn't drop unknown invite child elements. */
    private static final class InviteResultIQ extends org.jivesoftware.smack.packet.IQ {
        final String op;
        final java.util.Map<String, String> attrs;
        final java.util.List<InviteResultChild> children;
        InviteResultIQ(String op, java.util.Map<String, String> attrs, java.util.List<InviteResultChild> children) {
            super(op, INVITE_NS);
            this.op = op;
            this.attrs = attrs;
            this.children = children;
        }
        @Override
        protected org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder getIQChildElementBuilder(
                org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder xml) {
            for (java.util.Map.Entry<String, String> e : attrs.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) xml.attribute(e.getKey(), e.getValue());
            }
            if (children == null || children.isEmpty()) {
                xml.setEmptyElement();
                return xml;
            }
            xml.rightAngleBracket();
            for (InviteResultChild c : children) {
                xml.halfOpenElement(c.name);
                for (java.util.Map.Entry<String, String> e : c.attrs.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) xml.attribute(e.getKey(), e.getValue());
                }
                xml.closeEmptyElement();
            }
            return xml;
        }
    }

    private static final class InviteResultChild {
        final String name;
        final java.util.Map<String, String> attrs;
        InviteResultChild(String name, java.util.Map<String, String> attrs) {
            this.name = name;
            this.attrs = attrs;
        }
    }

    /** Parses invite IQ result children by capturing their attributes. */
    private static final class InviteResultIQProvider extends org.jivesoftware.smack.provider.IqProvider<InviteResultIQ> {
        @Override
        public InviteResultIQ parse(org.jivesoftware.smack.xml.XmlPullParser parser, int initialDepth,
                                    org.jivesoftware.smack.packet.IqData iqData,
                                    org.jivesoftware.smack.packet.XmlEnvironment xmlEnvironment,
                                    org.jxmpp.JxmppContext jxmppContext)
                throws org.jivesoftware.smack.xml.XmlPullParserException, java.io.IOException,
                org.jivesoftware.smack.parsing.SmackParsingException, java.text.ParseException {
            String name = parser.getName().toString();
            java.util.Map<String, String> attrs = new java.util.LinkedHashMap<>();
            int n = parser.getAttributeCount();
            for (int i = 0; i < n; i++) {
                String k = parser.getAttributeName(i).toString();
                String v = parser.getAttributeValue(i);
                if (k != null) attrs.put(k, v == null ? "" : v);
            }
            java.util.List<InviteResultChild> children = new java.util.ArrayList<>();
            // Consume to end of this element, capturing direct child attrs.
            while (true) {
                org.jivesoftware.smack.xml.XmlPullParser.Event ev = parser.next();
                if (ev == org.jivesoftware.smack.xml.XmlPullParser.Event.END_ELEMENT
                        && parser.getDepth() == initialDepth) break;
                if (ev == org.jivesoftware.smack.xml.XmlPullParser.Event.START_ELEMENT
                        && parser.getDepth() == initialDepth + 1) {
                    String cn = parser.getName().toString();
                    java.util.Map<String, String> ca = new java.util.LinkedHashMap<>();
                    int cnN = parser.getAttributeCount();
                    for (int i = 0; i < cnN; i++) {
                        String k = parser.getAttributeName(i).toString();
                        String v = parser.getAttributeValue(i);
                        if (k != null) ca.put(k, v == null ? "" : v);
                    }
                    children.add(new InviteResultChild(cn, ca));
                }
            }
            return new InviteResultIQ(name, attrs, children);
        }
    }

    private static final java.util.concurrent.atomic.AtomicBoolean INVITE_PROVIDER_READY =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void ensureInviteIqProvider() {
        if (INVITE_PROVIDER_READY.get()) return;
        synchronized (INVITE_PROVIDER_READY) {
            if (INVITE_PROVIDER_READY.get()) return;
            try {
                InviteResultIQProvider p = new InviteResultIQProvider();
                for (String op : new String[]{"created", "redeemed", "revoked", "invites", "pending", "approved", "rejected"}) {
                    org.jivesoftware.smack.provider.ProviderManager.addIQProvider(op, INVITE_NS, p);
                }
            } catch (Throwable t) {
                DiagLog.w("INVITE", "provider register failed: " + t);
            }
            INVITE_PROVIDER_READY.set(true);
        }
    }

    /** One invite IQ round-trip; returns the result stanza XML or null. */
    private String sendInviteIq(final String op, final String[][] attrs) {
        ensureInviteIqProvider();
        if (conn == null || op == null) return null;
        connectionManager.ensureConnectedQuietly();
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return null;
        try {
            org.jivesoftware.smack.packet.IQ iq =
                    new org.jivesoftware.smack.packet.IQ(op, INVITE_NS) {
                        @Override
                        protected org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder
                        getIQChildElementBuilder(
                                org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder xml) {
                            // The builder already holds the half-open child
                            // element (<op xmlns=...>) from the IQ(op, ns)
                            // constructor — attributes belong on it directly.
                            // Writing a second nested element here made the
                            // server see an attribute-less <create/> and deny
                            // every invite operation.
                            for (String[] a : attrs) xml.attribute(a[0], a[1]);
                            // Smack expects the subclass to close the opening
                            // tag; without it the stanza was emitted as
                            // <create ...</create> and the server rejected it.
                            xml.rightAngleBracket();
                            return xml;
                        }
                    };
            iq.setType(org.jivesoftware.smack.packet.IQ.Type.get);
            // No 'to': the session manager hosts the invite handler; that is
            // the flow verified against the live server with a raw client.
            org.jivesoftware.smack.StanzaCollector collector = c.createStanzaCollectorAndSend(iq);
            org.jivesoftware.smack.packet.IQ resp;
            try {
                resp = collector.nextResultOrThrow(15000L);
            } finally {
                collector.cancel();
            }
            if (resp == null || resp.getType() != org.jivesoftware.smack.packet.IQ.Type.result) {
                return null;
            }
            String xmlResp = resp.toXML().toString();
            DiagLog.i("INVITE", "iq " + op + " result len=" + xmlResp.length());
            return xmlResp;
        } catch (Throwable t) {
            DiagLog.w("INVITE", "iq " + op + " failed: " + describe(t));
            return null;
        }
    }

    private static String inviteAttr(String xml, String name) {
        if (xml == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:^|\\s)" + java.util.regex.Pattern.quote(name)
                        + "\\s*=\\s*(?:'([^']*)'|\"([^\"]*)\")").matcher(xml);
        if (!m.find()) return "";
        String v = m.group(1) != null ? m.group(1) : m.group(2);
        return v == null ? "" : v;
    }

    private static long inviteLong(String xml, String name) {
        try {
            return Long.parseLong(inviteAttr(xml, name));
        } catch (NumberFormatException ignored) {
            // The field is absent or not a number: 0 is the documented
            // "no value" for every caller.
            return 0L;
        }
    }

    private static boolean inviteBool(String xml, String name) {
        String v = inviteAttr(xml, name);
        return "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    /**
     * Role of the signed-in account in a channel: OWNER, ADMIN, SUBSCRIBER or
     * an empty string when it cannot be determined (not joined / no answer).
     */
    @NonNull public String channelRole(@Nullable String roomJid) {
        if (roomJid == null) return "";
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return "";
            return com.haligali.messenger.util.ChannelRoles
                    .resolve(muc, ownBareJid()).name();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "role failed " + roomJid + ": " + t);
            return "";
        }
    }

    /**
     * True when this account may publish in the channel. Fail-closed for
     * channels (and for groups with "admins only" posting): only a positively
     * resolved OWNER/ADMIN may post, an unknown role may not — subscribers
     * never even see the composer. Open groups (posting not restricted)
     * stay open to every member.
     */
    public boolean canPublishInChannel(@Nullable String roomJid) {
        if (roomJid == null) return false;
        // Removed or banned users can never post.
        if (isBannedFromChannel(roomJid)) return false;
        // Telethon-imported Telegram rooms are open groups for their members:
        // never gate them behind channel OWNER/ADMIN roles. The XMPP room
        // server and the Telegram bridge still enforce real write rights.
        if (ChatStore.isBridgePeer(roomJid)) return true;
        String role = channelRole(roomJid);
        boolean manager = "OWNER".equals(role) || "ADMIN".equals(role);
        boolean isChannel;
        try {
            isChannel = ChatStore.typeOf(roomJid)
                    == com.haligali.messenger.model.ChatType.CHANNEL;
        } catch (Throwable t) {
            isChannel = true;
        }
        if (isChannel) {
            // Channel: only owner/admin affiliations may publish.
            return manager;
        }
        // Fail closed on the server-side moderation flag too: a channel whose
        // stored type is stale or wrong (GROUP) must still be read-only for
        // subscribers. This closes the hole where a subscriber got canPost=true.
        if (!manager) {
            Boolean moderated = roomModeratedFlag(roomJid);
            if (moderated != null && moderated.booleanValue()) return false;
        }
        // Group: invited and joined members may write. Admins-only groups keep
        // posting for managers. A removed/banned member is already rejected.
        if (!isRoomMember(roomJid)) return false;
        boolean adminsOnly = false;
        try {
            adminsOnly = ctx != null && ChannelSettings.adminsOnly(ctx, roomJid);
        } catch (Throwable ignored) {}
        if (adminsOnly) return manager;
        try {
            org.jivesoftware.smackx.muc.Occupant me = ownOccupant(roomJid);
            if (me != null) {
                // A muted visitor cannot speak even in an open group.
                return me.getRole() != org.jivesoftware.smackx.muc.MUCRole.visitor || manager;
            }
        } catch (Throwable ignored) {}
        // Known member not joined yet: allow, the send path joins the room.
        return true;
    }

    /** True when this account is banned (outcast) in the room. */
    public boolean isBannedFromChannel(@Nullable String roomJid) {
        if (roomJid == null) return false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            return com.haligali.messenger.util.ChannelRoles.isOutcast(muc, ownBareJid());
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("CHANNEL", "ban check failed " + roomJid + ": " + t);
            return false;
        }
    }

    /** Public switching for channels: members-only (private) or open (public). */
    public boolean setChannelPrivate(@Nullable String roomJid, boolean isPrivate) {
        if (roomJid == null) return false;
        if (!"OWNER".equals(channelRole(roomJid))) return false;
        ChatStore.init(ctx);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            // Send only the two privacy answers. A fresh form built from scratch
            // resets other room fields the server still requires, and the server
            // then rejects the change, so the switch fell back to private.
            org.jivesoftware.smackx.xdata.form.FillableForm form =
                    muc.getConfigurationForm().getFillableForm();
            // Moderation is the channel / admins-only signal: keep it for
            // channels (and restricted groups), never force it onto an open
            // group — that silently turned groups into read-only channels.
            boolean moderated = ChatStore.typeOf(roomJid)
                    == com.haligali.messenger.model.ChatType.CHANNEL
                    || com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, roomJid);
            formAnswer(form, "muc#roomconfig_moderatedroom", Boolean.valueOf(moderated));
            // Public visibility also depends on the local publish toggle:
            // making a channel public again must not re-list it when the
            // owner had unpublished it.
            boolean published = ctx == null
                    || com.haligali.messenger.util.ChannelSettings.published(ctx, roomJid);
            formAnswer(form, "muc#roomconfig_membersonly", Boolean.valueOf(isPrivate));
            formAnswer(form, "muc#roomconfig_publicroom", Boolean.valueOf(!isPrivate && published));
            if (!isPrivate) {
                // An old password on the room also keeps it out of the public list.
                formAnswer(form, "muc#roomconfig_passwordprotectedroom", Boolean.FALSE);
            }
            muc.sendConfigurationForm(form);
            com.haligali.messenger.util.ChannelSettings.setInviteOnly(ctx, roomJid, isPrivate);
            com.haligali.messenger.util.DiagLog.i("MUC",
                    "channel " + roomJid + (isPrivate ? " is now private" : " is now public"));
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "privacy change failed " + roomJid + ": " + t);
            return false;
        }
    }

    /** Owners and admins of a channel, owner first; empty when not permitted. */
    @NonNull public java.util.List<String> channelAdmins(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            addAffiliates(out, muc.getOwners());
            addAffiliates(out, muc.getAdmins());
        } catch (Throwable t) {
            if (!isForbiddenError(t)) {
                com.haligali.messenger.util.DiagLog.w("MUC", "admins failed " + roomJid + ": " + t);
            }
        }
        return out;
    }

    private void addAffiliates(java.util.List<String> out,
                               java.util.List<org.jivesoftware.smackx.muc.Affiliate> list) {
        if (list == null) return;
        for (org.jivesoftware.smackx.muc.Affiliate a : list) {
            try {
                org.jxmpp.jid.Jid j = a.getJid();
                if (j == null) continue;
                String bare = j.asBareJid().toString();
                boolean dup = false;
                for (String s : out) if (s.equalsIgnoreCase(bare)) { dup = true; break; }
                if (!dup) out.add(bare);
            } catch (Throwable ignored) {}
        }
    }

    /** Grant or revoke the admin affiliation of a channel member (owner only). */
    public boolean setChannelAdmin(@Nullable String roomJid, @Nullable String jid, boolean admin) {
        if (roomJid == null || jid == null) return false;
        try {
            if (!"OWNER".equals(channelRole(roomJid))) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            org.jxmpp.jid.EntityBareJid bare = org.jxmpp.jid.impl.JidCreate
                    .entityBareFrom(normalizeJid(jid));
            if (admin) muc.grantAdmin(bare);
            else muc.revokeAdmin(bare);
            com.haligali.messenger.util.DiagLog.i("MUC",
                    (admin ? "granted admin to " : "revoked admin from ") + bare);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "admin change failed " + jid + ": " + t);
            return false;
        }
    }

    /** Publish/unpublish a room in the catalog (owner/admins). Maps to the
     *  server-side muc#roomconfig_publicroom flag, so other clients stop
     *  seeing the room in the catalog when it is unpublished. */
    public boolean setRoomPublished(@Nullable String roomJid, boolean published) {
        if (roomJid == null) return false;
        if (!"OWNER".equals(channelRole(roomJid))) return false;
        ChatStore.init(ctx);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            org.jivesoftware.smackx.xdata.form.FillableForm form =
                    muc.getConfigurationForm().getFillableForm();
            formAnswer(form, "muc#roomconfig_publicroom", Boolean.valueOf(published));
            muc.sendConfigurationForm(form);
            com.haligali.messenger.util.ChannelSettings.setPublished(ctx, roomJid, published);
            com.haligali.messenger.util.DiagLog.i("MUC",
                    "room " + roomJid + (published ? " published in catalog" : " unpublished from catalog"));
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "publish toggle failed " + roomJid + ": " + t);
            return false;
        }
    }

    /** "Admins only post" mode for group chats: toggles room moderation. */
    public boolean setAdminsOnly(@Nullable String roomJid, boolean onlyAdmins) {
        if (roomJid == null) return false;
        if (!"OWNER".equals(channelRole(roomJid))) return false;
        LAST_ADMINS_ONLY_CHANGE.put(roomJid, System.currentTimeMillis());
        ChatStore.init(ctx);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            org.jivesoftware.smackx.xdata.form.FillableForm form =
                    muc.getConfigurationForm().getFillableForm();
            formAnswer(form, "muc#roomconfig_moderatedroom", Boolean.valueOf(onlyAdmins));
            muc.sendConfigurationForm(form);
            com.haligali.messenger.util.ChannelSettings.setAdminsOnly(ctx, roomJid, onlyAdmins);
            com.haligali.messenger.util.DiagLog.i("MUC",
                    "room " + roomJid + (onlyAdmins ? " admins-only on" : " admins-only off"));
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "admins-only toggle failed " + roomJid + ": " + t);
            return false;
        }
    }

    /** Create (as owner) or join the unmoderated discussion room for a channel. */
    public synchronized boolean ensureDiscussionRoom(@NonNull String channelJid) {
        return ensureDiscussionRoom(channelJid, true);
    }

    /** Join the channel's discussion room if it already exists; never create it. */
    public synchronized boolean discoverDiscussionRoom(@NonNull String channelJid) {
        return ensureDiscussionRoom(channelJid, false);
    }

    private synchronized boolean ensureDiscussionRoom(String channelJid, boolean createIfMissing) {
        if (conn == null || channelJid == null) return false;
        ChatStore.init(ctx);
        String discussionJid = com.haligali.messenger.util.ChannelSettings.discussionJid(channelJid);
        if (discussionJid.isEmpty()) return false;
        String title;
        try {
            title = ctx != null
                    ? ctx.getString(R.string.channel_comments_room_title, displayName(channelJid))
                    : displayName(channelJid);
        } catch (Throwable ignored) {
            title = displayName(channelJid);
        }
        connectionManager.ensureConnectedQuietly();
        org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(discussionJid);
        if (muc == null) return false;
        if (!createIfMissing
                && com.haligali.messenger.util.ChannelSettings.commentsExplicitlyDisabled(ctx, channelJid)) {
            return false; // never override an explicit OFF while probing
        }
        try {
            if (muc.isJoined() || joinChannel(discussionJid)) {
                // Repair legacy discussion rooms that were created members-only:
                // make sure late joiners can read/write comments.
                try {
                    org.jivesoftware.smackx.xdata.form.FillableForm cfg =
                            muc.getConfigurationForm().getFillableForm();
                    if (cfg != null) {
                        formAnswer(cfg, "muc#roomconfig_publicroom", Boolean.TRUE);
                        formAnswer(cfg, "muc#roomconfig_membersonly", Boolean.FALSE);
                        muc.sendConfigurationForm(cfg);
                    }
                } catch (Throwable ignored) {}
                ChatStore.ensureThread(discussionJid, title, com.haligali.messenger.model.ChatType.GROUP);
                if (ctx != null) {
                    long stateTs = com.haligali.messenger.util.ChannelSettings.commentsChangedAt(ctx, channelJid);
                    long discoveryTs = Math.max(System.currentTimeMillis(), stateTs + 1L);
                    com.haligali.messenger.util.ChannelSettings.setCommentsEnabled(
                            ctx, channelJid, true, discoveryTs);
                }
                syncArchiveForChat(discussionJid);
                return true;
            }
            if (!createIfMissing) return false;
            ChatStore.ensureThread(discussionJid, title, com.haligali.messenger.model.ChatType.GROUP);
            try {
                String resource = (username == null || username.trim().isEmpty()) ? "user" : username;
                muc.create(org.jxmpp.jid.parts.Resourcepart.from(resource));
                org.jivesoftware.smackx.xdata.form.FillableForm form =
                        muc.getConfigurationForm().getFillableForm();
                formAnswer(form, "muc#roomconfig_moderatedroom", Boolean.FALSE);
                // Comments are open to everyone who can reach the channel, so the
                // discussion room must not gate on membership (otherwise late
                // joiners can never read or write comments).
                formAnswer(form, "muc#roomconfig_publicroom", Boolean.TRUE);
                formAnswer(form, "muc#roomconfig_membersonly", Boolean.FALSE);
                formAnswer(form, "muc#roomconfig_roomname", title);
                muc.sendConfigurationForm(form);
                // Add all channel members to the discussion room so they can join.
                // We need to grant membership (not just invite) because a member
                // with no affiliation in a members-only room can still be granted
                // membership and join. This also works for groups where members
                // have "member" affiliation.
                String ownJid = ownBareJid();
                java.util.List<String> channelMembers = new java.util.ArrayList<>();
                try {
                    org.jivesoftware.smackx.muc.MultiUserChat channelMuc = mucFor(channelJid);
                    if (channelMuc != null && channelMuc.isJoined()) {
                        for (org.jxmpp.jid.EntityFullJid full : channelMuc.getOccupants()) {
                            try {
                                org.jivesoftware.smackx.muc.Occupant occ = channelMuc.getOccupant(full);
                                if (occ != null) {
                                    org.jxmpp.jid.Jid realJid = occ.getJid();
                                    if (realJid != null) {
                                        String memberJid = realJid.asBareJid().toString();
                                        if (memberJid != null && !memberJid.isEmpty() && !memberJid.equalsIgnoreCase(ownJid)) {
                                            channelMembers.add(memberJid);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {}
                // Grant membership to all members so they can join the discussion room.
                for (String memberJid : channelMembers) {
                    try {
                        org.jxmpp.jid.EntityBareJid bare = org.jxmpp.jid.impl.JidCreate.entityBareFrom(memberJid);
                        muc.grantMembership(bare);
                        com.haligali.messenger.util.DiagLog.i("COMMENT",
                                "granted membership to discussion room member=" + memberJid);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("COMMENT",
                                "grant membership failed member=" + memberJid + ": " + t);
                    }
                }
            } catch (Throwable t) {
                // The room may exist but be private/unlisted, making disco#info
                // unavailable; after create conflict, try joining the known JID.
                com.haligali.messenger.util.DiagLog.w("COMMENT", "discussion create/config failed " + discussionJid + ": " + t);
                try {
                    if (joinChannel(discussionJid)) {
                        ChatStore.ensureThread(discussionJid, title, com.haligali.messenger.model.ChatType.GROUP);
                        syncArchiveForChat(discussionJid);
                        return true;
                    }
                } catch (Throwable ignored) {}
                throw t;
            }
            mucManager.trackRoom(discussionJid, muc);
            ChatStore.ensureThread(discussionJid, title, com.haligali.messenger.model.ChatType.GROUP);
            return muc.isJoined();
        } catch (Throwable t) {
            lastMucJoinError = String.valueOf(t);
            com.haligali.messenger.util.DiagLog.w("COMMENT", "ensure discussion failed channel=" + channelJid + ": " + t);
            try { return joinChannel(discussionJid); } catch (Throwable ignored) { return false; }
        }
    }

    /** Owner/admin toggle: create the discussion room when enabling, broadcast the setting. */
    public boolean setChannelCommentsEnabled(@Nullable String roomJid, boolean enabled) {
        if (roomJid == null || conn == null) return false;
        ChatStore.init(ctx);
        connectionManager.ensureConnectedQuietly();
        if (enabled && !ensureDiscussionRoom(roomJid, true)) return false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            if (!muc.isJoined()) return false;
            String stanzaId = java.util.UUID.randomUUID().toString();
            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            mb.setBody(COMMENTCFG_PREFIX + "comments=" + (enabled ? "1" : "0")
                    + ";discussion=" + com.haligali.messenger.util.ChannelSettings.discussionJid(roomJid));
            muc.sendMessage(mb);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "comments config broadcast failed " + roomJid + ": " + t);
            return false;
        }
        if (ctx != null) {
            com.haligali.messenger.util.ChannelSettings.setCommentsEnabledFromConfig(ctx, roomJid, enabled,
                    System.currentTimeMillis());
            try { ChatStore.setType(roomJid, ChatStore.typeOf(roomJid)); } catch (Throwable ignored) {}
        }
        com.haligali.messenger.util.DiagLog.i("COMMENT", "comments " + (enabled ? "enabled" : "disabled") + " room=" + roomJid);
        return true;
    }

    /** Send one comment under a channel post into the discussion room. */
    public boolean sendChannelComment(@NonNull String channelJid, @NonNull String postId, @NonNull String postPreview, @NonNull String text) {
        return sendChannelComment(channelJid, postId, postPreview, text, null, null);
    }

    /** Comment under a post, optionally quoting another comment (quoteId/quotePreview). */
    public boolean sendChannelComment(@Nullable String channelJid, @Nullable String postId, @NonNull String postPreview, @Nullable String text,
                                      @Nullable String quoteId, @NonNull String quotePreview) {
        String effReplyId = (quoteId != null && !quoteId.isEmpty()) ? quoteId : postId;
        String effPreview = effReplyId.equals(postId) ? postPreview : quotePreview;
        if (channelJid == null || postId == null || postId.isEmpty() || text == null || text.trim().isEmpty()) return false;
        ChatStore.init(ctx);
        if (ctx != null && !com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, channelJid)) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "comment blocked (disabled) channel=" + channelJid);
            return false;
        }
        if (!ensureDiscussionRoom(channelJid, true)) return false;
        String discussionJid = com.haligali.messenger.util.ChannelSettings.discussionJid(channelJid);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(discussionJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(discussionJid);
            if (!muc.isJoined()) return false;
            String stanzaId = java.util.UUID.randomUUID().toString();
            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            mb.setBody(text);
            addReplyBlock(mb, effReplyId, effReplyId.equals(postId) ? channelJid : discussionJid, effPreview == null ? "" : effPreview);
            try {
                mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder("comment", CHANNEL_NS)
                        .addAttribute("post", postId)
                        .addAttribute("channel", channelJid)
                        .build());
            } catch (Throwable ignored) {}
            muc.sendMessage(mb);
            com.haligali.messenger.model.Msg m = new com.haligali.messenger.model.Msg(discussionJid, true, text, false);
            m.id = stanzaId;
            m.timestamp = System.currentTimeMillis();
            m.status = 1;
            m.replyToId = postId;
            m.replyPreview = postPreview;
            m.quoteToId = effReplyId.equals(postId) ? null : effReplyId;
            m.quotePreview = effReplyId.equals(postId) ? null : effPreview;
            ChatStore.addMessage(m);
            emitMessage(m);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "send comment failed channel=" + channelJid + " post=" + postId + ": " + t);
            return false;
        }
    }

    /** Send a media comment (photo/voice/video/audio/file) under a channel post. */
    public boolean sendChannelCommentMedia(@NonNull String channelJid, @NonNull String postId, @NonNull String postPreview,
                                           @NonNull android.net.Uri source, @NonNull String kind, @NonNull String caption,
                                           long durationMs, @NonNull String waveform) {
        return sendChannelCommentMedia(channelJid, postId, postPreview, source, kind, caption,
                durationMs, waveform, null, null);
    }

    /** Media comment under a post, optionally quoting another comment. */
    public boolean sendChannelCommentMedia(@Nullable String channelJid, @Nullable String postId, @NonNull String postPreview,
                                           @Nullable android.net.Uri source, @Nullable String kind, @Nullable String caption,
                                           long durationMs, @NonNull String waveform,
                                           @Nullable String quoteId, @NonNull String quotePreview) {
        String effReplyId = (quoteId != null && !quoteId.isEmpty()) ? quoteId : postId;
        String effPreview = effReplyId.equals(postId) ? postPreview : quotePreview;
        if (channelJid == null || postId == null || postId.isEmpty() || source == null || kind == null) return false;
        ChatStore.init(ctx);
        if (ctx != null && !com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, channelJid)) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "media comment blocked (disabled) channel=" + channelJid);
            return false;
        }
        if (!ensureDiscussionRoom(channelJid, true)) return false;
        String discussionJid = com.haligali.messenger.util.ChannelSettings.discussionJid(channelJid);
        String stanzaId = java.util.UUID.randomUUID().toString();
        com.haligali.messenger.model.Msg m = new com.haligali.messenger.model.Msg(
                discussionJid, true, caption == null ? "" : caption, true);
        m.id = stanzaId;
        m.timestamp = System.currentTimeMillis();
        m.status = 1;
        m.mediaKind = kind;
        m.mime = com.haligali.messenger.util.MediaStore.guessMime(ctx, source, null);
        String guessedName = com.haligali.messenger.util.MediaStore.guessName(ctx, source, kind);
        // Sticker files keep their hgstk_ name so receivers render them as
        // stickers (MediaStore.isSticker keys off the file name).
        String srcName = source.getLastPathSegment();
        m.fileName = (srcName != null && srcName.startsWith("hgstk_")) ? srcName : guessedName;
        m.durationMs = durationMs;
        if ("video".equals(kind)) {
            int[] dims = probeVideoDims(source);
            m.mediaWidth = dims[0]; m.mediaHeight = dims[1];
        }
        m.waveform = waveform;
        m.mediaLocalPath = localFilePath(source);
        if ("image".equals(kind)) m.imageUri = source.toString();
        if (m.text == null || m.text.isEmpty()) m.text = com.haligali.messenger.util.MediaStore.displayLabel(m);
        m.replyToId = postId;
        m.replyPreview = postPreview;
        m.quoteToId = effReplyId.equals(postId) ? null : effReplyId;
        m.quotePreview = effReplyId.equals(postId) ? null : effPreview;
        ChatStore.addMessage(m);
        ChatStore.updateUploadProgress(m.id, 0, true);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(discussionJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(discussionJid);
            if (!muc.isJoined()) return false;
            com.haligali.messenger.util.MediaStore.UploadResult up = uploadEncryptedMedia(source,
                    pct -> ChatStore.updateUploadProgress(stanzaId, pct, true));
            m.mediaUrl = up.url;
            m.mediaKey = up.keyB64;
            ChatStore.updateUploadProgress(m.id, 100, false);
            String body = com.haligali.messenger.util.MediaStore.buildMediaBody(
                    kind, up, m.mime, m.fileName, durationMs, waveform,
                    caption == null ? "" : caption, false, null, null, m.mediaWidth, m.mediaHeight);
            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            mb.setBody(body);
            addReplyBlock(mb, effReplyId, effReplyId.equals(postId) ? channelJid : discussionJid, effPreview == null ? "" : effPreview);
            try {
                mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder("comment", CHANNEL_NS)
                        .addAttribute("post", postId)
                        .addAttribute("channel", channelJid)
                        .build());
            } catch (Throwable ignored) {}
            muc.sendMessage(mb);
            ChatStore.updateMediaLocal(m.id, m.mediaLocalPath, m.imageUri);
            emitMessage(m);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "media comment failed channel=" + channelJid + " post=" + postId + ": " + t);
            try {
                ChatStore.updateUploadProgress(m.id, -1, false);
                ChatStore.updateMessageStatus(discussionJid, m.id, -1);
            } catch (Throwable ignored) {}
            return false;
        }
    }

    /** Send several photos as one album comment under a channel post. */
    public boolean sendChannelCommentAlbum(@NonNull String channelJid, @NonNull String postId, @NonNull String postPreview,
                                           @NonNull java.util.List<android.net.Uri> sources, @NonNull String caption) {
        return sendChannelCommentAlbum(channelJid, postId, postPreview, sources, caption, null, null);
    }

    /** Album comment under a post, optionally quoting another comment. */
    public boolean sendChannelCommentAlbum(@Nullable String channelJid, @Nullable String postId, @NonNull String postPreview,
                                           @Nullable java.util.List<android.net.Uri> sources, @Nullable String caption,
                                           @Nullable String quoteId, @NonNull String quotePreview) {
        String effReplyId = (quoteId != null && !quoteId.isEmpty()) ? quoteId : postId;
        String effPreview = effReplyId.equals(postId) ? postPreview : quotePreview;
        if (channelJid == null || postId == null || postId.isEmpty() || sources == null) return false;
        java.util.ArrayList<android.net.Uri> picked = new java.util.ArrayList<>();
        for (android.net.Uri u : sources) {
            if (u == null) continue;
            picked.add(u);
            if (picked.size() >= com.haligali.messenger.util.MediaStore.MAX_ALBUM_PHOTOS) break;
        }
        if (picked.isEmpty()) return false;
        ChatStore.init(ctx);
        if (ctx != null && !com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, channelJid)) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "album comment blocked (disabled) channel=" + channelJid);
            return false;
        }
        if (!ensureDiscussionRoom(channelJid, true)) return false;
        String discussionJid = com.haligali.messenger.util.ChannelSettings.discussionJid(channelJid);
        String stanzaId = java.util.UUID.randomUUID().toString();
        com.haligali.messenger.model.Msg m = new com.haligali.messenger.model.Msg(
                discussionJid, true, caption == null ? "" : caption, true);
        m.id = stanzaId;
        m.timestamp = System.currentTimeMillis();
        m.status = 1;
        m.mediaKind = com.haligali.messenger.util.MediaStore.KIND_IMAGE;
        m.mime = com.haligali.messenger.util.MediaStore.guessMime(ctx, picked.get(0), null);
        m.fileName = com.haligali.messenger.util.MediaStore.guessName(ctx, picked.get(0),
                com.haligali.messenger.util.MediaStore.KIND_IMAGE);
        m.mediaLocalPath = localFilePath(picked.get(0));
        m.imageUri = picked.get(0).toString();
        java.util.ArrayList<String> localUrls = new java.util.ArrayList<>();
        java.util.ArrayList<String> localLocals = new java.util.ArrayList<>();
        for (android.net.Uri u : picked) {
            localUrls.add(u.toString());
            localLocals.add(localFilePath(u));
        }
        m.albumMediaUrls = localUrls;
        m.albumMediaKeys = new java.util.ArrayList<>();
        m.albumMediaLocals = localLocals;
        if (m.text == null || m.text.isEmpty()) m.text = com.haligali.messenger.util.MediaStore.displayLabel(m);
        m.replyToId = postId;
        m.replyPreview = postPreview;
        m.quoteToId = effReplyId.equals(postId) ? null : effReplyId;
        m.quotePreview = effReplyId.equals(postId) ? null : effPreview;
        ChatStore.addMessage(m);
        ChatStore.updateUploadProgress(m.id, 0, true);
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(discussionJid);
            if (muc == null) throw new IllegalStateException("discussion room unavailable");
            if (!muc.isJoined()) joinChannel(discussionJid);
            if (!muc.isJoined()) throw new IllegalStateException("discussion room not joined");
            java.util.ArrayList<com.haligali.messenger.util.MediaStore.UploadResult> ups = new java.util.ArrayList<>();
            java.util.ArrayList<String> mimes = new java.util.ArrayList<>();
            java.util.ArrayList<String> names = new java.util.ArrayList<>();
            java.util.ArrayList<String> remoteUrls = new java.util.ArrayList<>();
            java.util.ArrayList<String> remoteKeys = new java.util.ArrayList<>();
            int total = picked.size();
            int idx = 0;
            for (android.net.Uri src : picked) {
                final int curIdx = idx;
                android.net.Uri sendUri = src;
                try {
                    android.net.Uri compressed = com.haligali.messenger.util.MediaStore.compressImage(ctx, src, 1600, 82);
                    if (compressed != null) sendUri = compressed;
                } catch (Exception ignored) {}
                com.haligali.messenger.util.MediaStore.UploadResult up =
                        com.haligali.messenger.util.MediaStore.uploadEncrypted(ctx, sendUri,
                                pct -> ChatStore.updateUploadProgress(stanzaId,
                                        (curIdx * 100 + pct) / Math.max(1, total), true));
                ups.add(up);
                mimes.add(com.haligali.messenger.util.MediaStore.guessMime(ctx, sendUri, null));
                names.add(com.haligali.messenger.util.MediaStore.guessName(ctx, sendUri,
                        com.haligali.messenger.util.MediaStore.KIND_IMAGE));
                remoteUrls.add(up.url);
                remoteKeys.add(up.keyB64);
                idx++;
            }
            m.mediaUrl = remoteUrls.get(0);
            m.mediaKey = remoteKeys.get(0);
            m.mime = mimes.get(0);
            m.albumMediaUrls = remoteUrls;
            m.albumMediaKeys = remoteKeys;
            m.albumMediaLocals = localLocals;
            ChatStore.updateAlbumMedia(m.id, remoteUrls, remoteKeys, localLocals);
            ChatStore.updateUploadProgress(m.id, 100, false);
            String body = com.haligali.messenger.util.MediaStore.buildAlbumBody(
                    ups, mimes, names, caption == null ? "" : caption, false, null, null);
            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            mb.setBody(body);
            addReplyBlock(mb, effReplyId, effReplyId.equals(postId) ? channelJid : discussionJid, effPreview == null ? "" : effPreview);
            try {
                mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder("comment", CHANNEL_NS)
                        .addAttribute("post", postId)
                        .addAttribute("channel", channelJid)
                        .build());
            } catch (Exception ignored) {}
            muc.sendMessage(mb);
            emitMessage(m);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("COMMENT", "album comment failed channel=" + channelJid + " post=" + postId + ": " + t);
            try {
                ChatStore.updateUploadProgress(m.id, -1, false);
                ChatStore.updateMessageStatus(discussionJid, m.id, -1);
            } catch (Exception ignored) {}
            return false;
        }
    }

    /** Kick a user-archive MAM sync (used after joining a discussion room). */
    /** Rewind the MAM cursor and re-fetch the archive tail (self-heal for an
     *  opened chat that renders empty while the server archive has history). */
    public void resyncArchiveFromScratch() {
        try {
            // Pure policy defines reset values; prefs writes stay here (side effects explicit).
            com.haligali.messenger.util.MamCursorPolicy.ResyncState rs =
                    com.haligali.messenger.util.MamCursorPolicy.resyncFromScratchState();
            android.content.SharedPreferences.Editor e = prefs.edit().putLong("mam_since", rs.getSinceMs());
            if (rs.getClearGap()) e.remove("mam_gap_until").remove("mam_gap_since");
            e.apply();
            mamGapChain = rs.getGapChain();
            AbstractXMPPConnection c = conn;
            if (c != null) syncMam(c);
        } catch (Throwable ignored) {}
    }

    /**
     * Per-peer archive heal: fetch this peer's MAM history only (the global
     * tail sync pages through every chat, so an old bot thread like
     * BotFather's can fall outside the newest-1000 window and stay empty).
     */
    public void syncArchiveForPeer(@Nullable String peer) {
        if (peer == null || peer.isEmpty()) return;
        final String target = normalizeJid(peer);
        final long now = System.currentTimeMillis();
        synchronized (lastPeerMamSyncByPeer) {
            Long last = lastPeerMamSyncByPeer.get(target);
            if (last != null && now - last < 15000L) return;
            lastPeerMamSyncByPeer.put(target, now);
        }
        // Captured at scheduling time: if the account is reset while this sync
        // runs, its results must not be written into the next user's store.
        final long gen = ChatStore.currentGeneration();
        new Thread(() -> {
            synchronized (mamSyncLock) {
            try {
                // Chat may open while the connection is still coming up:
                // wait briefly for auth instead of giving up silently.
                for (int w = 0; w < 20; w++) {
                    if (ChatStore.currentGeneration() != gen) return;
                    if (conn != null && conn.isConnected() && conn.isAuthenticated()) break;
                    try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                }
                if (ChatStore.currentGeneration() != gen) return;
                if (conn == null || !conn.isAuthenticated()) return;
                org.jivesoftware.smackx.mam.MamManager mam =
                        org.jivesoftware.smackx.mam.MamManager.getInstanceFor(conn);
                if (!mam.isSupported()) return;
                org.jxmpp.jid.Jid peerJid = org.jxmpp.jid.impl.JidCreate.bareFrom(target);
                org.jivesoftware.smackx.mam.MamManager.MamQueryArgs args =
                        org.jivesoftware.smackx.mam.MamManager.MamQueryArgs.builder()
                                .limitResultsToJid(peerJid)
                                .setResultPageSizeTo(100)
                                .queryLastPage()
                                .build();
                long oldTimeout = conn.getReplyTimeout();
                org.jivesoftware.smackx.mam.MamManager.MamQuery q;
                try {
                    try { conn.setReplyTimeout(Math.max(oldTimeout, 20000L)); } catch (Throwable ignored) {}
                    q = mam.queryArchive(args);
                } catch (org.jivesoftware.smack.SmackException.NoResponseException first) {
                    try { Thread.sleep(700); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                    q = mam.queryArchive(args);
                } finally {
                    try { conn.setReplyTimeout(oldTimeout); } catch (Throwable ignored) {}
                }
                java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> ext =
                        new java.util.ArrayList<>(q.getMamResultExtensions());
                java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
                for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension e0 : ext) {
                    seenKeys.add(mamStanzaKey(e0));
                }
                int pages = 0;
                // Walk back until the oldest message this device already shows.
                // A page of re-sends is NOT proof that the hole above it is closed:
                // the resend storm filled MAM pages with copies of stored ids while
                // older genuine messages stayed unreachable. Only a page entirely
                // older than the local oldest message may stop the walk.
                long localOldest = com.haligali.messenger.data.ChatStore.oldestTimestamp(target);
                int knownRun = 0;
                while (!q.isComplete() && pages < 60 && ext.size() < 6000) {
                    boolean pageOk = false;
                    for (int attempt = 0; attempt < 3 && !pageOk; attempt++) {
                        try {
                            q.pagePrevious(100);
                            pageOk = true;
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("MAM", "peer page failed attempt="
                                    + (attempt + 1) + " peer=" + target + ": " + t);
                            try { Thread.sleep(400L * (attempt + 1)); }
                            catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                        }
                    }
                    if (!pageOk) break;
                    java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> page = q.getMamResultExtensions();
                    if (page == null || page.isEmpty()) break;
                    // Pages arrive newest-first and each page is internally
                    // chronological: PREPEND older pages so the merged list
                    // stays chronological. Appending them (previous bug)
                    // put older segments after newer ones, which broke the
                    // neighbour interpolation of unstamped entries and made
                    // history shuffle between syncs.
                    java.util.ArrayList<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> fresh =
                            new java.util.ArrayList<>();
                    long pageNewest = 0L;
                    boolean pageKnown = true;
                    for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : page) {
                        if (r == null) continue;
                        String key = mamStanzaKey(r);
                        if (seenKeys.add(key)) fresh.add(r);
                        long pts = tsOf(r);
                        if (pts > pageNewest) pageNewest = pts;
                        String storedId = null;
                        try {
                            if (r.getForwarded() != null) {
                                org.jivesoftware.smack.packet.Message fwd =
                                        (org.jivesoftware.smack.packet.Message) r.getForwarded().getForwardedStanza();
                                if (fwd != null) storedId = fwd.getStanzaId();
                            }
                        } catch (Throwable t) {
                            // Unknown id here makes the page look unseen: history
                            // re-syncs on every open. Say which entry broke.
                            com.haligali.messenger.util.DiagLog.w("MAM",
                                    "archive id unreadable for " + target + ": " + t);
                        }
                        if (storedId == null
                                || com.haligali.messenger.data.ChatStore.getMessage(target, storedId) == null) {
                            pageKnown = false;
                        }
                    }
                    knownRun = pageKnown ? knownRun + 1 : 0;
                    ext.addAll(0, fresh);
                    pages++;
                    // Two consecutive fully-stored pages mean the walk reached
                    // continuous local history. One page is not enough: a page of
                    // re-sent duplicates used to look "fully known" while a real
                    // hole sat right above it.
                    if (knownRun >= 2) break;
                    if (localOldest > 0L && pageNewest > 0L && pageNewest < localOldest - 120_000L) break;
                }
                if (ChatStore.currentGeneration() != gen) return;
                long nowMs = System.currentTimeMillis();
                long since = Math.min(prefs.getLong("mam_since", 0L), nowMs);
                long cutoff = since <= 0L ? nowMs - 5 * 60 * 1000L : since;
                insertArchiveBatch(target, ext, cutoff, gen);
                com.haligali.messenger.util.DiagLog.i("MAM", "peer sync peer=" + target + " fetched=" + ext.size());
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MAM", "peer sync failed peer=" + target + ": " + t);
            }
            }
        }, "mam-peer-sync").start();
    }

    /**
     * Insert one chronological page of MAM results. Shared by the user archive
     * (peer sync) and the room archive (MUC sync): both need the same
     * timestamp interpolation, sub-second slotting and batching.
     */
    /**
     * True when an archived entry must not reach the message processor.
     *
     * <p>Archive pages repeat what this device already has. The encryption
     * on/off control (sent on every chat open by older builds) is pure noise;
     * a message that is already stored, deleted or cleared can never produce a
     * new chat row. OMEMO and the legacy envelope both use a single-use key, so
     * decrypting such an entry again only spends CPU and reports a false "key
     * is broken" failure. Filtering here keeps those replays away from the
     * decrypt path entirely.</p>
     *
     * <p>Key announcements (HGKEY1) are deliberately kept: an archived one may
     * be the only copy of a peer key, which is what makes old history readable
     * after a reinstall.</p>
     *
     * <p>Fails open: any error keeps the message, because a missed entry is a
     * lost message and a kept entry only costs one attempt.</p>
     */
    private boolean isArchiveNoise(@Nullable org.jivesoftware.smack.packet.Message msg,
                                   @Nullable String sid, @NonNull String target, long ts) {
        if (msg == null) return true;
        String body = msg.getBody();
        if (body != null && body.startsWith(com.haligali.messenger.util.Crypto.ENC_PREFIX)) {
            String suffix = body.substring(com.haligali.messenger.util.Crypto.ENC_PREFIX.length()).trim();
            if ("on".equalsIgnoreCase(suffix) || "off".equalsIgnoreCase(suffix)) return true;
        }
        if (sid == null || sid.isEmpty()) return false;
        try {
            if (com.haligali.messenger.data.ChatStore.isDeletedId(sid)) return true;
            if (ctx != null && ts > 0L
                    && com.haligali.messenger.util.ClearedStore.isCleared(ctx, target, ts)) return true;
            com.haligali.messenger.model.Msg existing =
                    com.haligali.messenger.data.ChatStore.getMessage(target, sid);
            if (existing == null) return false;
            // A placeholder must still be retried: a later decrypt heals it.
            return existing.text == null
                    || !MessageProcessor.isHealableOmemoPlaceholder(existing.text);
        } catch (Throwable t) {
            return false;
        }
    }

    private void insertArchiveBatch(final String target,
                                    java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> ext,
                                    final long cutoff,
                                    final long expectedGen) {
        if (target == null || ext == null || ext.isEmpty()) return;
        if (ChatStore.currentGeneration() != expectedGen) return;
        final long nowMs = System.currentTimeMillis();
        java.util.ArrayList<org.jivesoftware.smack.packet.Message> mm = new java.util.ArrayList<>();
        java.util.ArrayList<String> ids = new java.util.ArrayList<>();
        java.util.ArrayList<Long> tss = new java.util.ArrayList<>();
        for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : ext) {
            if (r == null || r.getForwarded() == null) continue;
            org.jivesoftware.smack.packet.Message msg = null;
            try {
                msg = (org.jivesoftware.smack.packet.Message) r.getForwarded().getForwardedStanza();
            } catch (Throwable t) {
                // Dropping the entry loses an archived message with no trace.
                com.haligali.messenger.util.DiagLog.w("MAM",
                        "archived stanza unreadable in " + target + ": " + t);
            }
            if (msg == null) continue;
            long ts = tsOf(r);
            if (ts <= 0L) ts = tsOf(msg);
            if (ts > nowMs + 60_000L) ts = 0L;
            String sid = msg.getStanzaId();
            if (sid == null || sid.isEmpty()) {
                try { sid = r.getId(); } catch (Throwable ignored) {}
            }
            if (isArchiveNoise(msg, sid, target, ts)) continue;
            mm.add(msg); ids.add(sid); tss.add(ts);
        }
        if (mm.isEmpty()) return;
        boolean[] tsKnown = new boolean[tss.size()];
        for (int i = 0; i < tsKnown.length; i++) {
            Long t = tss.get(i);
            tsKnown[i] = t != null && t > 0L;
        }
        long newestKnown = com.haligali.messenger.data.ArchiveTimestamps.fillUnknown(tss, cutoff);
        Integer[] order = new Integer[mm.size()];
        for (int i = 0; i < order.length; i++) order[i] = i;
        java.util.Arrays.sort(order, (a, b) -> Long.compare(tss.get(a), tss.get(b)));
        // Give messages sharing one server second a sub-second offset
        // derived from their stable id. Page-relative +1ms offsets changed
        // the same message's timestamp on every sync and reshuffled history.
        for (int idx : order) {
            long t = tss.get(idx);
            if (t <= 0L || !tsKnown[idx] || t % 1000L != 0L) continue;
            String key = ids.get(idx);
            if (key == null || key.isEmpty()) {
                try {
                    key = mm.get(idx).getStanzaId();
                } catch (Throwable ignored) {
                    // No id means no stable sub-second offset; such entries just
                    // keep their whole-second stamp. Logging here would fire per
                    // message on every archive page.
                }
            }
            int off = key == null ? 0 : (key.hashCode() & 0x7fffffff) % 1000;
            tss.set(idx, t + off);
        }
        if (ChatStore.currentGeneration() != expectedGen) return;
        com.haligali.messenger.data.ChatStore.beginBatch();
        try {
            for (int idx : order) {
                // Account switched while this batch was being prepared.
                if (ChatStore.currentGeneration() != expectedGen) break;
                org.jivesoftware.smack.packet.Message msg = mm.get(idx);
                long ts = tss.get(idx);
                boolean archived = ts <= cutoff;
                try { handleIncoming(msg, ids.get(idx), ts, archived, tsKnown[idx], newestKnown > 0L, true); } catch (Throwable ignored) {}
            }
        } finally {
            com.haligali.messenger.data.ChatStore.endBatch();
        }
    }

    /**
     * Read the ROOM archive (XEP-0313 on the MUC service) for a conference
     * room. The user archive only ever holds our own stanzas for a room, so a
     * channel previewed without joining had no history at all: posts sent by
     * the channel owner live in the room's archive, addressed to the room JID,
     * and were never requested. Archived stanzas carry no <to> the shared
     * handler could use, so {@link #injectRoomRecipient} stamps our own bare
     * JID as the recipient before dispatching.
     */
    public void syncArchiveForRoom(@Nullable String roomJid) {
        if (roomJid == null || roomJid.isEmpty()) return;
        final String target = normalizeJid(roomJid);
        if (!isConferenceJid(target)) return;
        final long now = System.currentTimeMillis();
        synchronized (lastPeerMamSyncByPeer) {
            Long last = lastPeerMamSyncByPeer.get(target);
            if (last != null && now - last < 15000L) return;
            lastPeerMamSyncByPeer.put(target, now);
        }
        final long gen = ChatStore.currentGeneration();
        new Thread(() -> {
            synchronized (mamSyncLock) {
                try {
                    // MUC archive needs an authenticated session; wait briefly
                    // instead of failing silently right after app start.
                    for (int w = 0; w < 20; w++) {
                        if (ChatStore.currentGeneration() != gen) return;
                        if (conn != null && conn.isConnected() && conn.isAuthenticated()) break;
                        try { Thread.sleep(500); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    }
                    if (ChatStore.currentGeneration() != gen) return;
                    AbstractXMPPConnection c = conn;
                    if (c == null || !c.isAuthenticated()) return;
                    if (ctx != null && com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, target)) return;
                    // The wall and the chat list read the stored room kind: a
                    // room that was never opened has no thread yet, and without
                    // a CHANNEL/GROUP type its posts would land in a DIRECT
                    // conversation and never reach the wall.
                    try {
                        com.haligali.messenger.model.ChatType known = ChatStore.typeOf(target);
                        if (known != com.haligali.messenger.model.ChatType.CHANNEL
                                && known != com.haligali.messenger.model.ChatType.GROUP) {
                            ChatStore.setType(target, detectRoomType(target));
                        }
                    } catch (Throwable t) {
                        // A room typed as a direct chat never reaches the Wall,
                        // so the reason it stayed mis-typed matters.
                        com.haligali.messenger.util.DiagLog.w("MUC",
                                "room type fixup before archive sync failed room=" + target + ": " + t);
                    }
                    org.jxmpp.jid.Jid roomJidXmpp = org.jxmpp.jid.impl.JidCreate.entityBareFrom(target);
                    org.jivesoftware.smackx.mam.MamManager mam =
                            org.jivesoftware.smackx.mam.MamManager.getInstanceFor(c, roomJidXmpp);
                    boolean supported;
                    try { supported = mam.isSupported(); } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("MAM", "room archive unsupported room=" + target + ": " + t);
                        return;
                    }
                    if (!supported) {
                        com.haligali.messenger.util.DiagLog.i("MAM", "room archive not supported room=" + target);
                        return;
                    }
                    org.jivesoftware.smackx.mam.MamManager.MamQueryArgs args =
                            org.jivesoftware.smackx.mam.MamManager.MamQueryArgs.builder()
                                    .setResultPageSizeTo(100)
                                    .queryLastPage()
                                    .build();
                    long oldTimeout = c.getReplyTimeout();
                    org.jivesoftware.smackx.mam.MamManager.MamQuery q;
                    try {
                        try { c.setReplyTimeout(Math.max(oldTimeout, 20000L)); } catch (Throwable ignored) {}
                        q = mam.queryArchive(args);
                    } catch (org.jivesoftware.smack.SmackException.NoResponseException first) {
                        try { Thread.sleep(700); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        q = mam.queryArchive(args);
                    } finally {
                        try { c.setReplyTimeout(oldTimeout); } catch (Throwable ignored) {}
                    }
                    java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> ext =
                            new java.util.ArrayList<>(q.getMamResultExtensions());
                    java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
                    for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension e0 : ext) {
                        seenKeys.add(mamStanzaKey(e0));
                    }
                    int pages = 0;
                    int knownRun = 0;
                    while (!q.isComplete() && pages < 40 && ext.size() < 4000) {
                        java.util.List<org.jivesoftware.smack.packet.Message> page = null;
                        for (int attempt = 0; attempt < 3 && page == null; attempt++) {
                            try { page = q.pagePrevious(100); } catch (Throwable t) {
                                com.haligali.messenger.util.DiagLog.w("MAM", "room page failed attempt="
                                        + (attempt + 1) + " room=" + target + ": " + t);
                                try { Thread.sleep(400L * (attempt + 1)); }
                                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                            }
                        }
                        if (page == null || page.isEmpty()) break;
                        // Pages arrive newest-first, each internally chronological:
                        // prepend older pages so the merged list stays ordered.
                        java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> pageExt =
                                q.getMamResultExtensions();
                        java.util.ArrayList<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> fresh =
                                new java.util.ArrayList<>();
                        boolean pageKnown = true;
                        for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : pageExt) {
                            if (r == null) continue;
                            String key = mamStanzaKey(r);
                            if (key != null && seenKeys.add(key)) fresh.add(r);
                            // A page we already show entirely means the walk
                            // reached continuous local history: keep going would
                            // re-download the whole room on every open.
                            if (key == null || com.haligali.messenger.data.ChatStore.getMessage(target, key) == null) {
                                pageKnown = false;
                            }
                        }
                        knownRun = pageKnown ? knownRun + 1 : 0;
                        ext.addAll(0, fresh);
                        pages++;
                        if (knownRun >= 2) break;
                    }
                    if (ChatStore.currentGeneration() != gen) return;
                    long nowMs = System.currentTimeMillis();
                    long since = Math.min(prefs.getLong("mam_since", 0L), nowMs);
                    long cutoff = since <= 0L ? nowMs - 5 * 60 * 1000L : since;
                    injectRoomRecipient(ext, target);
                    insertArchiveBatch(target, ext, cutoff, gen);
                    com.haligali.messenger.util.DiagLog.i("MAM",
                            "room sync room=" + target + " fetched=" + ext.size() + " pages=" + (pages + 1));
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MAM", "room sync failed room=" + target + ": " + t);
                }
            }
        }, "mam-room-sync").start();
    }

    /** Nick that a replayed room stanza should carry, or null to keep its From. */
    @Nullable public static String roomReplayNick(@Nullable String roomBare, @Nullable String fromJid) {
        if (roomBare == null || roomBare.isEmpty() || fromJid == null || fromJid.isEmpty()) return null;
        String fromBare = bare(fromJid);
        // Already an occupant JID (room/nick): the archive kept the nick.
        if (fromBare.equalsIgnoreCase(roomBare)) return null;
        // A bare real JID tells us nothing about the occupant nick, but this app
        // always joins a room under the account localpart, so that is the nick.
        String nick = localpart(fromBare, "");
        if (nick.isEmpty() || nick.equalsIgnoreCase(roomBare)) return null;
        return nick;
    }

    /**
     * Rewrite replayed room-archive stanzas into the shape the shared handler
     * expects. Two things are missing on a MUC replay:
     *
     * <ul>
     *   <li>the recipient — the archived copy was addressed to the room, not to
     *       this client, so {@code to} is empty and the handler cannot tell
     *       "who received it";</li>
     *   <li>the occupant JID — some servers hand back the real full JID of the
     *       sender ({@code alice@host/res}) instead of
     *       {@code room/nick}.</li>
     * </ul>
     *
     * The recipient must be OUR bare JID, never the room: the handler drops
     * stanzas whose {@code from} and {@code to} are the same bare JID, so
     * stamping the room (which equals {@code from}'s bare JID on a MUC replay)
     * silently threw every archived post away. With {@code from = room/nick}
     * and {@code to = us} the peer resolves to the room, the occupant nick
     * becomes the author, and our own posts are recognized through the nick.
     */
    private void injectRoomRecipient(
            java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> ext,
            String roomJid) {
        if (ext == null || roomJid == null || roomJid.isEmpty()) return;
        org.jxmpp.jid.Jid room;
        org.jxmpp.jid.Jid self;
        try { room = org.jxmpp.jid.impl.JidCreate.entityBareFrom(roomJid); } catch (Throwable t) { return; }
        try { self = org.jxmpp.jid.impl.JidCreate.entityBareFrom(ownBareJid()); } catch (Throwable t) { return; }
        final String roomBare = room.toString();
        for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : ext) {
            if (r == null || r.getForwarded() == null) continue;
            try {
                org.jivesoftware.smack.packet.Stanza fwd = r.getForwarded().getForwardedStanza();
                if (!(fwd instanceof org.jivesoftware.smack.packet.Message)) continue;
                String fromStr = fwd.getFrom() == null ? "" : fwd.getFrom().toString();
                String nick = roomReplayNick(roomBare, fromStr);
                if (nick != null) {
                    fwd.setFrom(org.jxmpp.jid.impl.JidCreate.entityFullFrom(roomBare + "/" + nick));
                }
                if (fwd.getTo() == null || roomBare.equalsIgnoreCase(bare(fwd.getTo().toString()))) {
                    fwd.setTo(self);
                }
            } catch (Throwable ignored) {}
        }
    }

    public void syncArchiveNow() {
        AbstractXMPPConnection c = conn;
        if (c != null) syncMam(c);
    }

    /**
     * Fetch history for one conversation, choosing the right archive: a room
     * keeps its messages in the MUC archive, everything else in the user
     * archive. Calling the user-archive variant for a room returns nothing but
     * our own echoed control stanzas, which is why channel history looked
     * empty.
     */
    public void syncArchiveForChat(@Nullable String peer) {
        if (peer == null || peer.isEmpty()) return;
        if (isConferenceJid(peer)) syncArchiveForRoom(peer);
        else syncArchiveForPeer(peer);
    }

    /** Global MAM cursor (newest archived timestamp seen by the tail sync). */
    public long archiveCursor() {
        try { return prefs.getLong("mam_since", 0L); } catch (Throwable t) { return 0L; }
    }

    /** Remove an online occupant without banning or revoking membership. */
    public boolean removeRoomMember(@NonNull String roomJid, @NonNull String jid) {
        return kickRoomMember(roomJid, jid);
    }

    /** Server presence identifies the target; never guess a nickname from a username. */
    private org.jxmpp.jid.EntityFullJid roomOccupantJid(String roomJid, String jid) {
        org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
        if (muc == null || jid == null) return null;
        String target = normalizeJid(jid);
        for (org.jxmpp.jid.EntityFullJid full : muc.getOccupants()) {
            org.jivesoftware.smackx.muc.Occupant occupant = muc.getOccupant(full);
            if (occupant != null && occupant.getJid() != null
                    && target.equalsIgnoreCase(occupant.getJid().asBareJid().toString())) return full;
        }
        return null;
    }

    /** Role of another user, resolved by exact identity; unknown fails closed. */
    @NonNull public String roomMemberRole(@Nullable String roomJid, @Nullable String jid) {
        if (roomJid == null || jid == null) return "";
        try {
            if (normalizeJid(jid).equalsIgnoreCase(ownBareJid())) {
                String role = channelRole(roomJid);
                if ("SUBSCRIBER".equals(role)) return "MEMBER";
                return role;
            }
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return "";
            String affiliation = com.haligali.messenger.util.ChannelRoles.affiliationOf(muc, normalizeJid(jid));
            if ("owner".equals(affiliation)) return "OWNER";
            if ("admin".equals(affiliation)) return "ADMIN";
            org.jxmpp.jid.EntityFullJid full = roomOccupantJid(roomJid, jid);
            if (full != null && muc.getOccupant(full).getRole()
                    == org.jivesoftware.smackx.muc.MUCRole.moderator) return "MODERATOR";
            if (affiliation != null) return "MEMBER";
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "target role failed: " + t);
        }
        return "";
    }

    public boolean kickRoomMember(@Nullable String roomJid, @Nullable String jid) {
        if (roomJid == null || jid == null) return false;
        try {
            String actor = channelRole(roomJid);
            if (!com.haligali.messenger.util.Permissions.canKick(actor)
                    || !com.haligali.messenger.util.Permissions.canModerateTarget(actor, roomMemberRole(roomJid, jid))) return false;
            if (normalizeJid(jid).equalsIgnoreCase(ownBareJid())) return false;
            org.jxmpp.jid.EntityFullJid occupant = roomOccupantJid(roomJid, jid);
            if (occupant == null) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            muc.kickParticipant(occupant.getResourcepart(), "removed by moderator");
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "kick failed " + jid + ": " + t);
            return false;
        }
    }

    /** One acknowledged affiliation operation: no partial revoke followed by a hidden failure. */
    public boolean banRoomMember(@Nullable String roomJid, @Nullable String jid) {
        if (roomJid == null || jid == null) return false;
        try {
            String actor = channelRole(roomJid);
            if (!com.haligali.messenger.util.Permissions.canBan(actor)
                    || !com.haligali.messenger.util.Permissions.canModerateTarget(actor, roomMemberRole(roomJid, jid))) return false;
            if (normalizeJid(jid).equalsIgnoreCase(ownBareJid())) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            org.jxmpp.jid.EntityBareJid bare = org.jxmpp.jid.impl.JidCreate
                    .entityBareFrom(normalizeJid(jid));
            muc.banUser(bare.asBareJid(), "banned by admin");
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "ban failed " + jid + ": " + t);
            return false;
        }
    }

    /** Grant or revoke the admin affiliation of a room member. */
    public boolean setRoomAdmin(@Nullable String roomJid, @Nullable String jid, boolean admin) {
        if (roomJid == null || jid == null) return false;
        try {
            if (!"OWNER".equals(channelRole(roomJid))) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            org.jxmpp.jid.EntityBareJid bare = org.jxmpp.jid.impl.JidCreate
                    .entityBareFrom(normalizeJid(jid));
            if (admin) muc.grantAdmin(bare); else muc.revokeAdmin(bare);
            com.haligali.messenger.util.DiagLog.i("MUC",
                    (admin ? "granted admin " : "revoked admin ") + bare + " in " + roomJid);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "set room admin failed " + jid + ": " + t);
            return false;
        }
    }

    /** Whether the JID currently holds the admin affiliation in the room. */
    public boolean isRoomAdmin(@Nullable String roomJid, @Nullable String jid) {
        if (roomJid == null || jid == null) return false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            String want = normalizeJid(jid).toLowerCase(java.util.Locale.US);
            for (org.jivesoftware.smackx.muc.Affiliate a : muc.getAdmins()) {
                if (a.getJid() != null && a.getJid().toString().equalsIgnoreCase(want)) return true;
            }
        } catch (Throwable t) {
            // Failing closed hides admin buttons on a transient IQ timeout;
            // record it so "my admin rights disappeared" reports are traceable.
            com.haligali.messenger.util.DiagLog.w("MUC", "admin list failed room=" + roomJid + ": " + t);
        }
        return false;
    }

    /** Owner/admin AFFILIATION check (no occupant-role fallback): true manager rights. */
    public boolean isRoomManager(@NonNull String roomJid, @NonNull String jid) {
        String role = roomMemberRole(roomJid, jid);
        return com.haligali.messenger.util.Permissions.canDeleteOthers(role);
    }

    /** Own occupant entry in the room, or null when not (yet) listed. */
    private org.jivesoftware.smackx.muc.Occupant ownOccupant(String roomJid) {
        return mucManager.ownOccupant(roomJid);
    }

    /**
     * Server-confirmed room kind for an existing room.
     *
     * <p>{@link #detectRoomType(String)} trusts a stored CHANNEL/GROUP in some
     * places and is only called for untyped rooms, so a stale GROUP on a
     * moderated channel stayed forever (settings said "group" for a channel).
     * This method always re-checks, except for a stored CHANNEL, and persists
     * the server answer. Call from a background thread.</p>
     */
    @NonNull public com.haligali.messenger.model.ChatType reconcileRoomType(@Nullable String roomJid) {
        com.haligali.messenger.model.ChatType stored = ChatStore.typeOf(roomJid);
        if (roomJid == null || roomJid.trim().isEmpty()
                || com.haligali.messenger.data.ChatStore.isBridgePeer(roomJid)) {
            return stored;
        }
        try {
            com.haligali.messenger.model.ChatType detected = detectRoomType(roomJid);
            if (detected != stored
                    && (detected == com.haligali.messenger.model.ChatType.CHANNEL
                        || detected == com.haligali.messenger.model.ChatType.GROUP)) {
                ChatStore.setType(roomJid, detected);
                com.haligali.messenger.util.DiagLog.i("MUC",
                        "room kind reconciled room=" + roomJid + " from=" + stored + " to=" + detected);
            }
            return detected;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "room kind reconcile failed room=" + roomJid + ": " + t);
            return stored;
        }
    }

    /** True when this account currently speaks in the room as a participant. */
    public boolean isOwnParticipant(@NonNull String roomJid) {
        return mucManager.isOwnParticipant(roomJid);
    }

    /** True when this account is currently joined to the MUC room. */
    public boolean isJoinedToRoom(@NonNull String roomJid) {
        return mucManager.isJoinedToRoom(roomJid);
    }

    /** True when this account is present in the room as any occupant (any role). */
    public boolean isSelfOccupant(@NonNull String roomJid) {
        return mucManager.isSelfOccupant(roomJid);
    }

    /**
     * One-time repair for rooms poisoned to CHANNEL by the old ensureThread
     * default. A stored CHANNEL whose server config is explicitly
     * unmoderated (owner disco / config form answered FALSE, not merely
     * unknown) and which is not an admins-only room is a group: channels
     * are created moderated, so an authoritatively unmoderated room can
     * never be a channel.
     *
     * v3: rerun once after detect/repair heuristics fix (v1/v2 may have missed
     * poisoned groups when disco was unavailable at the time).
     */
    private void repairRoomKindsV2() {
        if (ctx == null || prefs == null) return;
        if (prefs.getBoolean("room_kind_repair_v3", false)) return;
        prefs.edit().putBoolean("room_kind_repair_v3", true).apply();
        final Context appCtx = ctx;
        new Thread(() -> {
            try {
                for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                    if (c == null || c.peer == null || !isConferenceJid(c.peer)) continue;
                    if (c.type != com.haligali.messenger.model.ChatType.CHANNEL) continue;
                    if (com.haligali.messenger.util.ChannelSettings.adminsOnly(appCtx, c.peer)) continue;
                    // Invite kind is explicit evidence from the inviter.
                    String invitedKind = "";
                    try { invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(appCtx, c.peer); } catch (Throwable ignored) {}
                    if ("group".equalsIgnoreCase(invitedKind)) {
                        ChatStore.setType(c.peer, com.haligali.messenger.model.ChatType.GROUP);
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "room kind repaired v3 to group (invite kind) room=" + c.peer);
                        continue;
                    }
                    Boolean moderated = roomModeratedFlag(c.peer);
                    if (moderated != null && !moderated.booleanValue()) {
                        ChatStore.setType(c.peer, com.haligali.messenger.model.ChatType.GROUP);
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "room kind repaired v3 to group (unmoderated) room=" + c.peer);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "room kind repair v2 failed: " + t);
            }
        }, "room-kind-repair-v2").start();
    }

    /**
     * One-time repair v4: a stored GROUP that is actually a moderated channel
     * (and not an admins-only group) is reclassified to CHANNEL so it shows up
     * in the Wall, loads history/comments and reports the right audience.
     */
    private void repairRoomKindsV4() {
        if (ctx == null || prefs == null) return;
        if (prefs.getBoolean("room_kind_repair_v4", false)) return;
        prefs.edit().putBoolean("room_kind_repair_v4", true).apply();
        final Context appCtx = ctx;
        new Thread(() -> {
            try {
                for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                    if (c == null || c.peer == null || !isConferenceJid(c.peer)) continue;
                    if (c.type != com.haligali.messenger.model.ChatType.GROUP) continue;
                    if (com.haligali.messenger.util.ChannelSettings.adminsOnly(appCtx, c.peer)) continue;
                    // Invite kind is explicit evidence from the inviter.
                    String invitedKind = "";
                    try { invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(appCtx, c.peer); } catch (Throwable ignored) {}
                    boolean reclassify = "channel".equalsIgnoreCase(invitedKind);
                    if (!reclassify) {
                        Boolean moderated = roomModeratedFlag(c.peer);
                        if (moderated != null && moderated.booleanValue()) reclassify = true;
                    }
                    if (reclassify) {
                        ChatStore.setType(c.peer, com.haligali.messenger.model.ChatType.CHANNEL);
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "room kind repaired v4 to channel room=" + c.peer);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "room kind repair v4 failed: " + t);
            }
        }, "room-kind-repair-v4").start();
    }

    /**
     * One-time repair v5: use the authoritative server-side public rooms list
     * to reclassify moderated rooms to CHANNEL, even on a fresh device where
     * the MUC disco#info is unavailable. Also runs when v4 did not catch the
     * room (new prefs flag so it re-runs once).
     */
    private void repairRoomKindsV5() {
        if (ctx == null || prefs == null) return;
        if (prefs.getBoolean("room_kind_repair_v5", false)) return;
        prefs.edit().putBoolean("room_kind_repair_v5", true).apply();
        final Context appCtx = ctx;
        new Thread(() -> {
            try {
                refreshPublicRooms();
                for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                    if (c == null || c.peer == null || !isConferenceJid(c.peer)) continue;
                    if (c.type != com.haligali.messenger.model.ChatType.GROUP) continue;
                    if (com.haligali.messenger.util.ChannelSettings.adminsOnly(appCtx, c.peer)) continue;
                    if (com.haligali.messenger.util.ChannelSettings.isDiscussionJid(c.peer)) continue;
                    if (!isPublicModeratedRoom(c.peer)) continue;
                    ChatStore.setType(c.peer, com.haligali.messenger.model.ChatType.CHANNEL);
                    com.haligali.messenger.util.DiagLog.i("MUC",
                            "room kind repaired v5 to channel room=" + c.peer);
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "room kind repair v5 failed: " + t);
            }
        }, "room-kind-repair-v5").start();
    }

    /**
     * One-time repair v6: imported Telegram bridge rooms (hydra-tg-*@conference.*)
     * used to be persisted as CHANNEL, hiding the composer and adding a comments
     * row to every message. They are plain MUC groups by definition.
     */
    private void repairRoomKindsV6() {
        if (ctx == null || prefs == null) return;
        if (prefs.getBoolean("room_kind_repair_v6", false)) return;
        prefs.edit().putBoolean("room_kind_repair_v6", true).apply();
        new Thread(() -> {
            try {
                for (com.haligali.messenger.model.Conversation c : ChatStore.conversations()) {
                    if (c == null || c.peer == null || !ChatStore.isBridgePeer(c.peer)) continue;
                    if (c.type != com.haligali.messenger.model.ChatType.GROUP) {
                        ChatStore.setType(c.peer, com.haligali.messenger.model.ChatType.GROUP);
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "room kind repaired v6 to group (telegram bridge) room=" + c.peer);
                    }
                    // Stale admins-only flag from pre-fix builds hid the composer
                    // ("только администраторы могут писать") in bridge groups.
                    if (com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, c.peer)) {
                        com.haligali.messenger.util.ChannelSettings.setAdminsOnly(ctx, c.peer, false);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "room kind repair v6 failed: " + t);
            }
        }, "room-kind-repair-v6").start();
    }

    /** Refresh the cached public-rooms list from the panel. Blocking: call from a background thread. */
    public boolean refreshPublicRooms() {
        return roomCatalogManager.refreshPublicRooms();
    }

    /** Best-effort cached refresh; refreshes if cache older than 5 minutes. */
    public void ensurePublicRoomsCached() {
        roomCatalogManager.ensurePublicRoomsCached();
    }

    public int publicRoomSubscriberCount(@NonNull String roomJid) {
        return roomCatalogManager.publicRoomSubscriberCount(roomJid);
    }

    public boolean isPublicModeratedRoom(@NonNull String roomJid) {
        return roomCatalogManager.isPublicModeratedRoom(roomJid);
    }


    /**
     * Best-effort room kind for a room with no stored kind yet.
     * A stored CHANNEL/GROUP is authoritative and is never overwritten by heuristics.
     *
     * Signals:
     * - moderated=false => GROUP
     * - participant role => GROUP
     * - discussion room (*_comments@conference.*) => GROUP
     * - local adminsOnly flag => GROUP (admins-only group, still a group)
     * - invite kind "group" => GROUP
     * - moderated=true + visitor/moderator without group evidence => CHANNEL
     *
     * Unknown defaults to CHANNEL only as last resort (legacy compat), but callers
     * should avoid poisoning stored type when evidence is weak.
     */
    @NonNull public com.haligali.messenger.model.ChatType detectRoomType(@Nullable String roomJid) {
        // Imported Telegram bridge rooms are always plain groups (writable, no comments).
        if (com.haligali.messenger.data.ChatStore.isBridgePeer(roomJid)) {
            try {
                if (ChatStore.typeOf(roomJid) != com.haligali.messenger.model.ChatType.GROUP) {
                    ChatStore.setType(roomJid, com.haligali.messenger.model.ChatType.GROUP);
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "bridge type repair failed room=" + roomJid + ": " + t);
            }
            return com.haligali.messenger.model.ChatType.GROUP;
        }
        com.haligali.messenger.model.ChatType stored = ChatStore.typeOf(roomJid);
        if (stored == com.haligali.messenger.model.ChatType.CHANNEL) {
            return stored;
        }
        // A stored GROUP may be stale: if the room is moderated and not
        // admins-only, treat it as a channel so it shows up in the Wall.
        if (stored == com.haligali.messenger.model.ChatType.GROUP) {
            try {
                boolean adminsOnly = (ctx != null) && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, roomJid);
                String invitedKind = (ctx != null) ? com.haligali.messenger.util.ChannelInviteStore.kind(ctx, roomJid) : "";
                boolean reclassify = !adminsOnly && ("channel".equalsIgnoreCase(invitedKind));
                if (!reclassify && !adminsOnly) {
                    Boolean moderated = roomModeratedFlag(roomJid);
                    if (moderated != null && moderated.booleanValue()) reclassify = true;
                }
                if (!reclassify && !adminsOnly) {
                    try { if (isPublicModeratedRoom(roomJid)) reclassify = true; } catch (Throwable ignored) {}
                }
                if (reclassify) {
                    try {
                        com.haligali.messenger.data.ChatStore.setType(
                                roomJid, com.haligali.messenger.model.ChatType.CHANNEL);
                    } catch (Throwable t) {
                        // Not persisted: the room is still treated as a channel
                        // this session, but the next launch may flip back.
                        com.haligali.messenger.util.DiagLog.w("MUC",
                                "channel type not persisted room=" + roomJid + ": " + t);
                    }
                    return com.haligali.messenger.model.ChatType.CHANNEL;
                }
            } catch (Throwable ignored) {}
            return stored;
        }
        // Discussion rooms are always group chats.
        try {
            if (com.haligali.messenger.util.ChannelSettings.isDiscussionJid(roomJid)) {
                return com.haligali.messenger.model.ChatType.GROUP;
            }
        } catch (Throwable ignored) {}
        // Local explicit group mode (admins-only group) is still a group.
        try {
            if (ctx != null && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, roomJid)) {
                return com.haligali.messenger.model.ChatType.GROUP;
            }
        } catch (Throwable ignored) {}
        // Invite kind is an explicit signal from sender.
        try {
            if (ctx != null) {
                String invitedKind = com.haligali.messenger.util.ChannelInviteStore.kind(ctx, roomJid);
                if ("group".equalsIgnoreCase(invitedKind)) return com.haligali.messenger.model.ChatType.GROUP;
                if ("channel".equalsIgnoreCase(invitedKind)) return com.haligali.messenger.model.ChatType.CHANNEL;
            }
        } catch (Throwable ignored) {}

        org.jivesoftware.smackx.muc.Occupant me = null;
        for (int attempt = 0; attempt < 12 && me == null; attempt++) {
            me = ownOccupant(roomJid);
            if (me == null) {
                try { Thread.sleep(200L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        if (me == null) {
            Boolean moderated = roomModeratedFlag(roomJid);
            if (moderated == null) {
                try { if (isPublicModeratedRoom(roomJid)) moderated = Boolean.TRUE; } catch (Throwable ignored) {}
            }
            if (moderated != null) {
                if (!moderated.booleanValue()) return com.haligali.messenger.model.ChatType.GROUP;
                // moderated=true is ambiguous (channel or admins-only group).
                // Without group evidence, keep legacy default.
                return com.haligali.messenger.model.ChatType.CHANNEL;
            }
            // Unknown: do not guess channel; safest fallback is GROUP to avoid
            // locking users out of a misconfigured group.
            return com.haligali.messenger.model.ChatType.GROUP;
        }
        try {
            // В модерируемой комнате (канале) участники имеют роль participant, а не visitor.
            // В обычной группе (неподдерживаемой moderation) участники тоже participant,
            // но там moderated=false. ПроверяемModerated флаг, чтобы отличить канал от группы.
            Boolean moderated = roomModeratedFlag(roomJid);
            if (moderated != null && moderated.booleanValue()) {
                // Moderated=true => канал (или admins-only group, проверено выше в adminsOnly)
                // Участник в модерируемой комнате — это подписчик канала, а не группа
                return com.haligali.messenger.model.ChatType.CHANNEL;
            }
            if (me.getRole() == org.jivesoftware.smackx.muc.MUCRole.participant) {
                // Не модерируемая комната + participant = группа
                return com.haligali.messenger.model.ChatType.GROUP;
            }
            // Повторный запрос moderator флага (на всякий случай, если первый был null)
            // но уже внутри try-catch после других проверок
            if (moderated == null) {
                moderated = roomModeratedFlag(roomJid);
            }
            if (moderated != null) {
                if (!moderated.booleanValue()) return com.haligali.messenger.model.ChatType.GROUP;
                // moderated=true: channel or admins-only group.
                if (ctx != null && com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, roomJid)) {
                    return com.haligali.messenger.model.ChatType.GROUP;
                }
                return com.haligali.messenger.model.ChatType.CHANNEL;
            }
            // Visitor/moderator but no moderated flag available.
            // For visitors in moderated rooms this is usually a channel subscriber,
            // but we cannot be sure; prefer GROUP to avoid false read-only lockout.
            if (me.getRole() == org.jivesoftware.smackx.muc.MUCRole.visitor
                    || me.getRole() == org.jivesoftware.smackx.muc.MUCRole.moderator) {
                return com.haligali.messenger.model.ChatType.GROUP;
            }
        } catch (Throwable ignored) {}
        // Last resort: avoid poisoning as channel.
        return com.haligali.messenger.model.ChatType.GROUP;
    }

    /**
     * Server-side speaking mode from disco#info (muc#roomconfig_moderatedroom).
     * TRUE = moderated (channel-like), FALSE = open (group-like), null when
     * disco is refused or the field is absent. Blocking — background only.
     */
    private Boolean roomModeratedFlag(String roomJid) {
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isAuthenticated() || roomJid == null || roomJid.trim().isEmpty()) return null;
            org.jivesoftware.smackx.disco.ServiceDiscoveryManager sdm =
                    org.jivesoftware.smackx.disco.ServiceDiscoveryManager.getInstanceFor(c);
            org.jivesoftware.smackx.disco.packet.DiscoverInfo info =
                    sdm.discoverInfo(org.jxmpp.jid.impl.JidCreate.entityBareFrom(roomJid.trim()));
            if (info != null) {
                java.util.List<org.jivesoftware.smackx.xdata.packet.DataForm> forms =
                        info.getExtensions(org.jivesoftware.smackx.xdata.packet.DataForm.class);
                if (!forms.isEmpty()) {
                    String v = formFieldValue(forms.get(0), "muc#roomconfig_moderatedroom");
                    Boolean parsed = parseModeratedFlag(v);
                    if (parsed != null) return parsed;
                }
            }
        } catch (Throwable ignored) {}
        // disco#info may omit the config form (and plain members may be
        // refused it): owners/admins can still read the authoritative
        // MUCOwner configuration form, which carries the same field.
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc != null) {
                org.jivesoftware.smackx.xdata.form.FillableForm form =
                        muc.getConfigurationForm().getFillableForm();
                if (form != null) {
                    org.jivesoftware.smackx.xdata.FormField field =
                            form.getField("muc#roomconfig_moderatedroom");
                    if (field != null) {
                        java.util.List<String> values = field.getValuesAsString();
                        if (values != null && !values.isEmpty()) {
                            return parseModeratedFlag(values.get(0));
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Boolean parseModeratedFlag(String v) {
        if (v == null) return null;
        v = v.trim().toLowerCase(java.util.Locale.ROOT);
        if (v.equals("1") || v.equals("true")) return Boolean.TRUE;
        if (v.equals("0") || v.equals("false")) return Boolean.FALSE;
        return null;
    }

    /** Leave a MUC room and forget its cached chat object. */
    public boolean leaveChannel(@NonNull String roomJid) {
        return mucManager.leaveChannel(roomJid);
    }

    /**
     * Send a channel complaint to the room owners, or to the server's abuse address
     * when the affiliation list is unavailable. Never posted inside the channel.
     */
    public boolean reportChannel(@Nullable String roomJid, @Nullable String reason) {
        if (roomJid == null || reason == null) return false;
        java.util.List<String> targets = new java.util.ArrayList<>();
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc != null) {
                for (org.jivesoftware.smackx.muc.Affiliate a : muc.getOwners()) {
                    try {
                        org.jxmpp.jid.Jid j = a.getJid();
                        if (j != null) targets.add(j.asBareJid().toString());
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            if (!isForbiddenError(t)) {
                com.haligali.messenger.util.DiagLog.w("MUC", "owners failed " + roomJid + ": " + t);
            }
        }
        // No owners visible (affiliation lists are usually denied to plain
        // subscribers): do NOT fall back to abuse@<domain> — that address
        // does not exist and the complaint vanished silently. The bot path
        // (HGREPORT1 via reportTarget) covers this case: BotFather stores
        // the report and notifies the server owners + room managers.
        if (targets.isEmpty()) {
            com.haligali.messenger.util.DiagLog.w("REPORT",
                    "reportChannel: no owners visible for " + roomJid + ", bot path only");
            return false;
        }
        String body = com.haligali.messenger.util.Str.get(R.string.xmpp_report_body, roomJid, reason);
        boolean sent = false;
        for (String target : targets) {
            try { if (sendRawBody(target, body)) sent = true; } catch (Throwable ignored) {}
        }
        return sent;
    }

    /**
     * Make the room ready for OMEMO group chat (XEP-0384): members-only and
     * non-anonymous, so every occupant's real JID and device list is visible.
     */
    /** Tell room members that a manager toggled room encryption. Best
     *  effort: members offline right now pick the flag up from the next
     *  received OMEMO post instead. */
    public void sendRoomEncryptionConfig(@Nullable String roomJid, boolean encrypted) {
        if (conn == null || roomJid == null) return;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return;
            if (!muc.isJoined()) joinChannel(roomJid);
            if (muc.isJoined()) {
                muc.sendMessage(OMEMOCFG_PREFIX + "encrypted=" + (encrypted ? "1" : "0"));
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "room omemo config send failed " + roomJid + ": " + t);
        }
    }

    public boolean prepareChannelForOmemo(@Nullable String roomJid) {
        if (conn == null || roomJid == null) return false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined() && !joinChannel(roomJid)) return false;
            ChatStore.init(ctx);
            // Submit the existing room form once with all OMEMO requirements:
            // members-only, non-anonymous (real JIDs visible) and non-public.
            // Building a fresh form or submitting in two passes made ejabberd
            // reject/ignore the change, so encryption never turned on.
            org.jivesoftware.smackx.xdata.form.FillableForm form =
                    muc.getConfigurationForm().getFillableForm();
            boolean moderated = ChatStore.typeOf(roomJid)
                    == com.haligali.messenger.model.ChatType.CHANNEL
                    || com.haligali.messenger.util.ChannelSettings.adminsOnly(ctx, roomJid);
            formAnswer(form, "muc#roomconfig_moderatedroom", moderated);
            formAnswer(form, "muc#roomconfig_membersonly", true);
            formAnswer(form, "muc#roomconfig_publicroom", false);
            formAnswer(form, "muc#roomconfig_whois", "anyone");
            muc.sendConfigurationForm(form);
            // Members-only is active now. Wait for the room to apply
            // whois=anyone, then grant membership to the occupants whose real
            // addresses the non-anonymous room exposes. Without this they are
            // locked out on the next reconnect (full.asBareJid() is the room
            // address, not the occupant's real address).
            try { Thread.sleep(250); } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            try {
                String own = ownBareJid();
                for (org.jxmpp.jid.EntityFullJid full : muc.getOccupants()) {
                    try {
                        org.jivesoftware.smackx.muc.Occupant occ = muc.getOccupant(full);
                        org.jxmpp.jid.Jid real = occ != null ? occ.getJid() : null;
                        if (real == null) continue;
                        org.jxmpp.jid.BareJid bareJid = real.asBareJid();
                        if (bareJid == null || (own != null && bareJid.toString().equalsIgnoreCase(own))) continue;
                        muc.grantMembership(bareJid);
                    } catch (Throwable t) {
                        // A member who did not get affiliated is locked out of
                        // the now members-only room on the next reconnect.
                        com.haligali.messenger.util.DiagLog.w("MUC", "grant membership failed room="
                                + roomJid + ": " + t);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("MUC", "grant occupants for omemo failed " + roomJid + ": " + t);
            }
            com.haligali.messenger.util.OmemoSupport omemo =
                    com.haligali.messenger.util.OmemoSupport.get();
            boolean ok = omemo.mucSupportsOmemo(muc);
            if (!ok) {
                // Disco info may lag one stanza behind the config push.
                try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                ok = omemo.mucSupportsOmemo(muc);
            }
            if (!ok) {
                com.haligali.messenger.util.DiagLog.w("MUC",
                        "OMEMO room config not reflected in room info " + roomJid
                                + " omemoAvailable=" + omemo.available);
            }
            return ok;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "OMEMO room config failed " + roomJid + ": " + t);
            return false;
        }
    }

    /** Publish name/description to the room config (best effort; local copy is the source of truth). */
    public boolean updateChannelInfo(@Nullable String roomJid, @Nullable String name, @Nullable String description) {
        if (conn == null || roomJid == null) return false;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            org.jivesoftware.smackx.muc.MucConfigFormManager cfg = muc.getConfigFormManager();
            if (name != null && !name.trim().isEmpty() && cfg.supportsRoomname()) {
                cfg.setRoomName(name.trim());
            }
            cfg.submitConfigurationForm();
            if (description != null) {
                try {
                    org.jivesoftware.smackx.xdata.form.FillableForm form =
                            muc.getConfigurationForm().getFillableForm();
                    formAnswer(form, "muc#roomconfig_roomdesc", description);
                    muc.sendConfigurationForm(form);
                } catch (Throwable t) {
                    // The name was already submitted; a lost description leaves
                    // the room without its subtitle, so record it.
                    com.haligali.messenger.util.DiagLog.w("MUC", "room desc update failed " + roomJid + ": " + t);
                }
            }
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "info update failed " + roomJid + ": " + t);
            return false;
        }
    }

    @NonNull public String ownBareJid() {
        if (conn != null && conn.getUser() != null) return conn.getUser().asBareJid().toString();
        // До завершения логина поле username ещё null, и раньше здесь получалось
        // "null@domain": per-user хранилища (виджеты, избранное и т.п.), которые
        // резолвят свой аккаунт на холодном старте, читались из чужого файла.
        // Берём последний сохранённый аккаунт из prefs как fallback.
        String user = username;
        if (user == null || user.trim().isEmpty()) user = prefs.getString("username", "");
        return user + "@" + domain;
    }

    public boolean isConnected() { return conn != null && conn.isConnected() && conn.isAuthenticated(); }

    /** Localpart (before '@') of our own JID. */
    @NonNull public String ownLocalpart() { return localpart(ownBareJid(), domain); }

    /** Display name for a JID: just the localpart (domain hidden). */
    /** "@localpart" for display, falling back to the plain localpart. */
    @NonNull public static String atNameOrDisplay(@NonNull String jid) {
        String at = com.haligali.messenger.util.Usernames.atName(jid);
        return at.isEmpty() ? displayName(jid) : at;
    }

    @NonNull public static String displayName(@Nullable String jid) {
        if (jid == null) return "";
        String b = bare(jid);
        int at = b.indexOf('@');
        String local = at >= 0 ? b.substring(0, at) : b;
        // A stored mailbox address (pradamaruna@ya.ru) is not a JID: keep the
        // whole address instead of cutting it down to the part before '@'.
        // Real peers always live on our own domain or on the email gateway.
        if (at > 0 && !isEmailPeer(b)) {
            String dom = b.substring(at + 1);
            if (dom.indexOf('.') > 0 && !dom.equalsIgnoreCase("localhost")
                    && !isConferenceJid(b)) {
                return cleanDisplayName(b);
            }
        }
        // External email peers use XEP-0106 escaping (user\40domain@email.localhost).
        // Local accounts registered with an email-like name keep the same
        // escape (pradamaruna\40ya.ru@localhost), so decode it for every peer:
        // nobody should see a raw \40 in a chat title or profile.
        if (local.indexOf('\\') >= 0) local = unescapeEmailLocalpart(local);
        String custom = com.haligali.messenger.util.ProfileNameStore.cached(b);
        if (custom != null && !custom.trim().isEmpty()) return cleanDisplayName(custom.trim());
        return cleanDisplayName(local);
    }

    /**
     * Names and JIDs must never show raw markup: a profile name or a peer
     * registered as "&lt;u&gt;prada&lt;/u&gt;" used to render as "&lt;u&gt;prada&lt;" in the
     * chat list and header. Drop HTML-like tags and dangling tag fragments.
     */
    @NonNull private static String cleanDisplayName(@NonNull String raw) {
        if (raw.indexOf('<') < 0 && raw.indexOf('>') < 0) return raw;
        String t = raw.replaceAll("</?[a-zA-Z][^>]*>", "");
        int lt = t.lastIndexOf('<');
        if (lt >= 0 && t.indexOf('>', lt) < 0) t = t.substring(0, lt);
        int gt = t.indexOf('>');
        if (gt >= 0 && t.lastIndexOf('<', gt) < 0) t = t.substring(gt + 1);
        t = t.trim();
        return t.isEmpty() ? raw : t;
    }

    /**
     * Resolve a user-typed contact: 'name' -> name@domain. For user JIDs the
     * domain is ALWAYS forced to our own server domain: if a person types
     * bob@194.226.187.109 or bob@hydrachat.online, keeping that domain
     * would create a thread with a foreign server (messages bounce with
     * host-unknown) that never matches the real bob@localhost thread.
     * MUC domains are forced to conference.<own domain> too: a typed
     * room@conference.194.226.187.109 would join a foreign service.
     */
    @NonNull public String normalizeJid(@Nullable String input) {
        if (input == null) return "";
        String s = input.trim().toLowerCase(java.util.Locale.ROOT);
        int slash = s.indexOf('/'); if (slash >= 0) s = s.substring(0, slash);
        if (s.isEmpty()) return s;
        int at = s.indexOf('@');
        if (at < 0) return s + "@" + domain;
        String local = s.substring(0, at).trim();
        String dom = s.substring(at + 1).trim();
        if (local.isEmpty()) return bare(s);
        if (dom.startsWith("conference.")) return local + "@conference." + domain;
        if (dom.startsWith("email.")) return local + "@email." + domain;
        return local + "@" + domain;
    }

    /** Static helper for unit tests: normalize a JID with a given default domain. */
    @NonNull public static String normalizeJidStatic(@Nullable String input, @Nullable String defaultDomain) {
        if (input == null) return "";
        String s = input.trim().toLowerCase(java.util.Locale.ROOT);
        int slash = s.indexOf('/'); if (slash >= 0) s = s.substring(0, slash);
        if (s.isEmpty()) return s;
        if (defaultDomain == null || defaultDomain.isEmpty()) defaultDomain = "localhost";
        int at = s.indexOf('@');
        if (at < 0) return s + "@" + defaultDomain;
        String local = s.substring(0, at).trim();
        String dom = s.substring(at + 1).trim();
        if (local.isEmpty()) return s;
        if (dom.startsWith("conference.")) return local + "@conference." + defaultDomain;
        if (dom.startsWith("email.")) return local + "@email." + defaultDomain;
        return local + "@" + defaultDomain;
    }

    /** Returns the XMPP message type for a peer. */
    @NonNull public static String messageTypeForPeer(@NonNull String peer) {
        return isConferenceJid(peer) ? "groupchat" : "chat";
    }

    /** True when the JID belongs to a MUC room. */
    public static boolean isConferenceJid(@Nullable String jid) {
        if (jid == null) return false;
        return jid.toLowerCase(java.util.Locale.ROOT).contains("conference");
    }

    /** True for virtual peers of the external-email gateway (email.<domain>). */
    public static boolean isEmailPeer(@Nullable String jid) {
        if (jid == null) return false;
        String b = bare(jid).trim().toLowerCase(java.util.Locale.ROOT);
        int at = b.indexOf('@');
        if (at <= 0 || at >= b.length() - 1) return false;
        return b.substring(at + 1).startsWith("email.");
    }

    /** Decode XEP-0106 hex escapes such as \\40 (@) in a node/localpart. */
    @NonNull public static String unescapeEmailLocalpart(@NonNull String node) {
        if (node.indexOf('\\') < 0) return node;
        StringBuilder out = new StringBuilder(node.length());
        for (int i = 0; i < node.length(); i++) {
            char ch = node.charAt(i);
            if (ch == '\\' && i + 2 < node.length()) {
                try {
                    int code = Integer.parseInt(node.substring(i + 1, i + 3), 16);
                    out.append((char) code);
                    i += 2;
                    continue;
                } catch (NumberFormatException ignored) {}
            }
            out.append(ch);
        }
        return out.toString();
    }

    /** True for carbon copies of our own live stanzas. */
    /**
     * True for a live XEP-0280 carbon echo of our own stanza. An archive copy
     * (MAM) is NOT a carbon copy even when it is recent: during a dead session
     * the newest outgoing messages never reached the device live, so dropping
     * them as "echoes" made the sender's own history disappear.
     */
    public static boolean isOwnCarbonCopy(boolean outgoing, boolean fromArchive) {
        return outgoing && !fromArchive;
    }

    /**
     * True only for the wire form of a clear control: the prefix followed by a
     * positive millisecond timestamp. Without this check an ordinary message
     * that happened to start with "HGCLEAR1:" wiped the chat for both sides.
     */
    public static boolean isClearControlBody(@Nullable String body) {
        if (body == null || !body.startsWith(CLEAR_PREFIX)) return false;
        String arg = body.substring(CLEAR_PREFIX.length()).trim();
        if (arg.isEmpty() || arg.length() > 19) return false;
        for (int i = 0; i < arg.length(); i++) {
            if (!Character.isDigit(arg.charAt(i))) return false;
        }
        try { return Long.parseLong(arg) > 0L; } catch (Throwable t) { return false; }
    }

    /** True when a key announcement deserves a reply. */
    public static boolean shouldReplyToKey(@Nullable String existingKey, @Nullable String newKey) {
        if (newKey == null || newKey.trim().isEmpty()) return false;
        if (existingKey == null || existingKey.trim().isEmpty()) return true;
        return !existingKey.trim().equals(newKey.trim());
    }

    // ---------------- connection ----------------

    public interface Result { void onResult(boolean ok, String error); }

    /** Connect + login on the built-in server. User supplies only the login (before '@'). */
    public void connectAndLogin(@NonNull String localpart, @NonNull String password, @NonNull Result result) {
        connectionManager.connectAndLogin(localpart, password, result);
    }

    /** In-band registration (XEP-0077) + login on the built-in server. User supplies only the login. */
    public void register(@NonNull String localpart, @NonNull String password, @NonNull Result result) {
        connectionManager.register(localpart, password, result);
    }

    /** Connect + login. Runs async; result delivered on a background thread. */
    public void connectAndLogin(@NonNull final String host, final int port, @NonNull final String domain,
                                @NonNull final String username, @NonNull final String password, @NonNull final String resource,
                                @NonNull final Result result) {
        connectionManager.connectAndLogin(host, port, domain, username, password, resource, result);
    }

    /** In-band registration (XEP-0077) then login. */
    public void register(@NonNull final String host, final int port, @NonNull final String domain,
                         @NonNull final String username, @NonNull final String password, @NonNull final String resource,
                         @NonNull final Result result) {
        connectionManager.register(host, port, domain, username, password, resource, result);
    }


    /**
     * Dispatches a decrypted OMEMO payload that is actually a control
     * (edit/delete/reaction/repost). Senders encrypt HGEDIT1 like a normal
     * message, so OMEMO edits arrive here rather than in handleIncoming;
     * storing them verbatim leaked "HGEDIT1:{...}" bubbles into the chat.
     * Returns true when the payload was a control and must not be stored.
     */
    private boolean dispatchOmemoControl(String peer, boolean outgoing, String body) {
        if (body == null) return false;
        String senderBare = outgoing ? ownBareJid() : peer;
        if (body.startsWith(EDIT_PREFIX)) {
            try {
                org.json.JSONObject payload = new org.json.JSONObject(body.substring(EDIT_PREFIX.length()).trim());
                String targetId = payload.optString("id", "");
                String newText = payload.optString("text", "");
                if (!targetId.isEmpty() && !newText.trim().isEmpty()) {
                    com.haligali.messenger.model.Msg existing =
                            com.haligali.messenger.data.ChatStore.getMessage(peer, targetId);
                    if (existing != null && !existing.deletedForAll && existing.outgoing == outgoing) {
                        com.haligali.messenger.data.ChatStore.editMessage(peer, targetId, newText);
                        com.haligali.messenger.util.DiagLog.i("EDIT", "edited (omemo) peer=" + peer + " id=" + targetId);
                    } else {
                        com.haligali.messenger.util.DiagLog.w("EDIT", "edit rejected (omemo) peer=" + peer
                                + " id=" + targetId + " exists=" + (existing != null));
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("EDIT", "bad OMEMO HGEDIT1 payload: " + t);
            }
            return true;
        }
        if (body.startsWith(DEL_PREFIX)) {
            String targetId = body.substring(DEL_PREFIX.length()).trim();
            if (!targetId.isEmpty()) {
                com.haligali.messenger.data.ChatStore.deleteMessageForAll(peer, targetId);
                com.haligali.messenger.util.DiagLog.i("DELETE", "retraction received (omemo) peer=" + peer + " id=" + targetId);
            }
            return true;
        }
        if (body.startsWith(REACT_PREFIX)) {
            String rest = body.substring(REACT_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep > 0 && senderBare != null && !senderBare.isEmpty()) {
                String targetId = rest.substring(0, sep).trim();
                String emoji = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty()) {
                    boolean changed = com.haligali.messenger.data.ChatStore.applyReaction(
                            peer, targetId, senderBare, emoji, ownBareJid());
                    com.haligali.messenger.util.DiagLog.i("REACT", "reaction (omemo) peer=" + peer + " id=" + targetId
                            + " from=" + senderBare + " emoji=" + emoji + " changed=" + changed);
                }
            }
            return true;
        }
        if (body.startsWith(REPOST_PREFIX)) {
            String rest = body.substring(REPOST_PREFIX.length());
            int sep = rest.indexOf(':');
            if (sep > 0 && senderBare != null && !senderBare.isEmpty()) {
                String targetId = rest.substring(0, sep).trim();
                String target = rest.substring(sep + 1).trim();
                if (!targetId.isEmpty()) {
                    boolean changed = com.haligali.messenger.data.ChatStore.applyRepost(
                            peer, targetId, senderBare + "@" + target);
                    com.haligali.messenger.util.DiagLog.i("REPOST", "repost (omemo) peer=" + peer + " id=" + targetId
                            + " from=" + senderBare + " target=" + target + " changed=" + changed);
                }
            }
            return true;
        }
        if (isClearControlBody(body) || body.startsWith(COMMENTCFG_PREFIX)) {
            // These controls are sent plaintext by this client and handled in
            // handleIncoming; an OMEMO-wrapped copy must still never be
            // stored as a chat message.
            com.haligali.messenger.util.DiagLog.i("OMEMO", "swallowed plain control via omemo peer=" + peer);
            return true;
        }
        return false;
    }

    /** Stored texts that a later successful decrypt should replace: our ⚠️
     *  placeholders and the standard OMEMO fallback body stored by older
     *  builds ("...doesn't seem to support that... conversations.im/omemo"). */
    static boolean isHealableOmemoPlaceholder(String text) {
        return text != null && (text.startsWith("⚠️") || text.contains("conversations.im/omemo"));
    }

    void handleOmemoReceived(org.jivesoftware.smack.packet.Stanza stanza, String body) {
        try {
            org.jxmpp.jid.Jid from = stanza.getFrom();
            org.jxmpp.jid.Jid to = stanza.getTo();
            String fromBare = from != null ? bare(from.toString()) : "";
            String toBare = to != null ? bare(to.toString()) : "";
            String self = ownBareJid();
            boolean outgoing = fromBare.equalsIgnoreCase(self);
            String peer = normalizeJid(outgoing ? toBare : fromBare);
            if (peer.isEmpty() || peer.equalsIgnoreCase(self)) return;
            // Blocked peers (XEP-0191): ejabberd already drops their stanzas
            // server-side; anything that still arrives (archive replay,
            // carbon edge cases) must not render, notify, or resurrect.
            if (!outgoing && !isConferenceJid(peer) && isBlockedPeer(peer)) {
                com.haligali.messenger.util.DiagLog.i("BLOCK", "dropped omemo from blocked peer=" + peer);
                return;
            }
            // Keep the fallback ECDH key exchange alive even when the text goes
            // over OMEMO, so attachments, edits and reactions still work.
            if (!outgoing && !hasKeyFor(peer)) {
                try {
                    announceKey(peer, true);
                } catch (Throwable t) {
                    // Without our key the peer keeps replying in plaintext.
                    com.haligali.messenger.util.DiagLog.w("KEY",
                            "fallback key announce failed peer=" + peer + ": " + t);
                }
            }
            if (dispatchOmemoControl(peer, outgoing, body)) return;
            Msg msgObj = new Msg(peer, outgoing, body, true);
            boolean timestampKnown = false;
            try {
                if (stanza instanceof org.jivesoftware.smack.packet.Message) {
                    org.jivesoftware.smack.packet.Message sm = (org.jivesoftware.smack.packet.Message) stanza;
                    String sid = sm.getStanzaId();
                    if (sid != null && !sid.isEmpty()) msgObj.id = sid;
                    org.jivesoftware.smackx.delay.packet.DelayInformation di = org.jivesoftware.smackx.delay.packet.DelayInformation.from(sm);
                    if (di != null && di.getStamp() != null) {
                        msgObj.timestamp = di.getStamp().getTime();
                        msgObj.authoritativeTimestamp = true;
                        timestampKnown = true;
                    }
                    // XEP-0461 reply + HG preview fallback
                    applyReplyMetadata(sm, msgObj, peer);
                }
            } catch (Throwable ignored) {}
            if (msgObj.id != null && !msgObj.id.isEmpty()
                    && com.haligali.messenger.data.ChatStore.hasMessage(peer, msgObj.id)) {
                if (timestampKnown) {
                    com.haligali.messenger.data.ChatStore.reconcileTimestamp(peer, msgObj.id, msgObj.timestamp);
                }
                // Heal copies stored before decrypt worked (⚠️ placeholders
                // and the OMEMO fallback body): swap in the real plaintext.
                com.haligali.messenger.model.Msg existing =
                        com.haligali.messenger.data.ChatStore.getMessage(peer, msgObj.id);
                if (existing != null && isHealableOmemoPlaceholder(existing.text)) {
                    boolean healed = com.haligali.messenger.data.ChatStore.healMessageText(peer, msgObj.id, body);
                    if (healed && com.haligali.messenger.util.MediaStore.isMediaBody(body)) {
                        Msg healedMsg = com.haligali.messenger.data.ChatStore.getMessage(peer, msgObj.id);
                        if (healedMsg != null) {
                            com.haligali.messenger.util.MediaStore.downloadMediaAsync(ctx, healedMsg);
                        }
                    }
                    com.haligali.messenger.util.DiagLog.i("OMEMO", "healed stored placeholder id=" + msgObj.id + " peer=" + peer);
                    return;
                }
                com.haligali.messenger.util.DiagLog.i("OMEMO", "skip already-stored id=" + msgObj.id + " peer=" + peer);
                return;
            }
            boolean isMedia = com.haligali.messenger.util.MediaStore.isMediaBody(body);
            if (isMedia) {
                com.haligali.messenger.util.MediaStore.applyMediaBody(msgObj, body);
                if (msgObj.text == null || msgObj.text.isEmpty()) {
                    msgObj.text = com.haligali.messenger.util.MediaStore.displayLabel(msgObj);
                }
            }
            boolean added = com.haligali.messenger.data.ChatStore.addMessage(msgObj);
            if (added) {
                if (isMedia) {
                    com.haligali.messenger.util.MediaStore.downloadMediaAsync(ctx, msgObj);
                }
                emitMessage(msgObj);
                if (!outgoing) com.haligali.messenger.util.Notifier.show(ctx, peer, msgObj.text);
            } else if (isMedia) {
                com.haligali.messenger.util.MediaStore.repairMediaAsync(ctx, peer, msgObj);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("OMEMO", "omemo receive failed: " + t);
        }
    }

    /**
     * Decrypt an archived (MAM) OMEMO post of a group/channel room. The sender's
     * bare JID is taken from the room occupant list (the room must be
     * non-anonymous), exactly like Smack's live OMEMO listener does.
     * Returns null when decryption is not possible right now.
     */
    String decryptArchivedMucOmemo(String roomJid, Message stanza) {
        try {
            com.haligali.messenger.util.OmemoSupport omemo = com.haligali.messenger.util.OmemoSupport.get();
            org.jivesoftware.smackx.omemo.OmemoManager mgr = omemo.manager();
            if (mgr == null) return null;
            org.jivesoftware.smackx.omemo.element.OmemoElement el =
                    com.haligali.messenger.util.OmemoSupport.omemoElement(stanza);
            if (el == null) return null;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucManager.mucFor(roomJid);
            if (muc == null) return null;
            org.jxmpp.jid.EntityFullJid occJid = stanza.getFrom() != null
                    ? stanza.getFrom().asEntityFullJidIfPossible() : null;
            org.jivesoftware.smackx.muc.Occupant occ = occJid != null ? muc.getOccupant(occJid) : null;
            org.jxmpp.jid.Jid real = occ != null ? occ.getJid() : null;
            if (real == null || real.asBareJid() == null) {
                com.haligali.messenger.util.DiagLog.w("Omemo",
                        "archived muc decrypt: no real sender JID room=" + roomJid
                                + " from=" + stanza.getFrom());
                return null;
            }
            org.jivesoftware.smackx.omemo.OmemoMessage.Received r;
            // The same room post can arrive live (through Smack's MUC listener)
            // and again from MAM. Its message key is single-use, so a second
            // decrypt can only fail; skip it instead of logging a fake error.
            com.haligali.messenger.util.OmemoDecryptLedger ledger = omemo.decryptLedger();
            String ledgerKey = com.haligali.messenger.util.OmemoDecryptLedger.key(
                    stanza.getFrom() != null ? stanza.getFrom().asBareJid().toString() : roomJid,
                    stanza.getStanzaId());
            if (!ledger.begin(ledgerKey)) {
                com.haligali.messenger.util.DiagLog.i("Omemo",
                        "archived muc post already decrypted room=" + roomJid
                                + " id=" + stanza.getStanzaId());
                return null;
            }
            try {
                synchronized (mgr) {
                    r = mgr.decrypt(real.asBareJid(), el);
                }
            } catch (Throwable decryptFailure) {
                ledger.endFailed(ledgerKey);
                throw decryptFailure;
            }
            if (r == null) {
                ledger.endConsumed(ledgerKey);
                return null;
            }
            if (!omemo.verifySender(r)) {
                ledger.endConsumed(ledgerKey);
                return null;
            }
            if (r.isKeyTransportMessage()) {
                ledger.endConsumed(ledgerKey);
                return null;
            }
            String text = r.getBody();
            if (text == null || text.isEmpty()) {
                ledger.endConsumed(ledgerKey);
                return null;
            }
            ledger.endDelivered(ledgerKey);
            com.haligali.messenger.util.Metrics.omemoDecryptOk();
            return text;
        } catch (Throwable t) {
            com.haligali.messenger.util.Metrics.omemoDecryptFail(roomJid, String.valueOf(t));
            com.haligali.messenger.util.DiagLog.w("Omemo",
                    "archived muc decrypt failed room=" + roomJid, t);
            return null;
        }
    }

    /** Decrypted OMEMO post arriving through a channel (MUC) room. */
    void handleChannelOmemoReceived(org.jivesoftware.smackx.muc.MultiUserChat muc,
                                            org.jivesoftware.smack.packet.Stanza stanza, String body) {
        try {
            if (muc == null || body == null || body.isEmpty()) return;
            String room = muc.getRoom().toString();
            ChatStore.init(ctx);
            if (com.haligali.messenger.util.DeletedChatsStore.isDeleted(ctx, room)) return;
            ChatStore.ensureThread(room, null);
            try {
                com.haligali.messenger.model.ChatType rt = ChatStore.typeOf(room);
                if (rt != com.haligali.messenger.model.ChatType.CHANNEL
                        && rt != com.haligali.messenger.model.ChatType.GROUP) {
                    final String rj = room;
                    new Thread(() -> {
                        try {
                            com.haligali.messenger.model.ChatType detected = detectRoomType(rj);
                            ChatStore.setType(rj, detected);
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("MUC",
                                    "room type detect failed room=" + rj + ": " + t);
                        }
                    }, "room-type-detect-omemo").start();
                }
            } catch (Throwable ignored) {}
            String sid = null;
            if (stanza instanceof Message) sid = ((Message) stanza).getStanzaId();
            if (sid != null && !sid.isEmpty() && ChatStore.isDeletedId(sid)) return;
            if (sid != null && !sid.isEmpty() && ChatStore.hasMessage(room, sid)) {
                // A placeholder may have been stored by the plain MUC path
                // before this OMEMO listener fired. Replace it with the real text
                // instead of dropping the decrypted copy as a duplicate id.
                Msg existing = ChatStore.getMessage(room, sid);
                if (existing != null && isHealableOmemoPlaceholder(existing.text)) {
                    ChatStore.healMessageText(room, sid, body);
                    com.haligali.messenger.util.DiagLog.i("OMEMO",
                            "healed room omemo placeholder room=" + room + " id=" + sid);
                    if (ctx != null) com.haligali.messenger.util.ChannelSettings.setEncrypted(ctx, room, true);
                }
                return;
            }
            if (body.startsWith(EDIT_PREFIX) || body.startsWith(DEL_PREFIX)
                    || body.startsWith(REACT_PREFIX) || body.startsWith(REPOST_PREFIX)
                    || body.startsWith(VOTE_PREFIX) || body.startsWith(VIEW_PREFIX)
                    || isClearControlBody(body) || body.startsWith(COMMENTCFG_PREFIX)) {
                // Room controls are not supported over OMEMO posts; never
                // store the raw payload as a channel post.
                com.haligali.messenger.util.DiagLog.i("OMEMO", "swallowed room control via omemo room=" + room);
                return;
            }
            Msg m = new Msg(room, stanza instanceof Message
                    && isOwnMucMessage(muc, (Message) stanza), body, true);
            m.id = sid;
            m.timestamp = System.currentTimeMillis();
            try {
                if (stanza instanceof Message) {
                    org.jivesoftware.smack.packet.Message mm = (org.jivesoftware.smack.packet.Message) stanza;
                    if (mm.getFrom() != null) {
                        String _fs = mm.getFrom().toString();
                        int _slash = _fs.indexOf('/');
                        if (_slash >= 0 && _slash + 1 < _fs.length()) m.author = _fs.substring(_slash + 1);
                    }
                    try {
                        for (org.jivesoftware.smack.packet.XmlElement _e : mm.getExtensions()) {
                            if ("silent".equals(_e.getElementName()) && "urn:haligali:channel:0".equals(_e.getNamespace())) { m.silent = true; break; }
                        }
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
            if (stanza instanceof Message) {
                m.expiresAt = expiryOf((Message) stanza);
            }
            if (m.expiresAt <= 0L) m.expiresAt = messageExpiry(room, m.timestamp);
            boolean mucMedia = com.haligali.messenger.util.MediaStore.isMediaBody(body);
            if (mucMedia) {
                com.haligali.messenger.util.MediaStore.applyMediaBody(m, body);
                if (m.text == null || m.text.isEmpty()) m.text = com.haligali.messenger.util.MediaStore.displayLabel(m);
            }
            boolean added = ChatStore.addMessage(m);
            if (added) {
                if (ctx != null) com.haligali.messenger.util.ChannelSettings.setEncrypted(ctx, room, true);
                if (mucMedia) {
                    com.haligali.messenger.util.MediaStore.downloadMediaAsync(ctx, m);
                }
                emitMessage(m);
                if (m.silent) com.haligali.messenger.util.Notifier.show(ctx, room, body, true);
                else com.haligali.messenger.util.Notifier.show(ctx, room, body);
                scheduleAutoDelete(room, m.id, m.expiresAt);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("OMEMO", "muc receive failed: " + t);
        }
    }

    /** True if OMEMO is active AND the contact is OMEMO-capable. */
    public boolean isOmemoActiveFor(@NonNull String peerBare) {
        return com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(bare(peerBare));
    }

    /** Own OMEMO fingerprint for display/verification. */
    @Nullable public String omemoFingerprint() { return com.haligali.messenger.util.OmemoSupport.get().ownFingerprint(); }

    /** Peer OMEMO devices with verification state (network work: call off the main thread). */
    @Nullable public java.util.List<com.haligali.messenger.util.OmemoTrustStore.PeerDevice> omemoPeerKeys(@NonNull String peerBare) {
        return com.haligali.messenger.util.OmemoSupport.get().peerKeys(bare(peerBare));
    }

    public boolean isOmemoAvailable() { return com.haligali.messenger.util.OmemoSupport.get().isAvailable(); }

    // ---------------- profile avatars (XEP-0054 vCard-temp) ----------------

    /** Publish our locally stored profile photo to the server so contacts can fetch it. */
    public void publishAvatar() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                byte[] img = com.haligali.messenger.util.ProfilePhoto.readBytes(ctx);
                org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                        org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
                org.jxmpp.jid.EntityBareJid selfJid = JidCreate.entityBareFrom(ownBareJid());
                org.jivesoftware.smackx.vcardtemp.packet.VCard vc = vm.loadVCard(selfJid);
                // Photo privacy / explicit removal: the server copy must go
                // and stay gone. Hiding keeps the local file (re-enabling
                // republishes it); explicit removal sets the ProfilePhoto
                // tombstone, which lands here too.
                if (com.haligali.messenger.util.PrivacyPrefs.isPhotoHidden(ctx)
                        || com.haligali.messenger.util.ProfilePhoto.isRemoved(ctx)) {
                    removeServerAvatar(vm, selfJid, vc);
                    // Even when photo is hidden/removed, keep bio published.
                    publishOwnProfileBioInternal(vm, selfJid);
                    return;
                }
                if (img == null || img.length == 0) {
                    // No local photo on this install (fresh install, lost pref,
                    // cleared data). NEVER delete the server copy: missing local
                    // bytes are not intent to remove — explicit removal is the
                    // tombstone branch above. Self-heal instead: pull the server
                    // avatar down locally.
                    if (vc != null && vc.getAvatar() != null && vc.getAvatar().length > 0) {
                        com.haligali.messenger.util.ProfilePhoto.saveBytes(ctx, vc.getAvatar());
                        com.haligali.messenger.util.DiagLog.i("AVATAR",
                                "restored own avatar from server bytes=" + vc.getAvatar().length);
                    } else {
                        com.haligali.messenger.util.DiagLog.i("AVATAR", "no local or server avatar");
                    }
                    publishOwnProfileBioInternal(vm, selfJid);
                    return;
                }
                if (vc == null) vc = new org.jivesoftware.smackx.vcardtemp.packet.VCard();
                vc.setAvatar(img, com.haligali.messenger.util.AvatarStore.isGifBytes(img)
                        ? "image/gif" : "image/jpeg");
                applyOwnProfileFields(vc);
                vm.saveVCard(vc);
                com.haligali.messenger.util.DiagLog.i("AVATAR", "published own avatar bytes=" + img.length);
                // Verify the server actually kept it (diagnostics for "photo lost").
                try {
                    org.jivesoftware.smackx.vcardtemp.packet.VCard check = vm.loadVCard(selfJid);
                    byte[] back = check == null ? null : check.getAvatar();
                    com.haligali.messenger.util.DiagLog.i("AVATAR",
                            "publish verify serverBytes=" + (back == null ? -1 : back.length));
                } catch (Throwable ignored) {}
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("AVATAR", "publish failed: " + t);
            }
        }, "avatar-publish").start();
    }

    /** Publish own bio/about to vCard NOTE (without touching photo). */
    public void publishOwnProfileBio() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                        org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
                org.jxmpp.jid.EntityBareJid selfJid = JidCreate.entityBareFrom(ownBareJid());
                publishOwnProfileBioInternal(vm, selfJid);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("PROFILE", "publish bio failed: " + t);
            }
        }, "profile-bio-publish").start();
    }

    private void publishOwnProfileBioInternal(org.jivesoftware.smackx.vcardtemp.VCardManager vm,
                                              org.jxmpp.jid.EntityBareJid selfJid) {
        try {
            org.jivesoftware.smackx.vcardtemp.packet.VCard vc = vm.loadVCard(selfJid);
            if (vc == null) vc = new org.jivesoftware.smackx.vcardtemp.packet.VCard();
            applyOwnProfileFields(vc);
            // Do not erase an existing server avatar when only bio changes.
            vm.saveVCard(vc);
            com.haligali.messenger.util.DiagLog.i("PROFILE", "published own profile bio");
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("PROFILE", "publish bio internal failed: " + t);
        }
    }

    /**
     * Restore the own display name from the server vCard after login when
     * local preferences are missing (fresh install / update that lost data).
     * Safe to call on every successful login.
     */
    public void restoreOwnDisplayNameFromServer() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated() || ctx == null) return;
        String own = ownBareJid();
        if (own == null || own.isEmpty()) return;
        com.haligali.messenger.util.ProfileNameStore.setSelfJid(own);
        String local = com.haligali.messenger.util.ProfilePrefs.displayName(ctx);
        if (local != null && !local.trim().isEmpty()) {
            com.haligali.messenger.util.ProfileNameStore.setSelfName(local);
            return;
        }
        try {
            org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                    org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
            org.jxmpp.jid.EntityBareJid selfJid = JidCreate.entityBareFrom(own);
            org.jivesoftware.smackx.vcardtemp.packet.VCard vc = vm.loadVCard(selfJid);
            String serverName = vc == null ? "" : com.haligali.messenger.util.ProfileNameStore
                    .pickServerName(vc.getField("FN"), vc.getNickName());
            String ownLocal = localpart(own, domain);
            if (com.haligali.messenger.util.ProfileNameStore.shouldPersistServerName(
                    local, serverName, ownLocal)) {
                com.haligali.messenger.util.ProfilePrefs.setDisplayName(ctx, serverName);
                com.haligali.messenger.util.ProfileNameStore.setSelfJid(own);
                com.haligali.messenger.util.DiagLog.i("PROFILE",
                        "restored own display name from server vcard");
            } else {
                com.haligali.messenger.util.DiagLog.i("PROFILE",
                        "no custom own display name on server to restore");
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("PROFILE",
                    "restore own display name failed: " + t);
        }
    }

    private void applyOwnProfileFields(org.jivesoftware.smackx.vcardtemp.packet.VCard vc) {
        if (vc == null || ctx == null) return;
        try {
            String about = com.haligali.messenger.util.ProfilePrefs.about(ctx);
            // Smack VCard-temp: NOTE is the standard bio/description field.
            vc.setField("NOTE", about == null ? "" : about.trim());
            // User-editable display name. Keep an existing custom server name
            // when local prefs are empty (fresh install/update) instead of
            // overwriting it with the localpart fallback.
            String own = ownBareJid();
            String local = com.haligali.messenger.util.ProfilePrefs.displayName(ctx);
            String serverName = com.haligali.messenger.util.ProfileNameStore.pickServerName(
                    vc.getField("FN"), vc.getNickName());
            String ownLocal = localpart(own, domain);
            String nick = com.haligali.messenger.util.ProfileNameStore.effectiveOwnName(
                    local, serverName, ownLocal);
            if (com.haligali.messenger.util.ProfileNameStore.shouldPersistServerName(
                    local, serverName, ownLocal)) {
                com.haligali.messenger.util.ProfilePrefs.setDisplayName(ctx, serverName);
                com.haligali.messenger.util.ProfileNameStore.setSelfJid(own);
                com.haligali.messenger.util.DiagLog.i("PROFILE",
                        "adopted own display name from server vcard");
            }
            vc.setNickName(nick);
            vc.setField("FN", nick);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("PROFILE", "applyOwnProfileFields failed: " + t);
        }
    }

    /** Remove the PHOTO element from our server vCard (explicit removal / hidden audience). */
    private static void removeServerAvatar(org.jivesoftware.smackx.vcardtemp.VCardManager vm,
                                           org.jxmpp.jid.EntityBareJid selfJid,
                                           org.jivesoftware.smackx.vcardtemp.packet.VCard vc) {
        try {
            if (vc == null) vc = vm.loadVCard(selfJid);
            if (vc != null && vc.getAvatar() != null && vc.getAvatar().length > 0) {
                vc.removeAvatar();
                vm.saveVCard(vc);
                com.haligali.messenger.util.DiagLog.i("AVATAR", "removed server avatar");
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("AVATAR", "remove server avatar failed: " + t);
        }
    }

    /** Immediately clear the published avatar (photo removal / audience=Nobody). */
    public void clearPublishedAvatar() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                        org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
                org.jxmpp.jid.EntityBareJid selfJid = JidCreate.entityBareFrom(ownBareJid());
                removeServerAvatar(vm, selfJid, null);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("AVATAR", "clear published failed: " + t);
            }
        }, "avatar-clear").start();
    }

    /**
     * Apply the online-visibility pref now: "Никто" sends an unavailable
     * presence broadcast (we stay connected and keep receiving messages,
     * contacts simply see us offline), "Все" re-announces availability.
     * Called from the profile-settings toggle and on every authenticated().
     */
    public void applyOnlinePrivacy() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        try {
            boolean hidden = ctx != null && com.haligali.messenger.util.PrivacyPrefs.isOnlineHidden(ctx);
            org.jivesoftware.smack.packet.PresenceBuilder pb =
                    org.jivesoftware.smack.packet.PresenceBuilder.buildPresence()
                    .ofType(hidden
                            ? org.jivesoftware.smack.packet.Presence.Type.unavailable
                            : org.jivesoftware.smack.packet.Presence.Type.available);
            // Custom status (e.g. «на связи») travels as standard XMPP presence
            // <status>, so contacts with Hydra see it in the chat header.
            String custom = ctx != null ? com.haligali.messenger.util.ProfilePrefs.status(ctx) : "";
            if (!hidden && custom != null && !custom.isEmpty()) pb.setStatus(custom);
            c.sendStanza(pb.build());
            // Own presence never comes back through presenceListener (it is
            // filtered as self), so mirror our announced state locally: the
            // profile card otherwise reads a missing status and shows offline.
            String self = ownBareJid();
            if (self != null && !self.isEmpty()) {
                com.haligali.messenger.data.ChatStore.setStatus(self,
                        hidden ? com.haligali.messenger.data.ChatStore.STATUS_OFFLINE
                                : com.haligali.messenger.data.ChatStore.STATUS_ONLINE);
                try {
                    com.haligali.messenger.data.ChatStore.setCustomStatus(self,
                            hidden || custom == null ? "" : custom);
                } catch (Exception ignored) {}
            }
            com.haligali.messenger.util.DiagLog.i("PRESENCE", "online visibility applied hidden=" + hidden);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("PRESENCE", "online visibility failed: " + t);
        }
    }

    // ---------------- blocking (XEP-0191, ejabberd mod_blocking) ----------------

    public boolean isBlockedPeer(@NonNull String jid) {
        return ctx != null && com.haligali.messenger.util.BlockedStore.isBlocked(ctx, jid);
    }

    /** Refresh the local block cache from the server list (source of truth). */
    public void refreshBlockList() {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                org.jivesoftware.smackx.blocking.BlockingCommandManager mgr =
                        org.jivesoftware.smackx.blocking.BlockingCommandManager.getInstanceFor(c);
                java.util.List<org.jxmpp.jid.Jid> list = mgr.getBlockList();
                java.util.Set<String> clean = new java.util.HashSet<>();
                if (list != null) for (org.jxmpp.jid.Jid j : list) clean.add(bare(j.toString()));
                com.haligali.messenger.util.BlockedStore.replaceAll(ctx, clean);
                com.haligali.messenger.util.DiagLog.i("BLOCK", "block list synced size=" + clean.size());
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("BLOCK", "block list sync failed: " + t);
            }
        }, "blocklist-sync").start();
    }

    public void blockContact(@Nullable String jid) {
        final String b = bare(jid == null ? "" : jid);
        if (b.isEmpty()) return;
        // Optimistic local add: incoming filtering works instantly; the
        // server IQ below is what makes the block account-wide.
        com.haligali.messenger.util.BlockedStore.add(ctx, b);
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                java.util.List<org.jxmpp.jid.Jid> targets = new java.util.ArrayList<>();
                targets.add(JidCreate.entityBareFrom(b));
                org.jivesoftware.smackx.blocking.BlockingCommandManager.getInstanceFor(c).blockContacts(targets);
                com.haligali.messenger.util.DiagLog.i("BLOCK", "blocked " + b);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("BLOCK", "block failed " + b + ": " + t);
            }
        }, "block-contact").start();
    }

    public void unblockContact(@Nullable String jid) {
        final String b = bare(jid == null ? "" : jid);
        if (b.isEmpty()) return;
        com.haligali.messenger.util.BlockedStore.remove(ctx, b);
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        new Thread(() -> {
            try {
                java.util.List<org.jxmpp.jid.Jid> targets = new java.util.ArrayList<>();
                targets.add(JidCreate.entityBareFrom(b));
                org.jivesoftware.smackx.blocking.BlockingCommandManager.getInstanceFor(c).unblockContacts(targets);
                com.haligali.messenger.util.DiagLog.i("BLOCK", "unblocked " + b);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("BLOCK", "unblock failed " + b + ": " + t);
            }
        }, "unblock-contact").start();
    }

    /** Refresh avatars of all known contacts from vCard-temp (background). */
    void refreshContactAvatars() {
        new Thread(() -> {
            try {
                for (com.haligali.messenger.model.Conversation c
                        : com.haligali.messenger.data.ChatStore.conversations()) {
                    if (c.peer == null || c.isShop) continue;
                    fetchAvatar(c.peer);
                }
            } catch (Throwable ignored) {}
        }, "avatar-refresh").start();
    }

    /** Fetch a contact's avatar from vCard-temp and cache it locally. */
    public void fetchAvatar(@Nullable String peerBare) {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated() || peerBare == null) return;
        // MUC rooms are not users: they have no vCard avatar (fetching one only
        // logged item-not-found errors and risked cache collisions by localpart).
        if (bare(peerBare).contains("@conference.")) return;
        new Thread(() -> {
            try {
                org.jxmpp.jid.EntityBareJid jid = JidCreate.entityBareFrom(bare(peerBare));
                org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                        org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
                org.jivesoftware.smackx.vcardtemp.packet.VCard vc = vm.loadVCard(jid);
                if (vc == null) return;
                // Cache public bio (NOTE). Phone is never published/read from vCard.
                try {
                    String note = vc.getField("NOTE");
                    if (note == null) note = vc.getField("DESC");
                    String oldBio = com.haligali.messenger.util.ProfileBioStore.get(ctx, peerBare);
                    com.haligali.messenger.util.ProfileBioStore.put(ctx, peerBare, note);
                    String newBio = com.haligali.messenger.util.ProfileBioStore.get(ctx, peerBare);
                    boolean changed = !(oldBio == null ? "" : oldBio).equals(newBio == null ? "" : newBio);
                    // Cache public display name (FN preferred, then NICKNAME).
                    String fn = vc.getField("FN");
                    if (fn == null || fn.trim().isEmpty()) fn = vc.getNickName();
                    String shownName = com.haligali.messenger.util.ProfileNameStore.clean(fn);
                    if (!shownName.isEmpty()) {
                        String oldName = com.haligali.messenger.util.ProfileNameStore.get(ctx, peerBare);
                        if (!shownName.equals(oldName)) {
                            com.haligali.messenger.util.ProfileNameStore.put(ctx, peerBare, shownName);
                            changed = true;
                        }
                    }
                    if (changed) nudgeRebind(peerBare);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("PROFILE", "bio parse failed for " + peerBare, t);
                }
                byte[] img = vc.getAvatar();
                if (img != null && img.length > 0) {
                    byte[] old = com.haligali.messenger.util.AvatarStore.loadBytes(ctx, peerBare);
                    boolean changed = old == null || !java.util.Arrays.equals(old, img);
                    if (changed) {
                        com.haligali.messenger.util.AvatarStore.save(ctx, peerBare, img);
                        com.haligali.messenger.util.DiagLog.i("AVATAR", "cached from " + peerBare + " bytes=" + img.length);
                    }
                    // Nudge store listeners so chat/catalog rows rebind and show the photo.
                    if (changed) nudgeRebind(peerBare);
                } else {
                    // No server photo: drop any stale cached image (e.g. left from
                    // an old install's server vCard) so contacts show initials.
                    boolean hadCached = com.haligali.messenger.util.AvatarStore.lastModified(ctx, peerBare) > 0;
                    com.haligali.messenger.util.AvatarStore.delete(ctx, peerBare);
                    com.haligali.messenger.util.DiagLog.i("AVATAR", "no server avatar for " + peerBare + ", cleared stale cache");
                    if (hadCached) {
                        nudgeRebind(peerBare);
                    }
                }
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("AVATAR", "fetch failed for " + peerBare + ": " + t);
            }
        }, "avatar-fetch").start();
    }

    /**
     * Re-emit an unchanged status so store listeners rebind a row whose
     * avatar was just written to or cleared from the cache. Cosmetic only.
     */
    private static void nudgeRebind(String peer) {
        try {
            com.haligali.messenger.data.ChatStore.setStatus(
                    peer, com.haligali.messenger.data.ChatStore.getStatus(peer));
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("AVATAR",
                    "rebind nudge failed peer=" + peer + ": " + t);
        }
    }

    // ---------------- room photos (MUC room vCard, XEP-0486 profile) ----------------

    /**
     * True when the local cache lacks the server room photo, or the cached
     * copy was never synced from the server (marker "vcard").
     */
    public boolean roomPhotoNeedsSync(@Nullable String roomJid) {
        if (roomJid == null || ctx == null) return true;
        try {
            String marker = com.haligali.messenger.util.ChannelSettings.avatar(ctx, roomJid);
            if (!"vcard".equals(marker)) return true;
            return com.haligali.messenger.util.AvatarStore.load(ctx, roomJid) == null;
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Fetch a room's server photo (vCard-temp addressed to the room JID) into
     * the local avatar cache. ejabberd stores it and lets anyone read it;
     * only the room owner may set it (see publishRoomAvatar).
     */
    public void fetchRoomAvatar(@Nullable String roomJid) {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated() || roomJid == null) return;
        // Refresh on every join/settings/catalog open, but not more than once
        // per minute: a room owner may change the photo from another device
        // and the cached copy must not stay stale forever.
        long nowMs = System.currentTimeMillis();
        Long lastFetch = ROOM_AVATAR_LAST_FETCH.get(roomJid);
        if (lastFetch != null && nowMs - lastFetch < 60L * 1000L) return;
        boolean added;
        synchronized (ROOM_AVATAR_INFLIGHT) { added = ROOM_AVATAR_INFLIGHT.add(roomJid); }
        if (!added) return;
        final String room = roomJid;
        new Thread(() -> {
            try {
                if (ctx == null) return;
                org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                        org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
                org.jxmpp.jid.EntityBareJid jid = JidCreate.entityBareFrom(bare(room));
                org.jivesoftware.smackx.vcardtemp.packet.VCard vc = null;
                try { vc = vm.loadVCard(jid); } catch (Throwable ignored) {}
                byte[] img = vc == null ? null : vc.getAvatar();
                if (img != null && img.length > 0) {
                    byte[] old = com.haligali.messenger.util.AvatarStore.loadBytes(ctx, room);
                    boolean changed = old == null || !java.util.Arrays.equals(old, img);
                    if (changed) {
                        com.haligali.messenger.util.AvatarStore.save(ctx, room, img);
                        com.haligali.messenger.util.DiagLog.i("AVATAR",
                                "room photo cached room=" + room + " bytes=" + img.length);
                    }
                    com.haligali.messenger.util.ChannelSettings.setAvatar(ctx, room, "vcard");
                    ROOM_AVATAR_MISS.remove(room);
                    if (changed) nudgeRebind(room);
                } else {
                    ROOM_AVATAR_MISS.put(room, System.currentTimeMillis());
                    // Server copy removed by the owner: drop our synced cache.
                    if ("vcard".equals(com.haligali.messenger.util.ChannelSettings.avatar(ctx, room))) {
                        com.haligali.messenger.util.AvatarStore.delete(ctx, room);
                        com.haligali.messenger.util.ChannelSettings.setAvatar(ctx, room, "");
                        nudgeRebind(room);
                    }
                }
            } catch (Throwable t) {
                ROOM_AVATAR_MISS.put(room, System.currentTimeMillis());
                com.haligali.messenger.util.DiagLog.w("AVATAR", "room photo fetch failed " + room + ": " + t);
            } finally {
                ROOM_AVATAR_LAST_FETCH.put(room, System.currentTimeMillis());
                ROOM_AVATAR_INFLIGHT.remove(room);
            }
        }, "room-avatar-fetch").start();
    }

    /** Publish (or, with an empty VCard, clear) the room photo. Owner-only server-side. */
    private boolean sendRoomVCard(String roomJid, byte[] jpeg) {
        if (roomJid == null || conn == null) return false;
        connectionManager.ensureConnectedQuietly();
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return false;
        try {
            org.jivesoftware.smackx.vcardtemp.packet.VCard vc =
                    new org.jivesoftware.smackx.vcardtemp.packet.VCard();
            if (jpeg != null && jpeg.length > 0) {
                vc.setAvatar(jpeg, com.haligali.messenger.util.AvatarStore.isGifBytes(jpeg)
                        ? "image/gif" : "image/jpeg");
            }
            // VCard is itself an IQ stanza; address it to the room bare JID.
            vc.setType(org.jivesoftware.smack.packet.IQ.Type.set);
            vc.setTo(JidCreate.entityBareFrom(bare(roomJid)));
            org.jivesoftware.smack.StanzaCollector collector = c.createStanzaCollectorAndSend(vc);
            org.jivesoftware.smack.packet.IQ resp = collector.nextResultOrThrow(15000L);
            boolean ok = resp != null && resp.getType() == org.jivesoftware.smack.packet.IQ.Type.result;
            com.haligali.messenger.util.DiagLog.i("AVATAR",
                    "room photo publish room=" + roomJid + " ok=" + ok
                            + " bytes=" + (jpeg == null ? -1 : jpeg.length));
            return ok;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("AVATAR",
                    "room photo publish failed room=" + roomJid + ": " + t);
            return false;
        }
    }

    /** Set the room photo on the server (room owner only). Blocking; call off the UI thread. */
    public boolean publishRoomAvatar(@NonNull String roomJid, byte[] jpeg) {
        if (jpeg == null || jpeg.length == 0) return false;
        return sendRoomVCard(roomJid, jpeg);
    }

    /** Remove the room photo on the server (room owner only). Blocking; call off the UI thread. */
    public boolean removeRoomAvatar(@NonNull String roomJid) {
        return sendRoomVCard(roomJid, null);
    }

    public void disconnectQuietly() {
        connectionManager.disconnectQuietly();
    }

    /**
     * Send a friend request: an XMPP presence subscription to the bare JID.
     * It stays pending until the other side answers it (see the presence
     * listener and acceptFriend); only then does the contact become a friend.
     */
    public void requestFriend(@NonNull String jid) {
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_err_no_connection_short));
                return;
            }
            String normalized = normalizeJid(jid);
            if (normalized == null || normalized.isEmpty()) return;
            Jid to = JidCreate.bareFrom(normalized);
            Presence sub = org.jivesoftware.smack.packet.PresenceBuilder.buildPresence()
                    .ofType(Presence.Type.subscribe)
                    .to(to)
                    .build();
            c.sendStanza(sub);
            // Both sides may have asked at the same time: that already is a friendship.
            if (com.haligali.messenger.util.FriendsStore.hasIncoming(ctx, to.toString())) {
                acceptFriend(to.toString());
                return;
            }
            // Pending until the other side approves; see acceptFriend/presence listener.
            com.haligali.messenger.util.FriendsStore.addOutgoing(ctx, to.toString());
            com.haligali.messenger.util.DiagLog.i("FRIEND", "request sent to " + to);
            emitSocialChanged();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("FRIEND", "request failed: " + t);
            emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_err_request_send, describe(t)));
        }
    }

    /**
     * Accept an incoming friend request: approve presence both ways, remember the
     * contact and drop the pending entry. Safe to call when there was no request.
     */
    public boolean acceptFriend(@NonNull String jid) {
        String normalized = normalizeJid(jid);
        if (normalized == null || normalized.isEmpty()) return false;
        org.jxmpp.jid.Jid to;
        try {
            to = JidCreate.bareFrom(normalized);
        } catch (Throwable t) {
            return false;
        }
        sendPresenceSafely(conn, to, org.jivesoftware.smack.packet.Presence.Type.subscribed);
        sendPresenceSafely(conn, to, org.jivesoftware.smack.packet.Presence.Type.subscribe);
        com.haligali.messenger.util.FriendsStore.add(ctx, to.toString());
        com.haligali.messenger.util.FriendsStore.removeIncoming(ctx, to.toString());
        com.haligali.messenger.util.FriendsStore.removeOutgoing(ctx, to.toString());
        // Announce our key so the new friend can immediately send encrypted messages.
        announceKey(to.toString(), true);
        com.haligali.messenger.util.DiagLog.i("FRIEND", "accepted request from " + to);
        emitSocialChanged();
        return true;
    }

    /** Decline an incoming friend request; the sender is simply told "no". */
    public boolean declineFriend(@NonNull String jid) {
        String normalized = normalizeJid(jid);
        if (normalized == null || normalized.isEmpty()) return false;
        org.jxmpp.jid.Jid to;
        try {
            to = JidCreate.bareFrom(normalized);
        } catch (Throwable t) {
            return false;
        }
        sendPresenceSafely(conn, to, org.jivesoftware.smack.packet.Presence.Type.unsubscribed);
        com.haligali.messenger.util.FriendsStore.removeIncoming(ctx, to.toString());
        emitSocialChanged();
        return true;
    }

    private void sendPresenceSafely(AbstractXMPPConnection c, org.jxmpp.jid.Jid to,
                                    org.jivesoftware.smack.packet.Presence.Type type) {
        try {
            if (c == null || to == null || !c.isConnected() || !c.isAuthenticated()) return;
            c.sendStanza(org.jivesoftware.smack.packet.PresenceBuilder.buildPresence()
                    .ofType(type)
                    .to(to)
                    .build());
        } catch (Throwable t) {
            // The roster already dropped the subscription locally; if the
            // stanza never leaves, the peer keeps sending presence to us.
            com.haligali.messenger.util.DiagLog.w("ROSTER", "presence " + type + " to " + to + " failed: " + t);
        }
    }

    // ---------------- messaging ----------------

    /** Listener for room occupancy changes (someone joined/left a MUC). */
    public interface RoomOccupantListener {
        void onRoomOccupantLeft(String roomJid, String nick);
    }

    private final java.util.Set<RoomOccupantListener> roomOccupantListeners =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    public void addRoomOccupantListener(@Nullable RoomOccupantListener l) {
        if (l != null) roomOccupantListeners.add(l);
    }

    public void removeRoomOccupantListener(@Nullable RoomOccupantListener l) {
        if (l != null) roomOccupantListeners.remove(l);
    }

    void fireRoomOccupantLeft(String roomJid, String nick) {
        for (RoomOccupantListener l : roomOccupantListeners) {
            try { l.onRoomOccupantLeft(roomJid, nick); } catch (Throwable ignored) {}
        }
    }

    StanzaListener messageListener = new StanzaListener() {
        @Override public void processStanza(Stanza stanza) {
            // Listener callbacks from an old connection may still be queued
            // after logout/account switch; conn is null until the new login.
            AbstractXMPPConnection current = conn;
            if (current == null || !current.isAuthenticated()) return;
            try {
                handleIncoming(stanza);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "incoming stanza handling failed: " + t);
            }
        }
    };

    final StanzaListener presenceListener = stanza -> {
        try {
            if (!(stanza instanceof org.jivesoftware.smack.packet.Presence)) return;
            org.jivesoftware.smack.packet.Presence p = (org.jivesoftware.smack.packet.Presence) stanza;
            org.jxmpp.jid.Jid from = p.getFrom();
            if (from == null) return;
            String fromBare = bare(from.toString());
            String self = ownBareJid();
            if (fromBare == null || fromBare.isEmpty()) return;
            if (self != null && fromBare.equalsIgnoreCase(self)) {
                // Keep our own mirrored status in sync with the server echo
                // (e.g. after another client changes it), but skip friend
                // request handling for ourselves.
                try {
                    String t = p.getType() == null ? null : p.getType().name();
                    String md = p.getMode() == null ? null : p.getMode().name();
                    String st = com.haligali.messenger.util.PresenceRosterHelper.statusForPresence(t, md);
                    if (st != null) {
                        com.haligali.messenger.data.ChatStore.setStatus(fromBare, st);
                        com.haligali.messenger.data.ChatStore.setCustomStatus(fromBare, p.getStatus());
                    }
                } catch (Exception ignored) {}
                return;
            }

            // Friend-request flow: decision is pure (PresenceFriendFlow), side effects stay here
            // so order/logging remains explicit and behavior-preserving.
            com.haligali.messenger.util.PresenceFriendFlow.Event friendEvent = null;
            if (p.getType() == org.jivesoftware.smack.packet.Presence.Type.subscribe) {
                friendEvent = com.haligali.messenger.util.PresenceFriendFlow.Event.SUBSCRIBE;
            } else if (p.getType() == org.jivesoftware.smack.packet.Presence.Type.subscribed) {
                friendEvent = com.haligali.messenger.util.PresenceFriendFlow.Event.SUBSCRIBED;
            } else if (p.getType() == org.jivesoftware.smack.packet.Presence.Type.unsubscribed) {
                friendEvent = com.haligali.messenger.util.PresenceFriendFlow.Event.UNSUBSCRIBED;
            }
            if (friendEvent != null) {
                boolean alreadyFriends = friendEvent == com.haligali.messenger.util.PresenceFriendFlow.Event.SUBSCRIBE
                        && com.haligali.messenger.util.FriendsStore.isFriend(ctx, fromBare);
                boolean iAsked = friendEvent == com.haligali.messenger.util.PresenceFriendFlow.Event.SUBSCRIBE
                        && com.haligali.messenger.util.FriendsStore.hasOutgoing(ctx, fromBare);
                com.haligali.messenger.util.PresenceFriendFlow.Decision d =
                        com.haligali.messenger.util.PresenceFriendFlow.decide(friendEvent, alreadyFriends, iAsked);
                if (d.getSendSubscribedPresence()) {
                    sendPresenceSafely(conn, p.getFrom(),
                            org.jivesoftware.smack.packet.Presence.Type.subscribed);
                }
                if (d.getAddFriend()) com.haligali.messenger.util.FriendsStore.add(ctx, fromBare);
                if (d.getRemoveOutgoing()) com.haligali.messenger.util.FriendsStore.removeOutgoing(ctx, fromBare);
                if (d.getRemoveIncoming()) com.haligali.messenger.util.FriendsStore.removeIncoming(ctx, fromBare);
                if (d.getAddIncoming()) com.haligali.messenger.util.FriendsStore.addIncoming(ctx, fromBare);
                // Logging kept at call site (observability only), same branch meaning as before.
                if (d.getOutcome() == com.haligali.messenger.util.PresenceFriendFlow.Outcome.MUTUAL_SUBSCRIBE_ACCEPTED) {
                    com.haligali.messenger.util.DiagLog.i("FRIEND", "mutual subscription with " + fromBare);
                } else if (d.getOutcome() == com.haligali.messenger.util.PresenceFriendFlow.Outcome.INCOMING_REQUEST) {
                    com.haligali.messenger.util.DiagLog.i("FRIEND", "request received from " + fromBare);
                }
                if (d.getAnnounceKey()) {
                    // Announce our key so the peer can send encrypted messages immediately.
                    announceKey(fromBare, true);
                }
                if (d.getEmitSocialChanged()) emitSocialChanged();
                return;
            }

            // Pure status mapping seam (P2-X6): same result as legacy inline logic.
            String typeName = p.getType() == null ? null : p.getType().name();
            String modeName = p.getMode() == null ? null : p.getMode().name();
            String status = com.haligali.messenger.util.PresenceRosterHelper.statusForPresence(typeName, modeName);
            if (status == null) return; // subscribe/unsubscribe/error/probe/etc
            com.haligali.messenger.util.DiagLog.i("PRESENCE", "from=" + fromBare
                    + " resource=" + from.getResourceOrEmpty() + " status=" + status);
            com.haligali.messenger.data.ChatStore.setStatus(fromBare, status);
            try {
                com.haligali.messenger.data.ChatStore.setCustomStatus(fromBare, p.getStatus());
            } catch (Exception ignored) {}
            if (com.haligali.messenger.data.ChatStore.STATUS_OFFLINE.equals(status) && ctx != null) {
                com.haligali.messenger.util.LastSeenStore.markOffline(ctx, fromBare);
            }
        } catch (Throwable ignored) {}
    };

    /** Fired for every MUC invitation (XEP-0045); stored so the invitee can answer it. */
    final org.jivesoftware.smackx.muc.InvitationListener invitationListener =
            new org.jivesoftware.smackx.muc.InvitationListener() {
                @Override public void invitationReceived(
                        org.jivesoftware.smack.XMPPConnection connection,
                        org.jivesoftware.smackx.muc.MultiUserChat room,
                        org.jxmpp.jid.EntityJid inviter,
                        String reason, String password,
                        org.jivesoftware.smack.packet.Message message,
                        org.jivesoftware.smackx.muc.packet.MUCUser.Invite invitation) {
                    try {
                        if (room == null || room.getRoom() == null) return;
                        String roomJid = room.getRoom().toString();
                        String from = inviter == null ? "" : inviter.asBareJid().toString();
                        String channelName = XmppManager.displayName(roomJid);
                        String kind = "";
                        if (reason != null) {
                            String lower = reason.toLowerCase(java.util.Locale.ROOT);
                            if (lower.contains("hggroup") || lower.contains("group") || lower.contains("групп")) kind = "group";
                            else if (lower.contains("hgchannel") || lower.contains("channel") || lower.contains("канал")) kind = "channel";
                        }
                        com.haligali.messenger.util.ChannelInviteStore.add(
                                ctx, roomJid, from, channelName, kind);
                        // A new invitation clears any previous decline for this room.
                        com.haligali.messenger.util.ChannelInviteStore.clearDeclined(ctx, roomJid);
                        // The invitee sees an invitation notification, not a new post.
                        try {
                            com.haligali.messenger.util.Notifier.showRoomInvite(
                                    ctx, roomJid, from, channelName, kind);
                        } catch (Throwable ignored) {}
                        com.haligali.messenger.util.DiagLog.i("MUC",
                                "invitation from " + from + " to " + roomJid);
                        emitSocialChanged();
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("MUC", "invitation failed: " + t);
                    }
                }
            };

    /** Listens for server-sent headline events about room lifecycle (destroy, ban, settings). */
    final StanzaListener roomEventsListener = stanza -> {
        try {
            AbstractXMPPConnection current = conn;
            if (current == null || !current.isAuthenticated()) return;
            if (!(stanza instanceof org.jivesoftware.smack.packet.Message)) return;
            org.jivesoftware.smack.packet.Message msg = (org.jivesoftware.smack.packet.Message) stanza;
            if (msg.getType() != org.jivesoftware.smack.packet.Message.Type.headline) return;
            // Parsing extracted to RoomEventParser (behavior-preserving, P2-X2).
            com.haligali.messenger.util.RoomEventParser.ParseResult parsed =
                    com.haligali.messenger.util.RoomEventParser.parse(msg.getBody());
            if (parsed instanceof com.haligali.messenger.util.RoomEventParser.ParseResult.NotRoomEvent) return;
            if (parsed instanceof com.haligali.messenger.util.RoomEventParser.ParseResult.Malformed) {
                com.haligali.messenger.util.DiagLog.w("ROOM_EVENT",
                        "failed to parse room event: "
                                + ((com.haligali.messenger.util.RoomEventParser.ParseResult.Malformed) parsed).getError());
                return;
            }
            java.util.List<JSONObject> events =
                    ((com.haligali.messenger.util.RoomEventParser.ParseResult.Events) parsed).getList();
            for (JSONObject one : events) {
                applyRoomEvent(one);
            }
            com.haligali.messenger.data.ChatStore.notifyListeners();
        } catch (Throwable t) {
            // A malformed/unexpected event must not kill the listener.
            com.haligali.messenger.util.DiagLog.w("ROOM_EVENT", "room event listener failed: " + t);
        }
    };

    /** Apply one room lifecycle event ({@code destroy}, {@code ban}, {@code settings}). */
    /**
     * Applies one room lifecycle event from {@code mod_hg_room_events}.
     *
     * <p>Freshness/idempotency is enforced inside {@code RoomStatusStore}/
     * {@code RoomEventRules} by {@code ts} (older events are ignored; missing ts is treated as
     * current). Unknown ops are ignored to keep forward compatibility.</p>
     *
     * @param evt JSON event object (flat event or one element of a batch)
     */
    private void applyRoomEvent(JSONObject evt) {
        if (evt == null) return;
        String op = evt.optString("op", "");
        String jid = evt.optString("jid", "");
        long ts = evt.optLong("ts", 0L);
        if (jid.isEmpty() || op.isEmpty()) return;
        switch (op) {
            case "destroy":
                com.haligali.messenger.data.RoomStatusStore.markDeleted(jid, ts);
                break;
            case "ban":
                com.haligali.messenger.data.RoomStatusStore.markBanned(jid, ts);
                break;
            case "settings":
                com.haligali.messenger.data.RoomStatusStore.updateRoomMeta(jid, evt.optJSONObject("fields"), ts);
                break;
            case "member_joined":
                com.haligali.messenger.data.RoomStatusStore.markMemberJoined(
                        jid, ts, evt.optInt("count", -1));
                break;
            case "member_left":
                com.haligali.messenger.data.RoomStatusStore.markMemberLeft(
                        jid, ts, evt.optInt("count", -1));
                break;
            case "role_changed": {
                // Only the target of the event needs the change: every other
                // member keeps their own role.
                String user = evt.optString("user", "");
                String own = ownBareJid();
                if (user.isEmpty() || own == null || !user.equalsIgnoreCase(own)) break;
                String affiliation = evt.optString("affiliation", evt.optString("role", ""));
                com.haligali.messenger.data.RoomStatusStore.setOwnRole(jid, affiliation, ts);
                break;
            }
            default:
                break;
        }
    }

    /**
     * Remove a stanza listener before re-adding it on reconnect.
     *
     * <p>A throw here means two listeners would be attached (every message
     * processed twice), so it is logged rather than swallowed.</p>
     */
    void detachListener(AbstractXMPPConnection connection, Object listener) {
        if (connection == null || listener == null) return;
        try {
            connection.removeAsyncStanzaListener(
                    (org.jivesoftware.smack.StanzaListener) listener);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "remove listener failed: " + describe(t));
        }
    }

    /**
     * Answer one field of a room configuration form.
     *
     * <p>Every field here carries a privacy guarantee (members-only, non-public,
     * whois). A rejected answer used to disappear silently, so the room stayed
     * open while the UI claimed it was private.</p>
     */
    private void formAnswer(org.jivesoftware.smackx.xdata.form.FillableForm form,
                            String field, boolean value) {
        if (form == null) return;
        try {
            form.setAnswer(field, Boolean.valueOf(value));
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "room config field " + field + " rejected: " + describe(t));
        }
    }

    private void formAnswer(org.jivesoftware.smackx.xdata.form.FillableForm form,
                            String field, CharSequence value) {
        if (form == null) return;
        try {
            form.setAnswer(field, value);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC",
                    "room config field " + field + " rejected: " + describe(t));
        }
    }

    public void requestMamSync() {
        connectionManager.requestMamSync();
    }

    /** Ensure connection is alive (reconnect if needed). Safe to call from UI. */
    public void ensureConnected() {
        connectionManager.ensureConnected();
    }

    public void ensureMessageListener() {
        connectionManager.ensureMessageListener();
    }

    /** Serializes global and per-peer history syncs so they cannot fight over timestamps. */
    private final Object mamSyncLock = new Object();
    /** Epoch millis of the most recent global MAM sync. */
    volatile long lastMamSync = 0L;
    /** Consecutive gap-window MAM rounds chained from one sync; bounded. */
    private volatile int mamGapChain = 0;
    /** Last per-peer MAM sync timestamps (peer -> millis). */
    private final java.util.Map<String, Long> lastPeerMamSyncByPeer =
            java.util.Collections.synchronizedMap(new java.util.HashMap<String, Long>());
    void syncMam(AbstractXMPPConnection connection) {
        final long now = System.currentTimeMillis();
        if (com.haligali.messenger.util.MamCursorPolicy.shouldThrottleGlobalSync(now, lastMamSync)) return;
        lastMamSync = now;
        // Captured at scheduling time so an old account's sync aborts after reset.
        final long gen = ChatStore.currentGeneration();
        new Thread(() -> {
            synchronized (mamSyncLock) {
            try {
                if (ChatStore.currentGeneration() != gen) return;
                org.jivesoftware.smackx.mam.MamManager mam =
                        org.jivesoftware.smackx.mam.MamManager.getInstanceFor(connection);
                boolean supported = false;
                try { supported = mam.isSupported(); } catch (Throwable ignored) {}
                if (!supported) {
                    com.haligali.messenger.util.DiagLog.w("MAM", "not supported by server");
                    return;
                }
                if (ChatStore.currentGeneration() != gen) return;

                final long nowMs = System.currentTimeMillis();
                // A clock-skewed stamp must never push the sync cursor (and with it
                // every fallback timestamp) into the future.
                long since = com.haligali.messenger.util.MamCursorPolicy.normalizeSince(
                        prefs.getLong("mam_since", 0L), nowMs);
                // Gap window: a previous tail sync stopped at the page cap before
                // covering the older part of its window. Query that exact window
                // (bounded above by mam_gap_until) instead of re-fetching the
                // newest page forever: the old cursor arithmetic rewound mam_since
                // to just before the oldest fetched entry but kept asking for the
                // last page, so anything below the cap stayed unreachable.
                long gapUntil = prefs.getLong("mam_gap_until", 0L);
                long gapSince = prefs.getLong("mam_gap_since", 0L);
                if (!com.haligali.messenger.util.MamCursorPolicy.isGapWindowValid(gapSince, gapUntil)
                        && gapUntil > 0L) {
                    // Invalid persisted window (reachable when fillUnknown invented
                    // the oldest stamp before the window start). Smack rejects
                    // start >= end, so every later sync would fail identically and
                    // global MAM would stall forever — drop the gap and retake tail.
                    com.haligali.messenger.util.DiagLog.w("MAM", "invalid gap window since="
                            + gapSince + " until=" + gapUntil + ", dropping");
                    prefs.edit().remove("mam_gap_until").remove("mam_gap_since").apply();
                    gapSince = 0L;
                    gapUntil = 0L;
                }
                final boolean gapMode = com.haligali.messenger.util.MamCursorPolicy.isGapMode(gapUntil);
                // Ask the server only for the part of the archive that is missing.
                // Re-reading the whole tail on every connect downloaded old history
                // again and again, which looked like a never-ending "loading".
                // Two minutes of overlap cover second-precision stamps and small
                // clock skew; ChatStore drops the repeats.
                final long startFrom = com.haligali.messenger.util.MamCursorPolicy.queryStartFrom(
                        gapMode, gapSince, since);
                java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> ext =
                        new java.util.ArrayList<>();
                boolean mamComplete = false;
                try {
                    org.jivesoftware.smackx.mam.MamManager.MamQueryArgs.Builder argsBuilder =
                            org.jivesoftware.smackx.mam.MamManager.MamQueryArgs.builder()
                                    .setResultPageSizeTo(100)
                                    // Always start from the newest page of the range: the
                                    // oldest page would leave the latest messages out.
                                    .queryLastPage();
                    if (startFrom > 0L) {
                        argsBuilder.limitResultsSince(new java.util.Date(startFrom));
                    }
                    if (gapMode) {
                        argsBuilder.limitResultsBefore(new java.util.Date(gapUntil));
                    }
                    org.jivesoftware.smackx.mam.MamManager.MamQueryArgs args = argsBuilder.build();
                    com.haligali.messenger.util.DiagLog.i("MAM", "query start=" + startFrom);
                    // ejabberd occasionally answers MAM later than the default 5s
                    // reply timeout (the same hiccup also hits avatar publish and
                    // MUC joins). Give archive queries more room and retry once
                    // instead of silently showing an empty history.
                    long oldTimeout = connection.getReplyTimeout();
                    try { connection.setReplyTimeout(Math.max(oldTimeout, 20000L)); } catch (Throwable ignored) {}
                    org.jivesoftware.smackx.mam.MamManager.MamQuery q;
                    try {
                        q = mam.queryArchive(args);
                    } catch (org.jivesoftware.smack.SmackException.NoResponseException first) {
                        com.haligali.messenger.util.DiagLog.w("MAM", "no response, retrying once");
                        try { Thread.sleep(700); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                        q = mam.queryArchive(args);
                    } finally {
                        try { connection.setReplyTimeout(oldTimeout); } catch (Throwable ignored) {}
                    }
                    ext.addAll(q.getMamResultExtensions());
                    mamComplete = q.isComplete();
                    // Page dedupe by stanza id: re-sent copies share it but carry
                    // distinct archive ids, so archive-id keys let them eat the cap.
                    java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
                    for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension e0 : ext) {
                        seenKeys.add(mamStanzaKey(e0));
                    }
                    int pages = 0;
                    // Key-exchange announcements can flood the archive; scan deeper so real
                    // chat messages are not buried behind them.
                    while (!q.isComplete() && pages < 50 && ext.size() < 5000) {
                        boolean pageOk = false;
                        for (int attempt = 0; attempt < 3 && !pageOk; attempt++) {
                            try {
                                q.pagePrevious(100);
                                pageOk = true;
                            } catch (Throwable t) {
                                com.haligali.messenger.util.DiagLog.w("MAM", "global page failed attempt="
                                        + (attempt + 1) + ": " + t);
                                try { Thread.sleep(400L * (attempt + 1)); }
                                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                            }
                        }
                        if (!pageOk) break;
                        java.util.List<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> page = q.getMamResultExtensions();
                        if (page == null || page.isEmpty()) break;
                        // pagePrevious() replaces the current page (it does
                        // NOT accumulate), and pages are walked newest ->
                        // oldest while each page is internally chronological.
                        // PREPEND each older page so ext stays chronological;
                        // appending older segments after newer ones broke the
                        // unstamped-entry interpolation in fillUnknown and
                        // shuffled history order from sync to sync.
                        java.util.ArrayList<org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension> fresh =
                                new java.util.ArrayList<>();
                        for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : page) {
                            if (r == null) continue;
                            if (seenKeys.add(mamStanzaKey(r))) fresh.add(r);
                        }
                        ext.addAll(0, fresh);
                        mamComplete = q.isComplete();
                        pages++;
                    }
                    com.haligali.messenger.util.DiagLog.i("MAM", "tail fetched=" + ext.size()
                            + " pages=" + (pages + 1));
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MAM", "query failed: " + t);
                }

                if (ChatStore.currentGeneration() != gen) return;
                int before = com.haligali.messenger.data.ChatStore.totalCount();
                // On a fresh install/archive the whole tail is old history: it must
                // be shown in the chat but must not create unread badges or
                // notification spam. Only messages newer than the last sync (or
                // the last five minutes on first run) count as new.
                long cutoff = since <= 0L
                        ? System.currentTimeMillis() - 5 * 60 * 1000L
                        : since;
                // Gap rounds fetch only older history: everything is archived.
                if (gapMode) cutoff = gapUntil;
                long maxTs = since;
                long oldestFetchedTs = 0L;
                if (!ext.isEmpty()) {
                    // Build (message, archiveId, timestamp) tuples from the same extension
                    // so timestamps never get desynced from messages.
                    java.util.ArrayList<org.jivesoftware.smack.packet.Message> mm = new java.util.ArrayList<>();
                    java.util.ArrayList<String> ids = new java.util.ArrayList<>();
                    java.util.ArrayList<Long> tss = new java.util.ArrayList<>();
                    for (org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r : ext) {
                        if (r == null || r.getForwarded() == null) continue;
                        org.jivesoftware.smack.packet.Message msg = null;
                        try {
                            msg = (org.jivesoftware.smack.packet.Message) r.getForwarded().getForwardedStanza();
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("MAM",
                                    "archived stanza unreadable in the user archive: " + t);
                        }
                        if (msg == null) continue;
                        long ts = tsOf(r);
                        if (ts <= 0L) ts = tsOf(msg);
                        // A stamp in the future (device or server clock) is not a real
                        // position in the thread: treat it as unknown and let the
                        // archive timeline place it. Clamping every such entry to "now"
                        // gave a whole page one timestamp, which is what made history
                        // appear in a random order after a re-sync.
                        if (ts > nowMs + 60_000L) ts = 0L;
                        String sid = msg.getStanzaId();
                        if (sid == null || sid.isEmpty()) {
                            try { sid = r.getId(); } catch (Throwable ignored) {}
                        }
                        mm.add(msg); ids.add(sid); tss.add(ts);
                    }
                    // Remember which entries actually carried a server stamp: only those
                    // may correct timestamps of already stored (device-clock) copies.
                    boolean[] tsKnown = new boolean[tss.size()];
                    for (int i = 0; i < tsKnown.length; i++) {
                        Long t = tss.get(i);
                        tsKnown[i] = t != null && t > 0L;
                    }
                    // Servers that omit <delay/> used to produce ts=0, which fell back to
                    // the device clock and put old history next to fresh messages.
                    long newestKnown = com.haligali.messenger.data.ArchiveTimestamps.fillUnknown(tss, cutoff);
                    if (newestKnown > maxTs) maxTs = newestKnown;
                    Integer[] order = new Integer[mm.size()];
                    for (int i = 0; i < order.length; i++) order[i] = i;
                    java.util.Arrays.sort(order, (a, b) -> Long.compare(tss.get(a), tss.get(b)));
                    // Server <delay/> stamps have one-second precision. Use a stable
                    // sub-second offset derived from each message id instead of page
                    // position, so a re-sync never changes its time or order.
                    for (int idx : order) {
                        long t = tss.get(idx);
                        if (t <= 0L || !tsKnown[idx] || t % 1000L != 0L) continue;
                        String key = ids.get(idx);
                        if (key == null || key.isEmpty()) {
                            try {
                                key = mm.get(idx).getStanzaId();
                            } catch (Throwable ignored) {
                                // Same as the 1:1 path: no id, no stable offset.
                            }
                        }
                        int off = key == null ? 0 : (key.hashCode() & 0x7fffffff) % 1000;
                        tss.set(idx, t + off);
                    }
                    if (order.length > 0) {
                        if (tss.get(order[order.length - 1]) > maxTs) maxTs = tss.get(order[order.length - 1]);
                        oldestFetchedTs = tss.get(order[0]);
                    }
                    // One batch for the whole tail: ChatStore sorts each thread once
                    // and writes the new rows in a single Room transaction.
                    if (ChatStore.currentGeneration() != gen) return;
                    com.haligali.messenger.data.ChatStore.beginBatch();
                    try {
                        for (int idx : order) {
                            // Account switched while this page was being prepared.
                            if (ChatStore.currentGeneration() != gen) break;
                            org.jivesoftware.smack.packet.Message msg = mm.get(idx);
                            long ts = tss.get(idx);
                            String sid = ids.get(idx);
                            boolean archived = ts <= cutoff;
                            // archiveTimeline: the page has real server stamps, so the
                            // interpolated time of an un-stamped entry is trustworthy
                            // enough to repair a previously misplaced stored copy.
                            try { handleIncoming(msg, sid, ts, archived, tsKnown[idx], newestKnown > 0L, true); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("MAM", "archived message handling failed id=" + sid + ": " + t); }
                        }
                    } finally {
                        com.haligali.messenger.data.ChatStore.endBatch();
                    }
                }
                // Never write the old account's cursor into the new account prefs.
                if (ChatStore.currentGeneration() != gen) return;
                maxTs = com.haligali.messenger.util.MamCursorPolicy.clampMaxTs(maxTs, nowMs);
                if (gapMode) {
                    // Gap-window decision is pure (MamCursorPolicy); prefs writes stay here.
                    com.haligali.messenger.util.MamCursorPolicy.GapResolution gr =
                            com.haligali.messenger.util.MamCursorPolicy.resolveGapAfterSync(
                                    mamComplete, oldestFetchedTs, gapSince, gapUntil);
                    if (gr.getClearGap()) {
                        // Older window fully covered or invalid/stuck window: drop gap.
                        prefs.edit().remove("mam_gap_until").remove("mam_gap_since").apply();
                    } else if (gr.getNewGapUntilMs() != null) {
                        // Shrink window from top (+1s: second-precision stamps can share oldest stamp).
                        prefs.edit().putLong("mam_gap_until", gr.getNewGapUntilMs()).apply();
                    }
                    if (gr.getResetGapChain()) {
                        // Progress/terminal state: allow chaining again next round.
                        mamGapChain = 0;
                    }
                } else {
                    // Tail sync: everything from oldestFetchedTs..maxTs was stored,
                    // so the cursor may advance to maxTs. If the cap stopped the
                    // walk, remember the unfetched older window explicitly.
                    // Decision is pure (MamCursorPolicy); prefs writes stay here.
                    com.haligali.messenger.util.MamCursorPolicy.TailResolution tr =
                            com.haligali.messenger.util.MamCursorPolicy.resolveTailAfterSync(
                                    mamComplete, oldestFetchedTs, startFrom, maxTs,
                                    prefs.getLong("mam_since", 0L));
                    if (tr.getSetGapSinceMs() != null && tr.getSetGapUntilMs() != null) {
                        prefs.edit().putLong("mam_gap_since", tr.getSetGapSinceMs())
                                .putLong("mam_gap_until", tr.getSetGapUntilMs()).apply();
                    }
                    if (tr.getAdvanceSinceToMs() != null) {
                        prefs.edit().putLong("mam_since", tr.getAdvanceSinceToMs()).apply();
                    }
                }
                // If a gap window remains, chain the next round right away
                // (bounded) instead of waiting for the next reconnect.
                long gapUntilNow = prefs.getLong("mam_gap_until", 0L);
                if (com.haligali.messenger.util.MamCursorPolicy.shouldChainGap(mamGapChain, gapUntilNow, ext.isEmpty())) {
                    mamGapChain = com.haligali.messenger.util.MamCursorPolicy.nextGapChain(mamGapChain);
                    lastMamSync = 0L;
                    syncMam(connection);
                } else if (com.haligali.messenger.util.MamCursorPolicy.shouldResetGapChainWhenNoGap(gapUntilNow)) {
                    mamGapChain = 0;
                }
                int n = com.haligali.messenger.data.ChatStore.totalCount() - before;
                com.haligali.messenger.util.DiagLog.i("MAM", "sync done new=" + n
                        + " scanned=" + ext.size() + " cursor=" + maxTs);
                // The global tail only fetches the newest window; heal threads
                // peer-by-peer so a hole outside that window still closes.
                try {
                    java.util.List<com.haligali.messenger.model.Conversation> convs =
                            com.haligali.messenger.data.ChatStore.conversations();
                    // Heal the least recently healed threads, not the six oldest by
                    // message time: a thread whose tail is fresh can still hide a
                    // hole in the middle, and a fixed "oldest" set would never
                    // revisit it. Rotation guarantees every chat is backfilled.
                    java.util.ArrayList<String> heal = new java.util.ArrayList<>();
                    String selfBare = ownBareJid();
                    java.util.LinkedHashSet<String> peers = new java.util.LinkedHashSet<>();
                    for (com.haligali.messenger.model.Conversation cv : convs) {
                        if (cv == null || cv.peer == null || cv.peer.isEmpty()) continue;
                        if (selfBare != null && cv.peer.equalsIgnoreCase(selfBare)) continue;
                        peers.add(cv.peer);
                    }
                    heal.addAll(peers);
                    synchronized (lastPeerMamSyncByPeer) {
                        java.util.Collections.sort(heal, (x, y) -> {
                            Long lx = lastPeerMamSyncByPeer.get(x);
                            Long ly = lastPeerMamSyncByPeer.get(y);
                            return Long.compare(lx == null ? 0L : lx, ly == null ? 0L : ly);
                        });
                    }
                    if (heal.size() > 6) heal.subList(6, heal.size()).clear();
                    final java.util.ArrayList<String> stale = heal;
                    if (!stale.isEmpty()) {
                        com.haligali.messenger.util.DiagLog.i("MAM", "auto-heal peers=" + stale.size());
                        new Thread(() -> {
                            for (String p : stale) {
                                if (ChatStore.currentGeneration() != gen) break;
                                syncArchiveForChat(p);
                            }
                        }, "mam-autoheal").start();
                    }
                } catch (Throwable ignored) {}
                if (n > 0) emitError("MAM: загружено " + n);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("MAM", "sync failed: " + t);
                emitError("MAM ошибка: " + t);
            }
            }
        }, "xmpp-mam").start();
    }

    static long tsOf(org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension ext) {
        try {
            org.jivesoftware.smackx.forward.packet.Forwarded<?> f = ext.getForwarded();
            if (f != null) {
                org.jivesoftware.smackx.delay.packet.DelayInformation di = f.getDelayInformation();
                if (di != null && di.getStamp() != null) return di.getStamp().getTime();
            }
        } catch (Throwable ignored) {
            // Called for every archived stanza: a malformed <delay/> means
            // "no server stamp", which the caller already handles.
        }
        return 0L;
    }

    static long tsOf(org.jivesoftware.smack.packet.Message m) {
        try {
            org.jivesoftware.smackx.delay.packet.DelayInformation di =
                    org.jivesoftware.smackx.delay.packet.DelayInformation.from(m);
            if (di != null && di.getStamp() != null) return di.getStamp().getTime();
        } catch (Throwable ignored) {
            // Same as tsOf(MamResultExtension): per-stanza path, fall back to 0.
        }
        return 0L;
    }

    /**
     * Dedupe key for archive paging: the stanza id when present, else the
     * archive result id. Re-sent copies share the stanza id but get a fresh
     * archive id (and fresh ciphertext), so keying pages by archive id let
     * up to 14 copies of one message consume the fetch cap.
     */
    /** Delegates to {@link com.haligali.messenger.util.MamArchiveHelper#stanzaKey}. */
    private static String mamStanzaKey(org.jivesoftware.smackx.mam.element.MamElements.MamResultExtension r) {
        return com.haligali.messenger.util.MamArchiveHelper.stanzaKey(r);
    }

    private String missingDirectKeyError(String peer, String item) {
        try {
            if (ctx != null && !com.haligali.messenger.util.FriendsStore.isFriend(ctx, peer)
                    && com.haligali.messenger.util.FriendsStore.hasOutgoing(ctx, peer)) {
                return com.haligali.messenger.util.Str.get(R.string.xmpp_friend_request_sent, item);
            }
        } catch (Throwable ignored) {}
        return com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable, item);
    }

    /** Send a chat message; encrypts end-to-end if we have the recipient's key. */
    public boolean sendMessage(@NonNull String toBareJid, @NonNull String text) {
        return sendMessage(toBareJid, text, null, null, false);
    }

    /**
     * Store a message in the on-device "saved messages" thread.
     *
     * <p>The favourites peer ({@code favorites.<local>@domain}) is a synthetic
     * local identity, not an account on the server. Sending a stanza to it did
     * nothing useful (ejabberd dropped it for an unknown user) while putting
     * the note on the wire as plaintext, because a self-chat has no peer key
     * to encrypt with. The message therefore stays on this device, which is
     * also how the star button already behaves.</p>
     *
     * @return always true: the note is saved, no network is involved
     */
    private boolean sendToFavorites(String peer, String text, String replyToId,
                                    String replyPreview, boolean silent) {
        if (text == null) text = "";
        String stanzaId = java.util.UUID.randomUUID().toString();
        Msg out = new Msg(peer, true, text, false);
        out.id = stanzaId;
        out.status = 2; // local note: delivered by definition
        out.silent = silent;
        if (replyToId != null && !replyToId.isEmpty()) {
            out.replyToId = replyToId;
            out.replyPreview = replyPreview;
        }
        com.haligali.messenger.data.ChatStore.addMessage(out);
        com.haligali.messenger.util.DiagLog.i("SEND", "saved locally to favorites id=" + stanzaId
                + " len=" + text.length());
        return true;
    }

    /**
     * True when the device has an active network. A TCP socket keeps saying
     * "connected" after Wi-Fi or mobile data is gone, and the write then sits
     * in the kernel buffer while the bubble shows a tick.
     */
    private boolean hasActiveNetwork() {
        try {
            if (ctx == null) return true;
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager)
                    ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE);
            return cm != null && cm.getActiveNetwork() != null;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP", "network probe failed: " + t);
            return true;
        }
    }

    /** Per-send-thread flag: the last send only queued the message (no connection). */
    private final ThreadLocal<Boolean> lastSendQueued = new ThreadLocal<>();

    /** True when the send on this thread kept the message in the resend queue. */
    public boolean wasLastSendQueued() {
        return Boolean.TRUE.equals(lastSendQueued.get());
    }

    public boolean sendMessage(@NonNull String toBareJid, @NonNull String text, @Nullable String replyToId, @NonNull String replyPreview, boolean silent) {
        ChatStore.init(ctx);
        lastSendQueued.remove();
        // "Saved messages" is a local-only thread: favorites.<local>@domain is
        // not a real account, so a stanza sent there is dropped by the server
        // while the text leaves the device in plaintext. Store it locally and
        // never build a stanza (audit 1.3.1/1.3.2).
        if (com.haligali.messenger.data.ChatStore.isFavoritesPeer(normalizeJid(toBareJid))) {
            return sendToFavorites(normalizeJid(toBareJid), text, replyToId, replyPreview, silent);
        }
        // Every conference JID is a MUC room — group chats included. They
        // must go through the MUC sender (joined occupant, groupchat type);
        // the direct path would send a type=chat stanza to the room bare JID
        // (and even try to friend-request the room), which ejabberd drops.
        // Dropping the conference check here is what made groups unwritable
        // while channels kept working.
        if (ChatStore.isChannel(toBareJid)
                || ChatStore.typeOf(toBareJid) == com.haligali.messenger.model.ChatType.GROUP
                || XmppManager.isConferenceJid(toBareJid)) {
            return sendChannelMessage(toBareJid, text, silent, null, replyToId, replyPreview);
        }
        // Optimistic local echo: show the outgoing bubble immediately, before
        // waiting for a connection, probing OMEMO or encrypting. Only after
        // that did the message appear, which looked like "sent after leaving
        // the chat" on a slow network or an offline peer.
        String peer = normalizeJid(toBareJid);
        // Email gateway peers are plain SMTP mailboxes, not Hydra accounts:
        // no friend request, no OMEMO/HGENC1 key exchange, plaintext body.
        boolean emailPeer = isEmailPeer(peer);
        String stanzaId = java.util.UUID.randomUUID().toString();
        Msg out = new Msg(peer, true, text, false);
        out.id = stanzaId;
        // Starts in the queue: the clock shows until the stanza really leaves
        // the device, so an offline send never looks like it was sent.
        out.status = Msg.STATUS_QUEUED;
        out.silent = silent;
        out.expiresAt = messageExpiry(peer, System.currentTimeMillis());
        if (replyToId != null) { out.replyToId = replyToId; out.replyPreview = replyPreview; }
        com.haligali.messenger.data.ChatStore.addMessage(out);
        // Make sure the peer is a friend so messages can be delivered.
        try {
            String bare = normalizeJid(toBareJid);
            if (ctx != null && bare != null && !bare.isEmpty()) {
                com.haligali.messenger.util.DeletedChatsStore.forget(ctx, bare);
                // NOTE: do not drop the ClearedStore marker here. New messages carry
                // a timestamp after the clear and pass the filter on their own; a
                // forgotten marker let the next MAM replay resurrect history the
                // user explicitly cleared on this device.
                if (!emailPeer && !com.haligali.messenger.util.FriendsStore.isFriend(ctx, bare)) {
                    requestFriend(bare);
                }
            }
        } catch (Throwable ignored) {}
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                connectionManager.ensureConnectedBlocking();
                c = conn;
                // Another thread may be in the middle of connecting: give it a few seconds
                // instead of failing the send (the user just pressed "send").
                if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                    for (int i = 0; i < 40; i++) {
                        try { Thread.sleep(200); } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        c = conn;
                        if (c != null && c.isConnected() && c.isAuthenticated()) break;
                    }
                }
            }
            if (c == null || !c.isConnected() || !c.isAuthenticated() || !hasActiveNetwork()) {
                // Keep the bubble queued instead of deleting it: resendPendingNow()
                // retries status==0 messages right after the next login, while a
                // delete lost what the user typed and left a ghost bubble on
                // screen until the next refresh.
                com.haligali.messenger.util.DiagLog.w("SEND",
                        "not connected, queued for resend id=" + stanzaId);
                lastSendQueued.set(Boolean.TRUE);
                // No error toast: the bubble clock already says the message
                // waits for the network, and a raw "not connected" toast
                // looked like the message was lost.
                return false;
            }
            // The lock in the chat header controls this flag: when it is off the
            // message goes out as plain text and no key exchange is started.
            boolean encryptOn = !emailPeer && com.haligali.messenger.util.ChannelSettings
                    .chatEncryption(ctx, peer);
            // 1) Prefer OMEMO when peer supports it (interop with Conversations), else fallback.
            // Custom Hydra servers (BotFather, TokenBot, SupportBot, BotAPI) only speak our
            // HGENC1 layer — they do not support OMEMO. Respect the probe so those peers take
            // the HGENC1 fallback instead of receiving unreadable OMEMO ciphertext.
            try {
                if (encryptOn && com.haligali.messenger.util.OmemoSupport.get().isAvailable()
                        && com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(peer)) {
                    boolean omemoSent = false;
                    try {
                        omemoSent = com.haligali.messenger.util.OmemoSupport.get().sendOmemo(c, peer, text, stanzaId, replyToId, peer, xmlSafe(replyPreview), out.expiresAt);
                    } catch (Throwable sendOmemoErr) {
                        com.haligali.messenger.util.DiagLog.w("SEND", "OMEMO send exception, fallback: " + sendOmemoErr);
                    }
                    if (omemoSent) {
                        out.encrypted = true;
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 0);
                        scheduleAutoDelete(peer, out.id, out.expiresAt);
                        com.haligali.messenger.util.DiagLog.i("SEND", "sent via OMEMO id=" + stanzaId);
                        announceKey(peer);
                        return true;
                    }
                    // OMEMO не отправился — оставляем оптимистичный пузырь и идём в fallback.
                }
            } catch (Throwable omemoErr) {
                com.haligali.messenger.util.DiagLog.w("SEND", "OMEMO send failed, fallback: " + omemoErr);
            }
            // 2) Fall back to our demo ECDH+AES-GCM layer. Fail closed (audit
            // #3): chat encryption is always on, so a missing peer key or a
            // crypto failure must never degrade to a plaintext send — start
            // the key exchange and tell the user instead.
            boolean encrypted = false;
            String body;
            PublicKey recipient = encryptOn ? contactPublicKey(normalizeJid(peer)) : null;
            if (recipient != null) {
                try {
                    body = crypto.encryptFor(text, recipient);
                    encrypted = true;
                } catch (GeneralSecurityException e) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "ECDH encryption failed, not sending: " + e);
                    com.haligali.messenger.data.ChatStore.deleteMessageLocal(peer, stanzaId);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_msg));
                    return false;
                }
            } else {
                // Fail closed (audit #3): encryption is on, so a missing peer
                // key must never degrade the message to plaintext. Request
                // the key and tell the user to retry.
                if (encryptOn) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "no key for peer, not sending plaintext");
                    com.haligali.messenger.data.ChatStore.deleteMessageLocal(peer, stanzaId);
                    announceKey(peer, true);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_msg));
                    return false;
                }
                body = text;
            }
            out.encrypted = encrypted;
            com.haligali.messenger.util.DiagLog.i("SEND", "to=" + peer + " len=" + text.length()
                    + " encrypted=" + encrypted + " id=" + stanzaId);
            try {
                Message msg = c.getStanzaFactory().buildMessageStanza()
                        .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                        .ofType(Message.Type.chat)
                        .setBody(body)
                        .build();
                msg.setStanzaId(stanzaId);
                addExpiry(msg, out.expiresAt);
                // XEP-0461 message reply + HG preview fallback (no preview when encrypted).
                addReplyBlock(msg, replyToId, peer, replyPreview, !encrypted);
                try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(msg); } catch (Throwable ignored) {}
                try { msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("markable", "urn:xmpp:chat-markers:0")); } catch (Throwable ignored) {}
                try {
                    c.sendStanza(msg);
                } catch (Throwable sendErr) {
                    // A bad optional extension (reply preview etc.) must never block the
                    // message itself. Retry once with a minimal body-only stanza.
                    com.haligali.messenger.util.DiagLog.w("SEND", "stanza failed, retry minimal: " + describe(sendErr));
                    Message retry = c.getStanzaFactory().buildMessageStanza()
                            .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                            .ofType(Message.Type.chat)
                            .setBody(body)
                            .build();
                    retry.setStanzaId(stanzaId);
                    c.sendStanza(retry);
                }
                com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 0);
                com.haligali.messenger.util.DiagLog.i("SEND", "stanza sent id=" + stanzaId);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.e("SEND", "failed: " + describe(t));
                try { com.haligali.messenger.data.ChatStore.deleteMessageLocal(peer, stanzaId); } catch (Throwable rollbackErr) { com.haligali.messenger.util.DiagLog.w("SEND", "optimistic rollback failed: " + rollbackErr); }
                emitError(describe(t));
                return false;
            }
            return true;
        } catch (Throwable t) {
            try { com.haligali.messenger.data.ChatStore.deleteMessageLocal(peer, stanzaId); } catch (Throwable rollbackErr) { com.haligali.messenger.util.DiagLog.w("SEND", "optimistic rollback failed: " + rollbackErr); }
            emitError(describe(t));
            return false;
        }
    }

    /** Upload a local file to the encrypted media store (direct HTTP with
     *  XEP-0363 fallback, same path as chat media). Used by sticker ZIP import. */
    @NonNull public com.haligali.messenger.util.MediaStore.UploadResult uploadMediaEncrypted(@NonNull android.net.Uri source) throws Exception {
        return uploadEncryptedMedia(source, null);
    }

    /**
     * Upload an encrypted media file and send a media descriptor as an E2EE message.
     * Call off the UI thread. The message is added to the store optimistically.
     */
    private com.haligali.messenger.util.MediaStore.UploadResult uploadEncryptedMedia(android.net.Uri source, com.haligali.messenger.util.MediaStore.ProgressListener progress) throws Exception {
        // Direct HTTP upload is the reliable path (our server supports POST /upload).
        // XEP-0363 slot discovery/request can hang on some connections, so use it only
        // as fallback when direct upload fails.
        Throwable directErr = null;
        try {
            com.haligali.messenger.util.MediaStore.UploadResult r = com.haligali.messenger.util.MediaStore.uploadEncrypted(ctx, source, progress);
            com.haligali.messenger.util.DiagLog.i("MEDIA", "direct upload ok: " + r.url);
            return r;
        } catch (Throwable t) {
            directErr = t;
            com.haligali.messenger.util.DiagLog.w("MEDIA", "direct upload failed, trying XEP-0363: " + t);
        }
        try {
            AbstractXMPPConnection c = conn;
            if (c != null && c.isAuthenticated()) {
                org.jivesoftware.smackx.httpfileupload.HttpFileUploadManager mgr =
                        org.jivesoftware.smackx.httpfileupload.HttpFileUploadManager.getInstanceFor(c);
                if (mgr != null && mgr.isUploadServiceDiscovered()) {
                    // XEP fallback still buffers in heap: never attempt huge files here.
                    long srcLen = com.haligali.messenger.util.MediaStore.sourceSize(ctx, source);
                    if (srcLen > 16L * 1024 * 1024) {
                        throw new java.io.IOException("file too large for XEP fallback: " + srcLen);
                    }
                    byte[] plain = readBytesFromUri(source);
                    if (progress != null) progress.onProgress(10);
                    byte[] key = new byte[32];
                    new java.security.SecureRandom().nextBytes(key);
                    byte[] cipher = com.haligali.messenger.util.MediaStore.encrypt(key, plain);
                    if (progress != null) progress.onProgress(25);
                    String name = "hg_" + System.currentTimeMillis() + ".bin";
                    org.jivesoftware.smackx.httpfileupload.element.Slot slot = mgr.requestSlot(name, cipher.length, "application/octet-stream");
                    if (slot != null && slot.getPutUrl() != null) {
                        java.net.HttpURLConnection connPut = (java.net.HttpURLConnection) slot.getPutUrl().openConnection();
                        connPut.setDoOutput(true);
                        connPut.setRequestMethod("PUT");
                        connPut.setFixedLengthStreamingMode(cipher.length);
                        connPut.setRequestProperty("Content-Type", "application/octet-stream");
                        try (java.io.OutputStream os = connPut.getOutputStream()) {
                            int off = 0;
                            while (off < cipher.length) {
                                int n = Math.min(8192, cipher.length - off);
                                os.write(cipher, off, n);
                                off += n;
                                if (progress != null) progress.onProgress(25 + (int)(70L * off / Math.max(1, cipher.length)));
                            }
                        }
                        int code = connPut.getResponseCode();
                        if (code >= 200 && code < 300) {
                            if (progress != null) progress.onProgress(100);
                            String getUrl = slot.getGetUrl() != null ? slot.getGetUrl().toString() : slot.getPutUrl().toString();
                            return new com.haligali.messenger.util.MediaStore.UploadResult(getUrl, android.util.Base64.encodeToString(key, android.util.Base64.NO_WRAP));
                        }
                        throw new RuntimeException("XEP-0363 PUT " + code);
                    }
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MEDIA", "XEP-0363 upload failed: " + t);
            throw new RuntimeException(t);
        }
        if (directErr instanceof Exception) throw (Exception) directErr;
        if (directErr != null) throw new RuntimeException(directErr);
        throw new RuntimeException("upload failed");
    }

    private byte[] readBytesFromUri(android.net.Uri uri) throws Exception {
        java.io.InputStream in = ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new IllegalArgumentException("cannot open " + uri);
        try {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } finally { try { in.close(); } catch (Throwable ignored) {} }
    }

    /** XEP-0461 reply + HG preview fallback extensions (same as the text path). */
    private void addReplyExtensions(Message msg, String peer, String replyToId, String replyPreview) {
        addReplyExtensions(msg, peer, replyToId, replyPreview, true);
    }

    private void addReplyExtensions(Message msg, String peer, String replyToId, String replyPreview, boolean includePreview) {
        addReplyBlock(msg, replyToId, peer, replyPreview == null ? "" : replyPreview, includePreview);
    }

    /**
     * Attach the XEP-0461 reply element plus the HG preview fallback.
     *
     * <p>Both extensions are optional on the wire, so a failure must not abort
     * the send — but a silently dropped quote makes a reply look like an
     * unrelated message, so the reason is logged once per failure.</p>
     *
     * @param to   the referenced message's room/peer, or {@code null} for 1:1
     * @param preview plain-text snippet of the quoted message, may be empty
     */
    private void addReplyBlock(Object target, String replyToId, String to, String preview) {
        addReplyBlock(target, replyToId, to, preview, true);
    }

    /**
     * @param includePreview attach the plaintext hg-reply preview snippet.
     *        Must be {@code false} for encrypted stanzas: the snippet would
     *        leak quoted plaintext next to ciphertext (server-visible). The
     *        receiver resolves the quote from its local DB by id instead.
     */
    private void addReplyBlock(Object target, String replyToId, String to, String preview, boolean includePreview) {
        if (target == null || replyToId == null || replyToId.isEmpty()) return;
        try {
            org.jivesoftware.smack.packet.StandardExtensionElement.Builder b =
                    org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                            "reply", "urn:xmpp:reply:0")
                            .addAttribute("id", replyToId);
            if (to != null && !to.isEmpty()) b.addAttribute("to", to);
            addExtension(target, b.build());
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND",
                    "reply reference not attached id=" + replyToId + ": " + t);
        }
        try {
            org.jivesoftware.smack.packet.StandardExtensionElement.Builder b =
                    org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                            "hg-reply", "urn:haligali:reply:0")
                            .addAttribute("id", replyToId);
            String safePreview = includePreview ? xmlSafe(preview == null ? "" : preview) : "";
            if (!safePreview.isEmpty()) b.addAttribute("preview", safePreview);
            addExtension(target, b.build());
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND",
                    "quote preview not attached id=" + replyToId + ": " + t);
        }
    }

    /**
     * Advertise whether this channel accepts comments and where the discussion
     * lives. A missing element makes the peer hide the comment button, so the
     * reason a send failed here is worth one log line.
     */
    private void addCommentsBlock(Object target, String roomJid) {
        try {
            boolean commentsOn = ctx != null && roomJid != null
                    && com.haligali.messenger.util.ChannelSettings.commentsEnabled(ctx, roomJid);
            addExtension(target, org.jivesoftware.smack.packet.StandardExtensionElement
                    .builder("comments", CHANNEL_NS)
                    .addAttribute("enabled", commentsOn ? "1" : "0")
                    .addAttribute("discussion", com.haligali.messenger.util.ChannelSettings.discussionJid(roomJid))
                    .build());
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND",
                    "comments metadata not attached room=" + roomJid + ": " + t);
        }
    }

    /** Attach an extension to either a built stanza or a stanza builder. */
    private static void addExtension(Object target, org.jivesoftware.smack.packet.XmlElement ext) {
        if (target instanceof org.jivesoftware.smack.packet.Stanza) {
            ((org.jivesoftware.smack.packet.Stanza) target).addExtension(ext);
        } else if (target instanceof org.jivesoftware.smack.packet.MessageBuilder) {
            ((org.jivesoftware.smack.packet.MessageBuilder) target).addExtension(ext);
        }
    }

    /** Video pixel dimensions (rotation-adjusted) for aspect-correct bubbles. */
    private int[] probeVideoDims(android.net.Uri source) {
        try {
            android.media.MediaMetadataRetriever mmr = new android.media.MediaMetadataRetriever();
            try {
                mmr.setDataSource(ctx, source);
                int w = parseIntOr0(mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int h = parseIntOr0(mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                int rot = parseIntOr0(mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
                if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
                return new int[]{w, h};
            } finally { try { mmr.release(); } catch (Throwable ignored) {} }
        } catch (Throwable ignored) {}
        return new int[]{0, 0};
    }

    private static int parseIntOr0(String v) {
        try { return v == null ? 0 : Integer.parseInt(v.trim()); } catch (Throwable t) { return 0; }
    }

    @NonNull public Msg sendMedia(@NonNull String toBareJid, @NonNull android.net.Uri source, @NonNull String kind,
                         @NonNull String caption, long durationMs, @NonNull String waveform) {
        return sendMedia(toBareJid, source, kind, caption, durationMs, waveform, false);
    }

    /**
     * Real absolute path for file:// Uris (MediaPlayer cannot open "file://..."
     * as a File). Picked content:// Uris are copied into app-private storage
     * first: their transient GetContent grant dies with the process and the
     * stored path would stop resolving after a restart or reinstall.
     */
    private String localFilePath(android.net.Uri uri) {
        if (uri == null) return null;
        try {
            android.net.Uri local = com.haligali.messenger.util.MediaStore.ensureLocalCopy(ctx, uri);
            if (local != null && "file".equals(local.getScheme())) {
                String p = local.getPath();
                if (p != null && !p.isEmpty()) return new java.io.File(p).getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return uri.toString();
    }

    @NonNull public Msg sendMedia(@NonNull String toBareJid, @NonNull android.net.Uri source, @NonNull String kind,
                         @NonNull String caption, long durationMs, @NonNull String waveform, boolean silent) {
        return sendMedia(toBareJid, source, kind, caption, durationMs, waveform, silent, false);
    }

    /**
     * @param noCompress sender kept the original bytes ("Не сжимать"); the flag is
     *                   carried in the media descriptor so both sides render the same.
     */
    @NonNull public Msg sendMedia(@NonNull String toBareJid, @NonNull android.net.Uri source, @NonNull String kind,
                         @NonNull String caption, long durationMs, @NonNull String waveform, boolean silent,
                         boolean noCompress) {
        return sendMedia(toBareJid, source, kind, caption, durationMs, waveform, silent, noCompress, null, null);
    }

    @Nullable public Msg sendMedia(@NonNull String toBareJid, @NonNull android.net.Uri source, @NonNull String kind,
                         @Nullable String caption, long durationMs, @NonNull String waveform, boolean silent,
                         boolean noCompress, @Nullable String replyToId, @NonNull String replyPreview) {
        String peer = normalizeJid(toBareJid);
        Msg out = new Msg(peer, true, caption == null ? "" : caption, true);
        out.mediaKind = kind;
        out.mime = com.haligali.messenger.util.MediaStore.guessMime(ctx, source, null);
        out.fileName = com.haligali.messenger.util.MediaStore.guessName(ctx, source, kind);
        out.durationMs = durationMs;
        if ("video".equals(kind)) {
            int[] dims = probeVideoDims(source);
            out.mediaWidth = dims[0]; out.mediaHeight = dims[1];
        }
        out.waveform = waveform;
        out.mediaLocalPath = localFilePath(source); // real path so the sender can play it offline
        out.original = noCompress;
        if ("image".equals(kind)) out.imageUri = source.toString();
        if (out.text == null || out.text.isEmpty()) out.text = com.haligali.messenger.util.MediaStore.displayLabel(out);
        out.silent = silent;
        if (replyToId != null && !replyToId.isEmpty()) {
            out.replyToId = replyToId;
            out.replyPreview = replyPreview;
        }
        if (com.haligali.messenger.data.ChatStore.isChannel(peer)) {
            if (com.haligali.messenger.util.ChannelSettings.signatureEnabled(ctx, peer)) out.author = username;
            out.expiresAt = messageExpiry(peer, out.timestamp);
        }
        com.haligali.messenger.data.ChatStore.addMessage(out);
        scheduleAutoDelete(peer, out.id, out.expiresAt);
        com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 0, true);
        // Favourites is a local thread: keep the media on this device instead
        // of uploading an encrypted blob for a peer that does not exist.
        if (com.haligali.messenger.data.ChatStore.isFavoritesPeer(peer)) {
            out.mediaLocalPath = localFilePath(source);
            if ("image".equals(kind)) out.imageUri = source.toString();
            out.status = 2;
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 100, false);
            com.haligali.messenger.data.ChatStore.updateMediaLocal(out.id, out.mediaLocalPath, out.imageUri);
            com.haligali.messenger.util.DiagLog.i("SEND", "saved local media to favorites id=" + out.id
                    + " kind=" + kind);
            return out;
        }
        // Groups/channels (any conference JID) must be sent as MUC groupchat,
        // not as a 1:1 chat stanza to the room bare JID.
        if (ChatStore.isChannel(peer)
                || ChatStore.typeOf(peer) == com.haligali.messenger.model.ChatType.GROUP
                || XmppManager.isConferenceJid(peer)) {
            return sendMediaToMuc(peer, out, source, kind, caption, durationMs, waveform, silent, noCompress, replyToId, replyPreview);
        }
        try {
            connectionManager.ensureConnectedBlocking();
            AbstractXMPPConnection c = conn;
            // Wait for connection like text send does (connection can be in progress).
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                for (int i = 0; i < 40; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    c = conn;
                    if (c != null && c.isConnected() && c.isAuthenticated()) break;
                    if (i % 10 == 0) connectionManager.ensureConnectedBlocking();
                }
            }
            // Upload encrypted blob first (works over HTTP even if XMPP is flaky).
            final String msgId = out.id;
            com.haligali.messenger.util.MediaStore.UploadResult up =
                    uploadEncryptedMedia(source,
                            pct -> com.haligali.messenger.data.ChatStore.updateUploadProgress(msgId, pct, true));
            out.mediaUrl = up.url;
            out.mediaKey = up.keyB64;
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 100, false);
            com.haligali.messenger.util.DiagLog.i("MEDIA", "uploaded kind=" + kind + " url=" + up.url);

            c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                // Blob is uploaded but we can't deliver the descriptor now.
                com.haligali.messenger.util.DiagLog.w("SEND", "media uploaded but XMPP not connected");
                com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_attachment_no_conn));
                com.haligali.messenger.data.ChatStore.updateMediaLocal(out.id, out.mediaLocalPath, out.imageUri);
                return out;
            }

            String body = com.haligali.messenger.util.MediaStore.buildMediaBody(kind, up, out.mime,
                    out.fileName, durationMs, waveform, caption, noCompress, replyToId, replyPreview,
                    out.mediaWidth, out.mediaHeight);
            boolean wireEncryptOn = com.haligali.messenger.util.ChannelSettings
                    .chatEncryption(ctx, peer);
            try {
                if (wireEncryptOn && com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(peer)) {
                    String sid = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
                    if (com.haligali.messenger.util.OmemoSupport.get().sendOmemo(c, peer, body, sid, replyToId, peer, xmlSafe(replyPreview), out.expiresAt)) {
                        out.id = sid;
                        out.encrypted = true;
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, 0);
                        com.haligali.messenger.data.ChatStore.updateMediaLocal(sid, out.mediaLocalPath, out.imageUri);
                        announceKey(peer);
                        com.haligali.messenger.util.DiagLog.i("SEND", "media sent via OMEMO kind=" + kind + " id=" + sid);
                        return out;
                    }
                }
            } catch (Throwable omemoErr) {
                com.haligali.messenger.util.DiagLog.w("SEND", "OMEMO media send failed, fallback: " + omemoErr);
            }
            PublicKey recipient = wireEncryptOn ? contactPublicKey(normalizeJid(peer)) : null;
            String wire;
            boolean encrypted;
            if (recipient != null) {
                try { wire = crypto.encryptFor(body, recipient); encrypted = true; }
                catch (GeneralSecurityException e) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "media encryption failed, not sending: " + e);
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_attachment));
                    return out;
                }
            } else {
                // Fail closed: never leak media plaintext when encryption is on.
                if (wireEncryptOn) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "no key for media peer, not sending plaintext");
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                    announceKey(peer, true);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_attachment));
                    return out;
                }
                wire = body;
                encrypted = false;
            }
            String stanzaId = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
            out.id = stanzaId;
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                    .ofType(Message.Type.chat)
                    .setBody(wire)
                    .build();
            msg.setStanzaId(stanzaId);
            addReplyExtensions(msg, peer, replyToId, replyPreview, !encrypted);
            try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(msg); } catch (Throwable ignored) {}
            c.sendStanza(msg);
            com.haligali.messenger.util.DiagLog.i("SEND", "media sent kind=" + kind + " id=" + stanzaId + " enc=" + encrypted);
            com.haligali.messenger.data.ChatStore.updateMediaLocal(out.id, out.mediaLocalPath, out.imageUri);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.e("SEND", "media failed: " + t);
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, -1, false);
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
            emitError(com.haligali.messenger.util.Str.get(R.string.toast_not_sent, describe(t)));
            com.haligali.messenger.util.ResendWorker.enqueue(ctx);
        }
        return out;
    }

    private Msg sendMediaToMuc(String peer, Msg out, android.net.Uri source, String kind,
                               String caption, long durationMs, String waveform, boolean silent,
                               boolean noCompress, String replyToId, String replyPreview) {
        try {
            connectionManager.ensureConnectedBlocking();
            final String msgId = out.id;
            com.haligali.messenger.util.MediaStore.UploadResult up =
                    uploadEncryptedMedia(source,
                            pct -> com.haligali.messenger.data.ChatStore.updateUploadProgress(msgId, pct, true));
            out.mediaUrl = up.url;
            out.mediaKey = up.keyB64;
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 100, false);
            com.haligali.messenger.data.ChatStore.updateMediaLocal(out.id, out.mediaLocalPath, out.imageUri);

            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(peer);
            if (muc == null) { throw new IllegalStateException(com.haligali.messenger.util.Str.get(R.string.xmpp_room_unavailable)); }
            if (!muc.isJoined()) joinChannel(peer);
            if (!muc.isJoined()) {
                mucManager.forgetRoom(peer);
                muc = mucFor(peer);
                if (muc != null && !muc.isJoined()) joinChannel(peer);
            }
            if (muc == null || !muc.isJoined()) {
                throw new IllegalStateException(com.haligali.messenger.util.Str.get(R.string.xmpp_join_room_failed));
            }

            String body = com.haligali.messenger.util.MediaStore.buildMediaBody(kind, up, out.mime,
                    out.fileName, durationMs, waveform, caption, noCompress, replyToId, replyPreview,
                    out.mediaWidth, out.mediaHeight);
            String stanzaId = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
            out.id = stanzaId;

            boolean groupRoom = !com.haligali.messenger.data.ChatStore.isChannel(peer);
            boolean encrypted = com.haligali.messenger.util.ChannelSettings.encrypted(ctx, peer);
            if (encrypted) {
                boolean omemoOk = com.haligali.messenger.util.OmemoSupport.get().mucSupportsOmemo(muc);
                if (!omemoOk) {
                    com.haligali.messenger.util.DiagLog.w("MUC",
                            "OMEMO probe negative for " + peer
                                    + (groupRoom ? ", group media send will fail closed" : ", trying media send anyway"));
                }
                try {
                    if ((omemoOk || !groupRoom)
                            && com.haligali.messenger.util.OmemoSupport.get().sendOmemoToMuc(conn, muc, body, stanzaId, out.expiresAt)) {
                        out.encrypted = true;
                        out.status = 1;
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 1);
                        com.haligali.messenger.util.DiagLog.i("SEND", "media sent to MUC via OMEMO kind=" + kind + " id=" + stanzaId);
                        return out;
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MUC", "OMEMO MUC media send threw " + peer + ": " + t);
                }
                // Fail closed: the room has encryption enabled, so do not send
                // the attachment as a plain post. Keep the room flag on so a
                // later retry can encrypt once every member supports OMEMO.
                com.haligali.messenger.util.DiagLog.w("MUC",
                        "OMEMO unavailable for room " + peer + ", not sending media plaintext");
                out.status = -1;
                com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, -1);
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_group_enc_attachment));
                return out;
            }

            org.jivesoftware.smack.packet.MessageBuilder mb =
                    org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                            .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
            mb.setBody(body);
            if (out.expiresAt > 0L) {
                try { mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                        "expire", EXPIRE_NS).addAttribute("at", String.valueOf(out.expiresAt)).build()); }
                catch (Throwable t) {
                    // Silent by design would hide a stanza that arrived
                    // without its reply/marker metadata; name it instead.
                    com.haligali.messenger.util.DiagLog.w("SEND", "expiry not attached: " + t);
                }
            }
            if (silent) {
                try { mb.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("silent", "urn:haligali:channel:0")); } catch (Throwable ignored) {}
            }
            addCommentsBlock(mb, peer);
            addReplyBlock(mb, replyToId, peer, replyPreview);
            muc.sendMessage(mb);
            out.encrypted = false;
            out.status = 1;
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 1);
            com.haligali.messenger.util.DiagLog.i("SEND", "media sent to MUC kind=" + kind + " id=" + stanzaId);
            return out;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.e("SEND", "muc media failed: " + t);
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, -1, false);
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
            emitError(com.haligali.messenger.util.Str.get(R.string.toast_not_sent, describe(t)));
            com.haligali.messenger.util.ResendWorker.enqueue(ctx);
            return out;
        }
    }

    /** Send several images as one album message. Call off the UI thread. */
    @NonNull public Msg sendAlbum(@NonNull String toBareJid, @NonNull java.util.List<android.net.Uri> sources,
                         @NonNull String caption, boolean noCompress) {
        return sendAlbum(toBareJid, sources, caption, noCompress, null, null);
    }

    @Nullable public Msg sendAlbum(@NonNull String toBareJid, @Nullable java.util.List<android.net.Uri> sources,
                         @Nullable String caption, boolean noCompress, @Nullable String replyToId, @NonNull String replyPreview) {
        String peer = normalizeJid(toBareJid);
        // Telegram-style album cap: silently ignore anything past the fifth photo.
        java.util.ArrayList<android.net.Uri> picked = new java.util.ArrayList<>();
        if (sources != null) {
            for (android.net.Uri u : sources) {
                if (u == null) continue;
                picked.add(u);
                if (picked.size() >= com.haligali.messenger.util.MediaStore.MAX_ALBUM_PHOTOS) break;
            }
        }
        sources = picked;
        if (sources.isEmpty()) return null;
        Msg out = new Msg(peer, true, caption == null ? "" : caption, true);
        out.mediaKind = com.haligali.messenger.util.MediaStore.KIND_IMAGE;
        out.mediaLocalPath = (!sources.isEmpty()) ? localFilePath(sources.get(0)) : null;
        if (!sources.isEmpty()) out.imageUri = sources.get(0).toString();
        if (out.text == null || out.text.isEmpty()) out.text = com.haligali.messenger.util.MediaStore.displayLabel(out);
        out.silent = false;
        if (replyToId != null && !replyToId.isEmpty()) {
            out.replyToId = replyToId;
            out.replyPreview = replyPreview;
        }
        if (com.haligali.messenger.data.ChatStore.isChannel(peer)) {
            if (com.haligali.messenger.util.ChannelSettings.signatureEnabled(ctx, peer)) out.author = username;
            out.expiresAt = messageExpiry(peer, out.timestamp);
        }
        // Local album urls/locals first (for immediate rendering while uploading).
        java.util.ArrayList<String> localUrls = new java.util.ArrayList<>();
        java.util.ArrayList<String> localLocals = new java.util.ArrayList<>();
        for (android.net.Uri u : sources) {
            localUrls.add(u.toString());
            localLocals.add(localFilePath(u));
        }
        out.albumMediaUrls = localUrls;
        out.albumMediaKeys = new java.util.ArrayList<>();
        out.albumMediaLocals = localLocals;
        com.haligali.messenger.data.ChatStore.addMessage(out);
        scheduleAutoDelete(peer, out.id, out.expiresAt);
        com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 0, true);
        try {
            connectionManager.ensureConnectedBlocking();
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                for (int i = 0; i < 40; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    c = conn;
                    if (c != null && c.isConnected() && c.isAuthenticated()) break;
                    if (i % 10 == 0) connectionManager.ensureConnectedBlocking();
                }
            }
            // Upload every image.
            java.util.ArrayList<com.haligali.messenger.util.MediaStore.UploadResult> ups = new java.util.ArrayList<>();
            java.util.ArrayList<String> mimes = new java.util.ArrayList<>();
            java.util.ArrayList<String> names = new java.util.ArrayList<>();
            java.util.ArrayList<String> remoteUrls = new java.util.ArrayList<>();
            java.util.ArrayList<String> remoteKeys = new java.util.ArrayList<>();
            int total = sources.size();
            int idx = 0;
            {
                for (android.net.Uri src : sources) {
                    final int curIdx = idx;
                    android.net.Uri sendUri = src;
                    if (!noCompress) {
                        try {
                            android.net.Uri compressed = com.haligali.messenger.util.MediaStore.compressImage(ctx, src, 1600, 82);
                            if (compressed != null) sendUri = compressed;
                        } catch (Throwable ignored) {}
                    }
                    com.haligali.messenger.util.MediaStore.UploadResult up =
                            com.haligali.messenger.util.MediaStore.uploadEncrypted(ctx, sendUri,
                                    pct -> com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, (curIdx * 100 + pct) / Math.max(1, total), true));
                    ups.add(up);
                    mimes.add(com.haligali.messenger.util.MediaStore.guessMime(ctx, sendUri, null));
                    names.add(com.haligali.messenger.util.MediaStore.guessName(ctx, sendUri, com.haligali.messenger.util.MediaStore.KIND_IMAGE));
                    remoteUrls.add(up.url);
                    remoteKeys.add(up.keyB64);
                    idx++;
                }
            }
            out.mediaUrl = remoteUrls.isEmpty() ? null : remoteUrls.get(0);
            out.mediaKey = remoteKeys.isEmpty() ? null : remoteKeys.get(0);
            out.albumMediaUrls = remoteUrls;
            out.albumMediaKeys = remoteKeys;
            out.albumMediaLocals = localLocals;
            com.haligali.messenger.data.ChatStore.updateAlbumMedia(out.id, remoteUrls, remoteKeys, localLocals);
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, 100, false);

            c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_attachment_no_conn));
                return out;
            }
            String body = com.haligali.messenger.util.MediaStore.buildAlbumBody(ups, mimes, names, caption, noCompress, replyToId, replyPreview);
            if (isConferenceJid(peer)) {
                // Group/channel album: MUC rooms only accept groupchat stanzas,
                // the direct-chat PATH below is silently dropped by the server.
                try {
                    org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(peer);
                    if (muc == null) throw new IllegalStateException(com.haligali.messenger.util.Str.get(R.string.xmpp_room_unavailable));
                    if (!muc.isJoined()) joinChannel(peer);
                    if (!muc.isJoined()) {
                        mucManager.forgetRoom(peer);
                        muc = mucFor(peer);
                        if (muc != null && !muc.isJoined()) joinChannel(peer);
                    }
                    if (muc == null || !muc.isJoined()) throw new IllegalStateException(com.haligali.messenger.util.Str.get(R.string.xmpp_join_room_failed));
                    String sid = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
                    out.id = sid;
                    boolean roomEnc = com.haligali.messenger.util.ChannelSettings.encrypted(ctx, peer);
                    if (roomEnc) {
                        boolean groupRoom = !com.haligali.messenger.data.ChatStore.isChannel(peer);
                        boolean omemoOk = com.haligali.messenger.util.OmemoSupport.get().mucSupportsOmemo(muc);
                        if (!omemoOk) {
                            com.haligali.messenger.util.DiagLog.w("MUC",
                                    "OMEMO probe negative for album room " + peer
                                            + (groupRoom ? ", group send will fail closed" : ", trying send anyway"));
                        }
                        try {
                            if ((omemoOk || !groupRoom) && com.haligali.messenger.util.OmemoSupport.get()
                                    .sendOmemoToMuc(conn, muc, body, sid, out.expiresAt)) {
                                out.encrypted = true;
                                out.status = 1;
                                com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, 1);
                                return out;
                            }
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("MUC", "OMEMO MUC album send threw " + peer + ": " + t);
                        }
                        // Group probe negative: do not silently drop encryption.
                        // Leave the room flag as-is and tell the user instead of
                        // sending plaintext and disabling the setting forever.
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, -1);
                        emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_group_enc_album));
                        return out;
                    }
                    org.jivesoftware.smack.packet.MessageBuilder mb =
                            org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(sid)
                                    .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
                    mb.setBody(body);
                    if (out.expiresAt > 0L) {
                        try { mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                                "expire", EXPIRE_NS).addAttribute("at", String.valueOf(out.expiresAt)).build()); }
                        catch (Throwable t) {
                            // A post without its expiry notice never disappears
                            // on the peer, so the failure is worth naming.
                            com.haligali.messenger.util.DiagLog.w("SEND", "expiry not attached: " + t);
                        }
                    }
                    addReplyBlock(mb, replyToId, peer, replyPreview);
                    muc.sendMessage(mb);
                    out.encrypted = false;
                    out.status = 1;
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, 1);
                    return out;
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.e("SEND", "muc album failed: " + t);
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                    emitError(com.haligali.messenger.util.Str.get(R.string.toast_not_sent, describe(t)));
                    return out;
                }
            }
            boolean wireEncryptOn = com.haligali.messenger.util.ChannelSettings
                    .chatEncryption(ctx, peer);
            try {
                if (wireEncryptOn && com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(peer)) {
                    String sid = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
                    if (com.haligali.messenger.util.OmemoSupport.get().sendOmemo(c, peer, body, sid, replyToId, peer, xmlSafe(replyPreview), out.expiresAt)) {
                        out.id = sid;
                        out.encrypted = true;
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, 0);
                        announceKey(peer);
                        com.haligali.messenger.util.DiagLog.i("SEND", "album sent via OMEMO id=" + sid);
                        return out;
                    }
                }
            } catch (Throwable omemoErr) {
                com.haligali.messenger.util.DiagLog.w("SEND", "OMEMO album send failed, fallback: " + omemoErr);
            }
            PublicKey recipient = wireEncryptOn ? contactPublicKey(normalizeJid(peer)) : null;
            String wire;
            boolean encrypted;
            if (recipient != null) {
                try { wire = crypto.encryptFor(body, recipient); encrypted = true; }
                catch (GeneralSecurityException e) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "media encryption failed, not sending: " + e);
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_attachment));
                    return out;
                }
            } else {
                // Fail closed: never leak media plaintext when encryption is on.
                if (wireEncryptOn) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "no key for media peer, not sending plaintext");
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
                    announceKey(peer, true);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_attachment));
                    return out;
                }
                wire = body;
                encrypted = false;
            }
            String stanzaId = out.id != null ? out.id : java.util.UUID.randomUUID().toString();
            out.id = stanzaId;
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                    .ofType(Message.Type.chat)
                    .setBody(wire)
                    .build();
            msg.setStanzaId(stanzaId);
            addReplyExtensions(msg, peer, replyToId, replyPreview, !encrypted);
            try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(msg); } catch (Throwable ignored) {}
            c.sendStanza(msg);
            com.haligali.messenger.data.ChatStore.updateMediaLocal(out.id, out.mediaLocalPath, out.imageUri);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.e("SEND", "album failed: " + t);
            com.haligali.messenger.data.ChatStore.updateUploadProgress(out.id, -1, false);
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, out.id, -1);
            emitError(com.haligali.messenger.util.Str.get(R.string.toast_not_sent, describe(t)));
            com.haligali.messenger.util.ResendWorker.enqueue(ctx);
        }
        return out;
    }

    /** Retry sending an already-uploaded media descriptor. */
    public boolean resendMediaDescriptor(@Nullable Msg msg) {
        if (msg == null || msg.mediaUrl == null || msg.mediaKey == null) return false;
        try {
            connectionManager.ensureConnectedBlocking();
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                // Wait for (re)connection like sendMedia does: right after a
                // voice upload the socket may still be re-authenticating, and
                // a single check used to drop sticker descriptors for good.
                for (int i = 0; i < 40; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    c = conn;
                    if (c != null && c.isConnected() && c.isAuthenticated()) break;
                    if (i % 10 == 0) connectionManager.ensureConnectedBlocking();
                }
                c = conn;
            }
            if (c == null || !c.isConnected() || !c.isAuthenticated()) {
                com.haligali.messenger.util.DiagLog.w("SEND",
                        "descriptor no connection peer=" + msg.peer);
                emitError("not connected");
                return false;
            }
            String peer = bare(msg.peer);
            com.haligali.messenger.util.MediaStore.UploadResult up =
                    new com.haligali.messenger.util.MediaStore.UploadResult(msg.mediaUrl, msg.mediaKey);
            String body = com.haligali.messenger.util.MediaStore.buildMediaBody(msg.mediaKind, up, msg.mime,
                    msg.fileName, msg.durationMs, msg.waveform,
                    (msg.text != null && !msg.text.startsWith("📎") && !msg.text.startsWith("🎬") && !msg.text.startsWith("📷") && !msg.text.startsWith("🎤")) ? msg.text : "",
                    msg.original, msg.replyToId, msg.replyPreview, msg.mediaWidth, msg.mediaHeight);
            boolean wireEncryptOn = com.haligali.messenger.util.ChannelSettings
                    .chatEncryption(ctx, peer);
            try {
                if (wireEncryptOn && com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(peer)) {
                    String sid = (msg.id != null && !msg.id.isEmpty()) ? msg.id : java.util.UUID.randomUUID().toString();
                    if (com.haligali.messenger.util.OmemoSupport.get().sendOmemo(c, peer, body, sid, msg.replyToId, peer, xmlSafe(msg.replyPreview))) {
                        com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, sid, 0);
                        com.haligali.messenger.data.ChatStore.updateUploadProgress(sid, -1, false);
                        announceKey(peer);
                        com.haligali.messenger.util.DiagLog.i("SEND", "media retry sent via OMEMO id=" + sid);
                        return true;
                    }
                }
            } catch (Throwable omemoErr) {
                com.haligali.messenger.util.DiagLog.w("SEND", "OMEMO media retry failed, fallback: " + omemoErr);
            }
            PublicKey recipient = wireEncryptOn ? contactPublicKey(normalizeJid(peer)) : null;
            String wire;
            if (recipient != null) wire = crypto.encryptFor(body, recipient);
            else {
                // Fail closed: do not degrade a retry to plaintext.
                if (wireEncryptOn) {
                    com.haligali.messenger.util.DiagLog.w("SEND", "no key on media retry, not sending plaintext");
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, msg.id, -1);
                    announceKey(peer, true);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_unavailable_attachment));
                    return false;
                }
                wire = body;
            }
            String stanzaId = (msg.id != null && !msg.id.isEmpty()) ? msg.id : java.util.UUID.randomUUID().toString();
            Message stanza = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                    .ofType(Message.Type.chat)
                    .setBody(wire)
                    .build();
            stanza.setStanzaId(stanzaId);
            addReplyExtensions(stanza, peer, msg.replyToId, msg.replyPreview, recipient == null);
            if (msg.timestamp > 0L && System.currentTimeMillis() - msg.timestamp > 30_000L) {
                try { stanza.addExtension(new org.jivesoftware.smackx.delay.packet.DelayInformation(new java.util.Date(msg.timestamp))); } catch (Throwable ignored) {}
            }
            try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(stanza); } catch (Throwable ignored) {}
            try { stanza.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("markable", "urn:xmpp:chat-markers:0")); } catch (Throwable ignored) {}
            c.sendStanza(stanza);
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 0);
            com.haligali.messenger.data.ChatStore.updateUploadProgress(stanzaId, -1, false);
            return true;
        } catch (Throwable t) {
            emitError(describe(t));
            return false;
        }
    }

    public void sendChatState(@NonNull String toBareJid, @NonNull String state) {
        // Typing/composing indicators for a MUC room are not part of our
        // protocol: sending a private type=chat stanza to the room address is
        // rejected by the server with `not-acceptable`. Rooms never show
        // per-member typing anyway, so just skip them.
        String peer = bare(toBareJid);
        if (isConferenceJid(peer)) return;
        // Email gateway peers are plain SMTP mailboxes; chat states are not
        // meaningful for email and must not be converted into outbound mail.
        if (isEmailPeer(peer)) return;
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        // Typing privacy (device-local): "composing" is simply never sent.
        if ("composing".equals(state) && ctx != null
                && !com.haligali.messenger.util.PrivacyPrefs.isTypingOn(ctx)) return;
        try {
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(bare(toBareJid)))
                    .ofType(Message.Type.chat)
                    .build();
            msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement(state, "http://jabber.org/protocol/chatstates"));
            c.sendStanza(msg);
        } catch (Throwable t) {
            // Typing indicators are cosmetic: a failed one is not worth an
            // error dialog, but it explains a peer that never shows "typing".
            com.haligali.messenger.util.DiagLog.w("CHATSTATE",
                    "chat state not sent to " + toBareJid + ": " + t);
        }
    }

    /**
     * Re-send an already stored outgoing text Msg preserving its stanza id and
     * original timestamp (as an XEP-0203 delay stamp when it is old). The local
     * copy is kept untouched, so the sender's thread does not move either.
     */
    private boolean sendExistingTextMessage(com.haligali.messenger.model.Msg m) {
        String stanzaId = (m.id != null && !m.id.isEmpty()) ? m.id : java.util.UUID.randomUUID().toString();
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) return false;
            String peer = normalizeJid(m.peer);
            boolean encryptOn = com.haligali.messenger.util.ChannelSettings.chatEncryption(ctx, peer);
            if (encryptOn && com.haligali.messenger.util.OmemoSupport.get().contactSupportsOmemo(peer)) {
                String preview = m.replyPreview == null ? null : xmlSafe(m.replyPreview);
                if (com.haligali.messenger.util.OmemoSupport.get().sendOmemo(
                        c, peer, m.text, stanzaId, m.replyToId, peer, preview, m.expiresAt)) {
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 0);
                    announceKey(peer);
                    com.haligali.messenger.util.DiagLog.i("SEND", "resent existing via OMEMO id=" + stanzaId);
                    return true;
                }
            }
            PublicKey recipient = encryptOn ? contactPublicKey(peer) : null;
            String body;
            if (recipient != null) {
                try {
                    body = crypto.encryptFor(m.text, recipient);
                } catch (GeneralSecurityException e) {
                    // Fail closed (audit #3): keep the stored copy unsent rather
                    // than letting a retry degrade it to plaintext.
                    com.haligali.messenger.util.DiagLog.w("SEND", "ECDH encryption failed for stored message, not sending: " + e);
                    return false;
                }
            } else if (encryptOn) {
                com.haligali.messenger.util.DiagLog.w("SEND", "no key for stored message, not sending plaintext");
                announceKey(peer);
                return false;
            } else {
                body = m.text;
            }
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(peer))
                    .ofType(Message.Type.chat)
                    .setBody(body)
                    .build();
            msg.setStanzaId(stanzaId);
            if (m.timestamp > 0L && System.currentTimeMillis() - m.timestamp > 30_000L) {
                try { msg.addExtension(new org.jivesoftware.smackx.delay.packet.DelayInformation(new java.util.Date(m.timestamp))); } catch (Throwable ignored) {}
            }
            addReplyBlock(msg, m.replyToId, peer, m.replyPreview, recipient == null);
            addExpiry(msg, m.expiresAt);
            try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(msg); } catch (Throwable ignored) {}
            try { msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("markable", "urn:xmpp:chat-markers:0")); } catch (Throwable ignored) {}
            c.sendStanza(msg);
            com.haligali.messenger.data.ChatStore.updateMessageStatus(peer, stanzaId, 0);
            com.haligali.messenger.util.DiagLog.i("SEND", "resent existing id=" + stanzaId + " to=" + peer);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND", "resend existing failed id=" + stanzaId + ": " + describe(t));
            try { com.haligali.messenger.data.ChatStore.updateMessageStatus(m.peer, stanzaId, -1); } catch (Throwable ignored) {}
            return false;
        }
    }

    public void resendPendingNow() {
        try {
            connectionManager.ensureConnectedBlocking();
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) return;
        } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("SEND", "resendPendingNow connect failed: " + t); return; }
        try {
            java.util.List<com.haligali.messenger.model.Msg> failed = com.haligali.messenger.data.ChatStore.failedOutgoingTextMessages();
            java.util.List<com.haligali.messenger.model.Msg> pending = com.haligali.messenger.data.ChatStore.pendingOutgoingTextMessages();
            java.util.List<com.haligali.messenger.model.Msg> pendingMedia = com.haligali.messenger.data.ChatStore.pendingOutgoingMediaMessages();
            // A pending send older than the auto-resend window will never be
            // retried automatically: mark it failed so the UI shows an honest
            // "not delivered" state (with manual retry) instead of spinning
            // as "sending" forever. Copies the server accepted are already
            // status 1 by now (syncMam marks them on authenticated()).
            long staleLimit = System.currentTimeMillis() - 30L*60*1000L;
            for (com.haligali.messenger.model.Msg m : pending) {
                if (m != null && m.id != null && !m.id.isEmpty() && m.timestamp < staleLimit) {
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(m.peer, m.id, -1);
                }
            }
            java.util.ArrayList<com.haligali.messenger.model.Msg> all = new java.util.ArrayList<>();
            all.addAll(failed);
            all.addAll(pending);
            int n = 0;
            for (com.haligali.messenger.model.Msg m : all) {
                if (n++ > 20) break;
                if (m == null || m.peer == null || m.text == null) continue;
                // Never auto-resend bot commands (/help, /token, ...): bots reply
                // per delivery, so a relogin resend loop spammed HELP replies
                // and churned previews. The user can simply tap again.
                if (com.haligali.messenger.util.Usernames.isBot(m.peer)) continue;
                // Only retry a recent send. A message that is still status==0 after
                // half an hour almost certainly reached the server (it is in MAM);
                // re-sending it for 24h turned a missed receipt into a resend storm:
                // the server archive held up to 14 copies of the same stanza id,
                // which then filled MAM pages and hid genuinely missing messages.
                if (m.timestamp < System.currentTimeMillis() - 30L*60*1000) continue;
                // Re-send the stored Msg as-is (same stanza id + original timestamp
                // as a delay stamp). Deleting and re-sending via sendMessage used
                // to mint a fresh UUID and a fresh timestamp, so a queue flush
                // arrived as a burst of brand-new messages at receive time and any
                // copy that had actually reached the peer before was duplicated.
                sendExistingTextMessage(m);
            }
            int rn = 0;
            for (com.haligali.messenger.model.Msg m : com.haligali.messenger.data.ChatStore.pendingOutgoingRoomTextMessages()) {
                if (rn++ > 10) break;
                if (m == null || m.peer == null || m.id == null) continue;
                if (m.timestamp < System.currentTimeMillis() - 30L*60*1000) {
                    com.haligali.messenger.data.ChatStore.updateMessageStatus(m.peer, m.id, -1);
                    continue;
                }
                resendRoomMessage(m);
            }
            int mn = 0;
            for (com.haligali.messenger.model.Msg m : pendingMedia) {
                if (mn++ > 10) break;
                if (m == null || m.peer == null) continue;
                if (m.timestamp < System.currentTimeMillis() - 2L*60*60*1000) continue;
                resendMediaDescriptor(m);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND", "resendPendingNow failed: " + t);
        }
    }

    void resendFailedTextMessages() {
        new Thread(() -> {
            try { Thread.sleep(1500); } catch (Throwable ignored) {}
            resendPendingNow();
        }, "resend-failed").start();
    }

    /**
     * Re-post a stored queued room message with its original stanza id, so a
     * post made without a connection keeps one bubble and one server copy.
     */
    private boolean resendRoomMessage(@NonNull com.haligali.messenger.model.Msg m) {
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isConnected() || !c.isAuthenticated()) return false;
            if (m.peer == null || m.text == null) return false;
            String roomJid = m.peer;
            String stanzaId = m.id;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            if (!muc.isJoined()) return false;
            boolean encrypted = com.haligali.messenger.util.ChannelSettings.encrypted(ctx, roomJid);
            if (encrypted) {
                if (!com.haligali.messenger.util.OmemoSupport.get()
                        .sendOmemoToMuc(c, muc, m.text, stanzaId, m.expiresAt)) return false;
            } else {
                org.jivesoftware.smack.packet.MessageBuilder mb =
                        org.jivesoftware.smack.packet.StanzaBuilder.buildMessage(stanzaId)
                                .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
                mb.setBody(m.text);
                addCommentsBlock(mb, roomJid);
                addReplyBlock(mb, m.replyToId, roomJid, m.replyPreview);
                if (m.expiresAt > 0L) {
                    try { mb.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                            "expire", EXPIRE_NS).addAttribute("at", String.valueOf(m.expiresAt)).build()); }
                    catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("MUC", "resent post expiry not attached: " + t);
                    }
                }
                if (m.silent) {
                    try { mb.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement(
                            "silent", "urn:haligali:channel:0")); }
                    catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.w("MUC", "resent post silent flag not attached: " + t);
                    }
                }
                muc.sendMessage(mb);
            }
            ChatStore.updateMessageStatus(roomJid, stanzaId, 0);
            com.haligali.messenger.util.DiagLog.i("MUC", "resent queued room post id=" + stanzaId);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "room resend failed id=" + m.id + ": " + t);
            return false;
        }
    }

    /** Send XEP-0333 chat marker: displayed. */
    public void sendDisplayed(@NonNull String toBareJid, @Nullable String stanzaId) {
        if (stanzaId == null || stanzaId.isEmpty()) return;
        // Read-receipt privacy (device-local): suppress the marker entirely.
        if (ctx != null && !com.haligali.messenger.util.PrivacyPrefs.isReadReceiptsOn(ctx)) return;
        // A room is not a peer: a private (type=chat) stanza to the room address
        // is rejected with `not-acceptable`. Broadcast the marker inside the
        // room instead, so the author of the post gets green read ticks.
        // Bridged rooms have their own receipt path (sendBridgeReadReceipt).
        String roomTarget = bare(toBareJid);
        // Email gateway peers are plain SMTP mailboxes (no XMPP read receipts).
        // Sending markers to them makes no sense and the gateway may convert
        // unknown/empty message stanzas into outbound emails.
        if (isEmailPeer(roomTarget)) return;
        if (isConferenceJid(roomTarget)) {
            if (ctx != null && ChatStore.isBridgePeer(roomTarget)) return;
            try {
                org.jivesoftware.smackx.muc.MultiUserChat room = mucFor(roomTarget);
                if (room == null || !room.isJoined()) return;
                org.jivesoftware.smack.packet.MessageBuilder marker =
                        org.jivesoftware.smack.packet.StanzaBuilder
                                .buildMessage(java.util.UUID.randomUUID().toString())
                                .ofType(org.jivesoftware.smack.packet.Message.Type.groupchat);
                marker.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement
                        .builder("displayed", "urn:xmpp:chat-markers:0")
                        .addAttribute("id", stanzaId)
                        .build());
                room.sendMessage(marker);
                com.haligali.messenger.util.DiagLog.i("SEND",
                        "displayed marker to room=" + roomTarget + " id=" + stanzaId);
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("SEND",
                        "room displayed marker failed to=" + roomTarget + ": " + t);
            }
            return;
        }
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        try {
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(bare(toBareJid)))
                    .ofType(Message.Type.chat)
                    .build();
            // Own id, so a rejected marker error never maps to a real message.
            msg.setStanzaId(java.util.UUID.randomUUID().toString());
            org.jivesoftware.smack.packet.StandardExtensionElement ext =
                    org.jivesoftware.smack.packet.StandardExtensionElement.builder("displayed", "urn:xmpp:chat-markers:0")
                            .addAttribute("id", stanzaId)
                            .build();
            msg.addExtension(ext);
            c.sendStanza(msg);
            com.haligali.messenger.util.DiagLog.i("SEND", "displayed marker to=" + bare(toBareJid) + " id=" + stanzaId);
        } catch (Throwable t) {
            // Read markers are best-effort; a lost one only leaves the peer's
            // checkmarks behind, so this stays a warning, not an error.
            com.haligali.messenger.util.DiagLog.w("SEND", "displayed marker failed to=" + bare(toBareJid) + ": " + t);
        }
    }

    /**
     * Send a read receipt for a bridged Telegram room as an MUC control.
     * Telegram only knows message ids, so the relay worker translates the
     * Hydra stanza id and calls send_read_acknowledge there.
     */
    public void sendBridgeReadReceipt(@NonNull String roomJid, @Nullable String stanzaId) {
        if (stanzaId == null || stanzaId.isEmpty()) return;
        if (ctx != null && !com.haligali.messenger.util.PrivacyPrefs.isReadReceiptsOn(ctx)) return;
        String room = normalizeJid(roomJid);
        if (!isConferenceJid(room)) return;
        if (!sendControlStanza(room, READ_PREFIX + stanzaId)) return;
        com.haligali.messenger.util.DiagLog.i("SEND", "bridge read receipt to=" + room + " id=" + stanzaId);
    }

    /** Send a raw (already-prepared) body, e.g. encrypted orders. */
    public boolean sendRawBody(@NonNull String toBareJid, @NonNull String body) {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isConnected()) return false;
        try {
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(bare(toBareJid)))
                    .ofType(Message.Type.chat)
                    .setBody(body)
                    .build();
            c.sendStanza(msg);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND", "sendRawBody failed to=" + toBareJid + ": " + t);
            return false;
        }
    }

    void announceKey(String peerBare) { announceKey(peerBare, false); }

    /** Timestamp of the last key reply per peer (prevents announce ping-pong). */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> keyReplyAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Whether the last key we sent to this peer was itself a reply. */
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> lastKeyAnnounceWasReply =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long KEY_REPLY_INTERVAL_MS = 10_000L;
    /** Proactive key shares are rare; key loss is handled by forced paths. */
    private static final long KEY_ANNOUNCE_INTERVAL_MS = 10L * 60L * 1000L;

    /**
     * Answer a peer's key announcement only if our previous message to them
     * was not itself a reply. Without this both sides answered every unchanged
     * announcement forever (10s loop), flooding the archive and MAM replay.
     * Forced announces (missing key, decrypt failure, key change) reset the
     * flag so a genuine lost-key request still gets an answer.
     */
    boolean shouldReplyKeyAnnouncement(@Nullable String peerBare) {
        if (peerBare == null || peerBare.isEmpty()) return false;
        return !Boolean.TRUE.equals(lastKeyAnnounceWasReply.get(peerBare));
    }

    void announceKeyReply(String peerBare) {
        if (peerBare == null || peerBare.isEmpty()) return;
        announceKeyInternal(peerBare, true, true);
    }

    /**
     * Clear this chat for both participants. Local history is removed
     * immediately; a custom XMPP control message asks the other client to do
     * the same. Persistent clear markers also filter older server MAM replays.
     */
    public boolean clearChatHistory(@Nullable String peerBareJid) {
        String peer = peerBareJid == null ? "" : bare(peerBareJid).trim();
        if (peer.isEmpty()) return false;
        long clearTimestamp = System.currentTimeMillis();
        applyClearedChat(peer, clearTimestamp);
        // Send off the UI thread: waiting for a flapping connection must not
        // block the UI, and a dropped control must be retried / queued so the
        // clear reaches the peer on a later login instead of staying local.
        final String body = CLEAR_PREFIX + clearTimestamp;
        final String target = normalizeJid(peer);
        sendControlReliableAsync(target, body, "CLEAR");
        return true;
    }

    /**
     * Build + send one control stanza (HGCLEAR1/HGDEL1/...). False when not connected.
     *
     * <p>Direct (non-conference) controls are encrypted with the peer's HGENC1
     * key when we have one, so the server only sees ciphertext metadata-wise
     * indistinguishable from chat traffic. Already-encrypted bodies (HGEDIT1
     * wire) pass through untouched; conference controls stay plaintext (MUC
     * listener handles them, and there is no single peer key). Without a peer
     * key we fall back to the historical plaintext control — it carries no
     * message content — and a failed encryption queues the body for retry
     * instead of leaking it (fail closed, see sendControlReliableAsync).</p>
     */
    private boolean sendControlStanza(String peer, String body) {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return false;
        String wireBody = body;
        if (!isConferenceJid(peer) && crypto.isReady()
                && body != null && !body.startsWith(com.haligali.messenger.util.Crypto.ENC_PREFIX)) {
            PublicKey recipient = contactPublicKey(normalizeJid(peer));
            if (recipient != null) {
                try {
                    wireBody = crypto.encryptFor(body, recipient);
                } catch (GeneralSecurityException e) {
                    com.haligali.messenger.util.DiagLog.w("SEND",
                            "control encryption failed peer=" + peer + ", queueing instead of plaintext: " + e);
                    return false;
                }
            }
        }
        try {
            Message.Type type = isConferenceJid(peer) ? Message.Type.groupchat : Message.Type.chat;
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(peer))
                    .ofType(type)
                    .setBody(wireBody)
                    .build();
            msg.setStanzaId(java.util.UUID.randomUUID().toString());
            // Read receipts and bridge errors are live-only metadata: keep them
            // out of MAM so they never replay into chat history as bubbles.
            if (isConferenceJid(peer) && body != null
                    && (body.startsWith(READ_PREFIX) || body.startsWith(BRIDGE_ERR_PREFIX))) {
                msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement(
                        "no-store", "urn:xmpp:hints"));
                msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement(
                        "no-permanent-store", "urn:xmpp:hints"));
            }
            c.sendStanza(msg);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND", "control stanza send failed peer=" + peer + ": " + t);
            return false;
        }
    }

    /** Bot inline-keyboard callback: tell the bot peer which button was pressed (plain control, like HGDEL1). */
    public void sendCallbackTo(@NonNull String peer, @NonNull String msgId, @NonNull String data) {
        botManager.sendCallbackTo(peer, msgId, data);
    }

    /** Send a BotFather command as the signed-in owner (profile management in the app). */
    public boolean sendBotFatherCommand(@NonNull String text) {
        return botManager.sendBotFatherCommand(text);
    }

    /** Report a message to the moderation queue (BotFather stores it for the admin panel). */
    public void reportMessage(@NonNull Msg msg, @NonNull String reason, @NonNull String comment) {
        botManager.reportMessage(msg, reason, comment);
    }

    /** Report a whole user/channel (no specific message). True when queued to the bot. */
    public boolean reportTarget(@NonNull String targetJid, @NonNull String roomJid, @NonNull String reason, @NonNull String comment) {
        return botManager.reportTarget(targetJid, roomJid, reason, comment);
    }

    /** Rate a bot 1..5; BotFather stores one rating per user (HGRATE1 control). */
    public void sendBotRating(@NonNull String botName, int score) {
        botManager.sendBotRating(botName, score);
    }

    /** Outcast (room-banned) bare JIDs of a room. */
    @NonNull public java.util.List<String> roomOutcasts(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null || roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            for (org.jivesoftware.smackx.muc.Affiliate a : muc.getOutcasts()) {
                try {
                    org.jxmpp.jid.Jid j = a.getJid();
                    if (j != null) out.add(j.asBareJid().toString());
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "outcasts failed " + roomJid + ": " + t);
        }
        return out;
    }

    /** Unban a room outcast by granting member affiliation (outcast -> member). */
    public boolean unbanRoomUser(@Nullable String roomJid, @Nullable String jid) {
        if (roomJid == null || jid == null) return false;
        try {
            if (!com.haligali.messenger.util.Permissions.canBan(channelRole(roomJid))) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            org.jxmpp.jid.EntityBareJid bare = org.jxmpp.jid.impl.JidCreate.entityBareFrom(normalizeJid(jid));
            muc.revokeMembership(bare);
            com.haligali.messenger.util.DiagLog.i("MUC", "unbanned " + bare + " in " + roomJid);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "unban failed " + jid + ": " + t);
            return false;
        }
    }

    /** Grant/revoke voice for an occupant nick (mute in moderated rooms). */
    public boolean setRoomVoice(@Nullable String roomJid, @Nullable String jid, boolean voice) {
        if (roomJid == null || jid == null) return false;
        try {
            String actor = channelRole(roomJid);
            if (!com.haligali.messenger.util.Permissions.canKick(actor)
                    || !com.haligali.messenger.util.Permissions.canModerateTarget(actor, roomMemberRole(roomJid, jid))) return false;
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return false;
            if (!muc.isJoined()) joinChannel(roomJid);
            org.jxmpp.jid.EntityFullJid occupant = roomOccupantJid(roomJid, jid);
            if (occupant == null) return false;
            org.jxmpp.jid.parts.Resourcepart rp = occupant.getResourcepart();
            if (voice) muc.grantVoice(rp);
            else muc.revokeVoice(rp);
            com.haligali.messenger.util.DiagLog.i("MUC", (voice ? "unmuted " : "muted ") + rp + " in " + roomJid);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "voice toggle failed " + jid + ": " + t);
            return false;
        }
    }


    /**
     * Reliable control delivery: wait briefly for a reconnecting connection
     * (sessions flap on battery-optimised phones), then fall back to a
     * persisted pending queue flushed after the next login.
     */
    void sendControlReliableAsync(final String peer, final String body, final String tag) {
        new Thread(() -> {
            connectionManager.ensureConnectedQuietly();
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isAuthenticated()) {
                for (int i = 0; i < 25; i++) {
                    try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    c = conn;
                    if (c != null && c.isAuthenticated()) break;
                    if (i % 5 == 0) connectionManager.ensureConnectedQuietly();
                }
            }
            if (sendControlStanza(peer, body)) {
                com.haligali.messenger.util.DiagLog.i(tag, "control sent peer=" + peer);
            } else {
                queuePendingControl(peer, body);
                com.haligali.messenger.util.DiagLog.w(tag, "control queued (pending) peer=" + peer);
            }
        }, "hg-control-send").start();
    }

    private void queuePendingControl(String peer, String body) {
        try {
            android.content.SharedPreferences sp = ctx.getSharedPreferences("hg_pending_controls", android.content.Context.MODE_PRIVATE);
            org.json.JSONArray a = new org.json.JSONArray(sp.getString("list", "[]"));
            String entry = peer + "\t" + body;
            for (int i = 0; i < a.length(); i++) if (entry.equals(a.optString(i))) return;
            a.put(entry);
            sp.edit().putString("list", a.toString()).apply();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("SEND", "queuePendingControl failed peer=" + peer + ": " + t);
        }
    }

    /** Resend controls queued while offline; called after login. */
    void flushPendingControls() {
        try {
            android.content.SharedPreferences sp = ctx.getSharedPreferences("hg_pending_controls", android.content.Context.MODE_PRIVATE);
            org.json.JSONArray a = new org.json.JSONArray(sp.getString("list", "[]"));
            if (a.length() == 0) return;
            org.json.JSONArray remaining = new org.json.JSONArray();
            for (int i = 0; i < a.length(); i++) {
                String entry = a.optString(i, "");
                int tab = entry.indexOf('\t');
                boolean sent = false;
                if (tab > 0) {
                    sent = sendControlStanza(entry.substring(0, tab), entry.substring(tab + 1));
                }
                if (!sent && tab > 0) remaining.put(entry);
            }
            sp.edit().putString("list", remaining.toString()).apply();
            com.haligali.messenger.util.DiagLog.i("CLEAR", "pending controls flushed, remaining=" + remaining.length());
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("CLEAR", "flushPendingControls failed: " + t);
        }
    }

    /**
     * Tell the other client that this side switched end-to-end encryption on or
     * off. The body is a control marker, not a chat message, so it is never
     * shown in the thread.
     */
    public boolean sendEncryptionState(@Nullable String peerBareJid, boolean on) {
        String peer = peerBareJid == null ? "" : bare(peerBareJid).trim();
        if (peer.isEmpty()) return false;
        // Rooms use their own OMEMO config; a direct-chat control stanza sent
        // to a room bare JID is rejected by the server with an error stanza.
        if (isConferenceJid(peer)) return false;
        if ("events".equals(com.haligali.messenger.util.Usernames.localpart(peer))) return false;
        // The screen sends this on every open to reconcile with the peer. When
        // the value did not change there is nothing to reconcile: repeating it
        // filled the archive with hundreds of identical controls (MAM replay
        // then made it look like the peer kept toggling encryption).
        Boolean alreadySent = lastEncStateSent.get(peer);
        if (alreadySent != null && alreadySent == on) return true;
        connectionManager.ensureConnectedQuietly();
        // Wait briefly for an in-progress connect/reconnect instead of dropping
        // the state update (which left the peer stuck on the old value).
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isConnected() || !c.isAuthenticated()) {
            for (int i = 0; i < 25; i++) {
                try { Thread.sleep(200); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                c = conn;
                if (c != null && c.isConnected() && c.isAuthenticated()) break;
                if (i % 5 == 0) connectionManager.ensureConnectedQuietly();
            }
        }
        if (c == null || !c.isConnected() || !c.isAuthenticated()) {
            com.haligali.messenger.util.DiagLog.w("CRYPTO", "encryption state not sent: not connected peer=" + peer);
            return false;
        }
        try {
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(normalizeJid(peer)))
                    .ofType(Message.Type.chat)
                    .setBody(ENC_PREFIX + (on ? "on" : "off"))
                    .build();
            msg.setStanzaId(java.util.UUID.randomUUID().toString());
            c.sendStanza(msg);
            lastEncStateSent.put(peer, on);
            com.haligali.messenger.util.DiagLog.i("CRYPTO", "encryption state sent peer=" + peer
                    + " on=" + on);
            return true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("CRYPTO", "encryption state failed: " + t);
            return false;
        }
    }

    /** Last encryption on/off value already put on the wire for a peer. */
    private final java.util.concurrent.ConcurrentHashMap<String, Boolean> lastEncStateSent =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Announce our public key to a peer (rate limited). Used to start key exchange. */
    public void announceKeyTo(@Nullable String peerBareJid) {
        String peer = peerBareJid == null ? "" : bare(peerBareJid).trim();
        if (peer.isEmpty()) return;
        try { announceKey(peer, false); } catch (Throwable ignored) {}
    }

    /** Apply a local or remotely received clear marker; returns false if already applied. */
    boolean applyClearedChat(String peer, long clearTimestamp) {
        if (peer == null || peer.isEmpty() || clearTimestamp <= 0L) return false;
        // A peer's clock can be ahead of ours. Honouring a future stamp would hide
        // every message that arrives before that date — including messages the
        // user has not received yet. Clamp to our own clock.
        long nowTs = System.currentTimeMillis();
        if (clearTimestamp > nowTs) clearTimestamp = nowTs;
        String p = peer.trim();
        long previous = com.haligali.messenger.util.ClearedStore.get(ctx, p);
        if (clearTimestamp <= previous) return false;
        com.haligali.messenger.util.ClearedStore.markClearedAt(ctx, p, clearTimestamp);
        ChatStore.clearMessages(p);
        try { com.haligali.messenger.util.PinnedStore.clear(ctx, p); } catch (Throwable ignored) {}
        try { com.haligali.messenger.util.PinnedSync.pushPeerAsync(ctx, p); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("PINS", "push schedule failed: " + t); }
        com.haligali.messenger.util.DiagLog.i("CLEAR", "chat cleared peer=" + p + " at=" + clearTimestamp);
        return true;
    }

    /**
     * Share our public key with a peer.
     *
     * <p>Rate limited, because both clients used to answer every key announcement with their
     * own key - that produced an endless ping-pong (13k control stanzas in the server archive,
     * which also buried real history in MAM pages).</p>
     */
    public void announceKey(@NonNull String peerBare, boolean force) {
        announceKeyInternal(peerBare, force, false);
    }

    private void announceKeyInternal(@Nullable String peerBare, boolean force, boolean isReply) {
        AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return;
        if (!crypto.isReady()) {
            com.haligali.messenger.util.DiagLog.w("KEY", "key announcement skipped, crypto not ready peer=" + peerBare);
            return;
        }
        // Key announcements are 1:1 only. Sending HGKEY1 to a MUC/groupchat leaks
        // a visible control message to all participants (and MUC OMEMO uses device
        // lists, not HGKEY1 chat messages).
        if (peerBare == null || isConferenceJid(peerBare)) return;
        // The "events" peer is a server service, not an account: an announcement
        // there is rejected with service-unavailable and only fills the log.
        if ("events".equals(com.haligali.messenger.util.Usernames.localpart(peerBare))) return;
        long now = System.currentTimeMillis();
        if (!force) {
            Long last = keyAnnounceAt.get(peerBare);
            if (last != null && now - last < KEY_ANNOUNCE_INTERVAL_MS) return;
        } else {
            Long lastReply = keyReplyAt.get(peerBare);
            if (lastReply != null && now - lastReply < KEY_REPLY_INTERVAL_MS) return;
        }
        keyAnnounceAt.put(peerBare, now);
        keyReplyAt.put(peerBare, now);
        lastKeyAnnounceWasReply.put(peerBare, isReply);
        try {
            Message key = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(peerBare))
                    .ofType(Message.Type.chat)
                    .setBody(crypto.keyAnnouncement())
                    .build();
            c.sendStanza(key);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "key announcement send failed peer=" + peerBare + ": " + t);
        }
    }

    /**
     * Delete-for-all: tombstone locally, then notify the peer with an
     * HGDEL1 control stanza. The control is archived by MAM like any other
     * message, so an offline peer still retracts on next sync.
     */
    public void deleteMessageForAll(@Nullable String peer, @Nullable String msgId) {
        if (peer == null || msgId == null || msgId.isEmpty()) return;
        String normalized = normalizeJid(peer);
        com.haligali.messenger.data.ChatStore.deleteMessageForAll(normalized, msgId);
        sendRetraction(normalized, msgId);
    }

    /**
     * Standard XEP-0424 message retraction element, sent alongside the
     * reliable HGDEL1 control: other XMPP clients tombstone on the standard
     * element, ours tombstone on either. Moderators retracting someone
     * else's message mark it moderated (XEP-0425).
     */
    private static final class RetractExt implements org.jivesoftware.smack.packet.ExtensionElement {
        private final String id;
        private final boolean moderated;

        RetractExt(String id, boolean moderated) {
            this.id = id == null ? "" : id;
            this.moderated = moderated;
        }

        @Override public String getElementName() { return "retract"; }

        @Override public String getNamespace() { return "urn:xmpp:message-retract:1"; }

        @Override public CharSequence toXML(org.jivesoftware.smack.packet.XmlEnvironment env) {
            StringBuilder buf = new StringBuilder();
            buf.append("<retract xmlns=\"urn:xmpp:message-retract:1\" id=\"");
            for (int i = 0; i < id.length(); i++) {
                char ch = id.charAt(i);
                switch (ch) {
                    case '&': buf.append("&amp;"); break;
                    case '<': buf.append("&lt;"); break;
                    case '>': buf.append("&gt;"); break;
                    case '"': buf.append("&quot;"); break;
                    case '\'': buf.append("&apos;"); break;
                    default: buf.append(ch); break;
                }
            }
            if (moderated) buf.append("\" moderated=\"true");
            buf.append("\"/>");
            return buf;
        }
    }

    private static final java.util.regex.Pattern RETRACT_TAG_RE =
            java.util.regex.Pattern.compile("<retract\\b[^>]*>");
    private static final java.util.regex.Pattern RETRACT_ID_RE =
            java.util.regex.Pattern.compile("\\bid\\s*=\\s*\"([^\"]*)\"");
    private static final java.util.regex.Pattern RETRACT_MOD_RE =
            java.util.regex.Pattern.compile("\\bmoderated\\s*=\\s*\"([^\"]*)\"");

    /**
     * Extract a standard retraction (id + moderated flag) from a stanza, or
     * null. Parsed from the stanza XML: ejabberd forwards the element
     * generically to the peer/room, so no provider registration is needed
     * for it to arrive intact (also through MAM replay).
     */
    static String[] parseRetract(org.jivesoftware.smack.packet.Message m) {
        try {
            String xml = String.valueOf(m.toXML());
            java.util.regex.Matcher tags = RETRACT_TAG_RE.matcher(xml);
            while (tags.find()) {
                String tag = tags.group();
                if (!tag.contains("urn:xmpp:message-retract:1")) continue;
                java.util.regex.Matcher ids = RETRACT_ID_RE.matcher(tag);
                if (!ids.find()) continue;
                String moderated = "false";
                java.util.regex.Matcher mm = RETRACT_MOD_RE.matcher(tag);
                if (mm.find()) moderated = mm.group(1);
                return new String[]{ids.group(1), moderated};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void sendRetraction(String peerBare, String msgId) {
        sendControlReliableAsync(peerBare, DEL_PREFIX + msgId, "DELETE");
        // Standard retraction for other clients. Best effort live send: the
        // reliable HGDEL1 above guarantees delivery to our own clients
        // (including offline via MAM), the standard element covers the rest.
        try {
            AbstractXMPPConnection c = conn;
            if (c == null || !c.isAuthenticated()) return;
            boolean moderated = false;
            try {
                com.haligali.messenger.model.Msg target =
                        com.haligali.messenger.data.ChatStore.getMessage(peerBare, msgId);
                moderated = target != null && !target.outgoing;
            } catch (Throwable t) {
                // Wrong flag only changes the wording the peer shows; the
                // retraction itself is already delivered over the reliable path.
                com.haligali.messenger.util.DiagLog.w("DELETE",
                        "retraction target lookup failed id=" + msgId + ": " + t);
            }
            Message.Type type = isConferenceJid(peerBare) ? Message.Type.groupchat : Message.Type.chat;
            Message msg = c.getStanzaFactory().buildMessageStanza()
                    .to(JidCreate.entityBareFrom(peerBare))
                    .ofType(type)
                    .addExtension(new RetractExt(msgId, moderated))
                    .build();
            msg.setStanzaId(java.util.UUID.randomUUID().toString());
            c.sendStanza(msg);
            com.haligali.messenger.util.DiagLog.i("DELETE",
                    "standard retraction sent peer=" + peerBare + " id=" + msgId + " moderated=" + moderated);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("DELETE", "standard retraction failed: " + t);
        }
    }

    /**
     * Edit one of my own sent messages: update the local copy, then notify peers
     * with an HGEDIT1 control stanza (encrypted like a normal message when a
     * recipient key is known, MAM-archived for offline peers).
     * Supports direct chats and non-encrypted group/channel rooms; media edits
     * are not supported yet.
     */
    public boolean editMessage(@Nullable String peer, @Nullable String msgId, @Nullable String newText) {
        if (peer == null || msgId == null || msgId.isEmpty() || newText == null) return false;
        String trimmed = newText.trim();
        if (trimmed.isEmpty()) return false;
        String normalized = normalizeJid(peer);
        boolean room = isConferenceJid(normalized);
        com.haligali.messenger.model.Msg orig = com.haligali.messenger.data.ChatStore.getMessage(normalized, msgId);
        if (orig == null || !orig.outgoing || orig.deletedForAll) return false;
        if (orig.mediaKind != null && !orig.mediaKind.isEmpty()) return false;
        String body;
        try {
            org.json.JSONObject payload = new org.json.JSONObject();
            payload.put("id", msgId);
            payload.put("text", trimmed);
            body = EDIT_PREFIX + payload.toString();
        } catch (Throwable t) {
            return false;
        }
        String wire = body;
        if (room) {
            // Encrypted rooms require OMEMO MUC control support; do not leak plaintext edits.
            if (com.haligali.messenger.util.ChannelSettings.encrypted(ctx, normalized)) {
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_edit_enc_group_unavailable));
                return false;
            }
        } else if (com.haligali.messenger.util.ChannelSettings.chatEncryption(ctx, normalized)) {
            PublicKey recipient = contactPublicKey(normalized);
            try {
                if (recipient != null) wire = crypto.encryptFor(body, recipient);
                else {
                    // Fail closed (audit #3): an edit must not propagate in plaintext.
                    com.haligali.messenger.util.DiagLog.w("SEND", "no key for edit, not sending plaintext");
                    announceKey(normalized, true);
                    emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_edit_not_sent));
                    return false;
                }
            } catch (GeneralSecurityException e) {
                com.haligali.messenger.util.DiagLog.w("SEND", "edit encryption failed, not sending: " + e);
                emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_edit_not_sent));
                return false;
            }
        }
        com.haligali.messenger.data.ChatStore.editMessage(normalized, msgId, trimmed);
        sendControlReliableAsync(normalized, wire, "EDIT");
        return true;
    }

    /** Reaction identity: bare JID in 1-1 chats, occupant JID in MUC rooms. */
    String myReactionKey(String peer) {
        if (peer != null && isConferenceJid(peer)) {
            String u = (username == null || username.trim().isEmpty()) ? "user" : username.trim();
            return peer + "/" + u;
        }
        return ownBareJid();
    }

    /**
     * Set my emoji reaction on a message: apply locally, then notify the peer
     * with an MAM-archived HGREACT1 control stanza (empty emoji clears).
     */
    public void setMyReaction(@Nullable String peer, @Nullable String msgId, @Nullable String emoji) {
        if (peer == null || msgId == null || msgId.isEmpty()) return;
        String normalized = normalizeJid(peer);
        String clean = emoji == null ? "" : emoji.trim();
        com.haligali.messenger.util.DiagLog.i("REACT", "set peer=" + normalized + " id=" + msgId + " emoji=" + clean);
        String myKey = myReactionKey(normalized);
        com.haligali.messenger.data.ChatStore.applyReaction(normalized, msgId, myKey, clean, myKey);
        sendControlReliableAsync(normalized, REACT_PREFIX + msgId + ":" + clean, "REACT");
    }

    /** Voter key for this user in a chat: bare JID in 1-1, occupant JID in a room. */
    @NonNull public String pollVoterKey(@NonNull String peer) {
        return myReactionKey(normalizeJid(peer));
    }

    /** Report that this member viewed a channel post; the room keeps the count. */
    public void markPostViewed(@Nullable String peer, @Nullable String msgId) {
        if (peer == null || msgId == null || msgId.isEmpty()) return;
        sendControlReliableAsync(normalizeJid(peer), VIEW_PREFIX + msgId, "VIEW");
    }

    /** Cast or change this user's vote; the choice is sent to the chat as HGVOTE1. */
    public void castPollVote(@Nullable String peer, @Nullable String msgId, @Nullable java.util.Set<Integer> indexes) {
        if (peer == null || msgId == null || msgId.isEmpty()) return;
        String normalized = normalizeJid(peer);
        StringBuilder csv = new StringBuilder();
        if (indexes != null) {
            for (Integer i : indexes) {
                if (i == null || i < 0) continue;
                if (csv.length() > 0) csv.append(',');
                csv.append(i.intValue());
            }
        }
        String key = myReactionKey(normalized);
        com.haligali.messenger.util.PollStore.applyVote(msgId, key, csv.toString());
        com.haligali.messenger.data.ChatStore.notifyPollChanged();
        sendControlReliableAsync(normalized, VOTE_PREFIX + msgId + ":" + csv, "VOTE");
    }

    /**
     * Record that the original message (in origPeer) was forwarded to targetPeer:
     * bump its repost counter locally and notify the source chat participants.
     */
    public void recordRepost(@Nullable String origPeer, @Nullable String origMsgId, @Nullable String targetPeer) {
        if (origPeer == null || origMsgId == null || origMsgId.isEmpty()) return;
        String normalized = normalizeJid(origPeer);
        String target = targetPeer == null ? "" : normalizeJid(targetPeer);
        String key = myReactionKey(normalized) + "@" + target;
        com.haligali.messenger.data.ChatStore.applyRepost(normalized, origMsgId, key);
        sendControlReliableAsync(normalized, REPOST_PREFIX + origMsgId + ":" + target, "REPOST");
    }

    void handleIncoming(Stanza stanza) {
        messageProcessor.processStanza(stanza);
    }

    private void handleIncoming(Stanza stanza, String stableId) {
        messageProcessor.processStanza(stanza, stableId);
    }

    private void handleIncoming(Stanza stanza, String stableId, long timestampOverride) {
        messageProcessor.processStanza(stanza, stableId, timestampOverride);
    }

    private void handleIncoming(Stanza stanza, String stableId, long timestampOverride, boolean archived) {
        messageProcessor.processStanza(stanza, stableId, timestampOverride, archived);
    }

    private void handleIncoming(Stanza stanza, String stableId, long timestampOverride,
                                boolean archived, boolean timestampKnown) {
        messageProcessor.processStanza(stanza, stableId, timestampOverride, archived, timestampKnown);
    }

    private void handleIncoming(Stanza stanza, String stableId, long timestampOverride,
                                boolean archived, boolean timestampKnown, boolean archiveTimeline) {
        messageProcessor.processStanza(stanza, stableId, timestampOverride, archived, timestampKnown, archiveTimeline);
    }

    private void handleIncoming(Stanza stanza, String stableId, long timestampOverride,
                                boolean archived, boolean timestampKnown, boolean archiveTimeline,
                                boolean fromArchive) {
        messageProcessor.processStanza(stanza, stableId, timestampOverride, archived, timestampKnown, archiveTimeline, fromArchive);
    }


    /** Send a shop order as an encrypted XMPP message. */
    public boolean sendOrder(@NonNull String shopBareJid, @NonNull String orderJson) {
        String peer = bare(shopBareJid);
        PublicKey recipient = contactPublicKey(normalizeJid(peer));
        String body;
        if (recipient == null) {
            // Fail closed (audit #3): order details never go out in plaintext.
            com.haligali.messenger.util.DiagLog.w("SEND", "no key for shop order, not sending plaintext");
            announceKey(peer);
            emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_order_not_sent));
            return false;
        }
        try {
            body = crypto.encryptFor(orderJson, recipient);
        } catch (GeneralSecurityException e) {
            com.haligali.messenger.util.DiagLog.w("SEND", "order encryption failed, not sending: " + e);
            emitError(com.haligali.messenger.util.Str.get(R.string.xmpp_enc_order_not_sent));
            return false;
        }
        boolean ok = sendRawBody(peer, body);
        // also record locally as a readable order message
        com.haligali.messenger.data.ChatStore.addMessage(
                new Msg(peer, true, com.haligali.messenger.util.Str.get(R.string.xmpp_order_sent) + "\n" + orderJson, recipient != null));
        return ok;
    }

    // ---------------- persistence ----------------

    @NonNull public String savedHost() { return prefs.getString("host", ""); }
    public int savedPort() { return prefs.getInt("port", 5222); }
    @NonNull public String savedDomain() { return prefs.getString("domain", ""); }
    @NonNull public String savedUsername() { return prefs.getString("username", ""); }
    public boolean hasSavedAccount() { return prefs.getBoolean("saved", false); }
    @NonNull public String savedPassword() {
        String enc = prefs.getString("password_enc", null);
        if (enc != null) {
            String dec = com.haligali.messenger.util.SecretBox.decrypt(enc);
            if (dec != null) return dec;
            // Fallback: recover from device-scoped plaintext backup if the
            // Keystore alias was invalidated by an update/lock-screen change.
            String backup = prefs.getString("password_backup", null);
            if (backup != null && !backup.isEmpty()) {
                com.haligali.messenger.util.DiagLog.w("AUTH",
                        "recovered saved password from plaintext backup (keystore decrypt failed)");
                // Re-encrypt with the (possibly fresh) Keystore key for next time.
                setSavedPassword(backup);
                return backup;
            }
            return ""; // fail closed if no backup exists
        }
        // One-time migration of a legacy plaintext password. The plaintext
        // field is removed unconditionally and its value is never returned
        // unless it was successfully wrapped by SecretBox.
        String legacy = prefs.getString("password", null);
        if (legacy == null || legacy.isEmpty()) {
            // Last resort: plaintext backup from a previous install.
            String backup = prefs.getString("password_backup", null);
            if (backup != null && !backup.isEmpty()) return backup;
            return "";
        }
        String migrated = com.haligali.messenger.util.SecretBox.encrypt(legacy);
        prefs.edit().remove("password").apply();
        if (migrated == null) {
            com.haligali.messenger.util.DiagLog.w("AUTH",
                    "could not encrypt legacy saved password, dropping it");
            // Keep a plaintext backup so reLogin is not forced after an update.
            prefs.edit().putString("password_backup", legacy).apply();
            return legacy;
        }
        prefs.edit().putString("password_enc", migrated)
                .putString("password_backup", legacy).apply();
        return legacy;
    }

    /** Replace the saved (encrypted) password, e.g. after a successful change. */
    public void setSavedPassword(@NonNull String newPassword) {
        try {
            String enc = com.haligali.messenger.util.SecretBox.encrypt(newPassword);
            if (enc == null) {
                com.haligali.messenger.util.DiagLog.w("AUTH", "could not encrypt new saved password");
                // Keep a plaintext backup so the account survives a Keystore loss.
                prefs.edit().putString("password_backup", newPassword).remove("password").apply();
                return;
            }
            prefs.edit().putString("password_enc", enc)
                    .putString("password_backup", newPassword)
                    .remove("password").apply();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("AUTH", "setSavedPassword failed: " + t);
        }
    }

    /** True if the throwable represents an authentication failure (bad/changed password). */
    public static boolean isAuthFailure(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            String cls = cur.getClass().getName();
            String msg = cur.getMessage();
            if (cls.contains("SASLErrorException")) {
                try {
                    Object failure = cur.getClass().getMethod("getSASLFailure").invoke(cur);
                    String fs = String.valueOf(failure).toLowerCase(java.util.Locale.ROOT);
                    if (fs.contains("not-authorized") || fs.contains("not authorized")
                            || fs.contains("invalid") || fs.contains("bad-password")
                            || fs.contains("bad password")) {
                        return true;
                    }
                } catch (Throwable e) { com.haligali.messenger.util.DiagLog.w("AUTH", "reflection failed: " + e); }
            }
            if (cls.contains("XMPPErrorException")) {
                try {
                    Object err = cur.getClass().getMethod("getStanzaError").invoke(cur);
                    Object cond = null;
                    try { cond = err.getClass().getMethod("getCondition").invoke(err); } catch (Throwable e) { com.haligali.messenger.util.DiagLog.w("AUTH", "reflection failed: " + e); }
                    if (cond == null) try { cond = err.getClass().getMethod("getConditionString").invoke(err); } catch (Throwable e) { com.haligali.messenger.util.DiagLog.w("AUTH", "reflection failed: " + e); }
                    String cs = String.valueOf(cond).toLowerCase(java.util.Locale.ROOT);
                    if (cs.contains("not_authorized") || cs.contains("not-authorized")
                            || cs.contains("not authorized")) {
                        return true;
                    }
                } catch (Throwable e) { com.haligali.messenger.util.DiagLog.w("AUTH", "reflection failed: " + e); }
            }
            if (msg != null) {
                String l = msg.toLowerCase(java.util.Locale.ROOT);
                if (l.contains("not-authorized") || l.contains("not authorized")
                        || l.contains("invalid password") || l.contains("bad password")
                        || l.contains("authentication failed") || l.contains("failed to authenticate")
                        || l.contains("saslerror") && l.contains("not-authorized")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** Same check for a describe()-style error string. */
    public static boolean isAuthError(String msg) {
        if (msg == null) return false;
        String l = msg.toLowerCase(java.util.Locale.ROOT);
        return l.contains("not-authorized") || l.contains("not authorized")
                || l.contains("invalid password") || l.contains("bad password")
                || l.contains("authentication failed") || l.contains("failed to authenticate")
                || l.contains("saslerror") && l.contains("not-authorized");
    }

    /**
     * Drop the saved-account flag when the stored password turns out to be
     * wrong (e.g. the user changed it on another device). Stops background
     * reconnect attempts and lets the login form reappear. Local data is kept.
     */
    public void invalidateSavedAccount() {
        try { connectionManager.cancelForLogout(); } catch (Throwable e) {
            com.haligali.messenger.util.DiagLog.w("AUTH", "cancelForLogout failed: " + e);
        }
        conn = null;
        try { ctx.stopService(new android.content.Intent(ctx, com.haligali.messenger.service.XmppForegroundService.class)); } catch (Throwable e) {
            com.haligali.messenger.util.DiagLog.w("AUTH", "stopService failed: " + e);
        }
        try {
            prefs.edit().putBoolean("saved", false)
                    .remove("password").remove("password_enc")
                    .remove("password_backup").apply();
        } catch (Throwable e) {
            com.haligali.messenger.util.DiagLog.w("AUTH", "prefs clear failed: " + e);
        }
        com.haligali.messenger.util.DiagLog.w("AUTH", "saved account invalidated (bad password)");
    }

    /** Disconnect and forget the saved account (log out). */
    public void logout() {
        connectionManager.cancelForLogout();
        conn = null;
        try { ctx.stopService(new android.content.Intent(ctx, com.haligali.messenger.service.XmppForegroundService.class)); } catch (Throwable ignored) {}
        // Security hardening (audit): wipe ALL local account state (in-memory
        // stores, open Room DB, account-scoped preferences, media/keys) so the
        // next person using the device cannot see the old account's chats.
        // Keep device-wide preferences (theme/font) in haligali_theme.
        try { android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE); if (nm != null) nm.cancelAll(); } catch (Exception ignored) {}
        com.haligali.messenger.data.AccountDataReset.reset(ctx, "logout");
        resetAccountStateForSwitch();
    }

    /**
     * Wipe local state of the previous account before switching to another
     * account in the same process (e.g. registration from the login screen
     * after a failed auto-login). Keeps the saved-account flag cleared as well.
     */
    public void resetLocalAccountData() {
        resetLocalAccountData("unspecified");
    }

    /** Wipe local account data and record why (account switch, registration, ...). */
    public void resetLocalAccountData(@NonNull String reason) {
        connectionManager.cancelForLogout();
        conn = null;
        try { android.app.NotificationManager nm = (android.app.NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE); if (nm != null) nm.cancelAll(); } catch (Exception ignored) {}
        com.haligali.messenger.data.AccountDataReset.reset(ctx, reason);
        resetAccountStateForSwitch();
    }

    /** Drop in-memory account-scoped caches that AccountDataReset cannot reach. */
    private void resetAccountStateForSwitch() {
        lastMamSync = 0L;
        mamGapChain = 0;
        lastPeerMamSyncByPeer.clear();
        keyAnnounceAt.clear();
        if (mucManager != null) mucManager.resetForAccountSwitch();
        connectionManager.resetAccountState();
        synchronized (ROOM_REPAIR_INFLIGHT) { ROOM_REPAIR_INFLIGHT.clear(); }
        synchronized (ROOM_AVATAR_INFLIGHT) { ROOM_AVATAR_INFLIGHT.clear(); }
        ROOM_AVATAR_MISS.clear();
        ROOM_AVATAR_LAST_FETCH.clear();
        LAST_ADMINS_ONLY_CHANGE.clear();
        synchronized (DISCUSSION_PROBE_INFLIGHT) { DISCUSSION_PROBE_INFLIGHT.clear(); }
    }

    // ---------------- user existence / search ----------------

    /**
     * Best-effort check that an account with this JID exists on the server.
     * NOTE: a plain vCard load is NOT enough on our ejabberd: mod_vcard
     * answers result with an EMPTY vCard both for a real user without a
     * profile and for a nonexistent user, so "no exception" always returned
     * true and any typed name opened a chat. disco/devicelist are equally
     * indistinguishable for non-subscribed users, and ejabberd 26.9 ships
     * no mod_search. So we accept the JID only when there is positive
     * evidence: it is us, it is in our friends/roster, or its vCard actually
     * carries data (avatar/photo/name).
     */
    /** True when a MUC room with this JID exists (disco#info muc identity/feature). */
    public boolean roomExists(@Nullable String roomJid) {
        if (conn == null || roomJid == null || roomJid.trim().isEmpty()) return false;
        try {
            org.jxmpp.jid.EntityBareJid e = org.jxmpp.jid.impl.JidCreate.entityBareFrom(normalizeJid(roomJid.trim()));
            org.jivesoftware.smackx.disco.ServiceDiscoveryManager sdm =
                    org.jivesoftware.smackx.disco.ServiceDiscoveryManager.getInstanceFor(conn);
            Object infoObj = sdm.discoverInfo(e);
            if (infoObj == null) return false;
            org.jivesoftware.smackx.disco.packet.DiscoverInfo info =
                    (org.jivesoftware.smackx.disco.packet.DiscoverInfo) infoObj;
            for (org.jivesoftware.smackx.disco.packet.DiscoverInfo.Identity id : info.getIdentities()) {
                String cat = id.getCategory();
                if ("conference".equals(cat) || "muc".equals(cat)) return true;
            }
            return info.getFeatures().contains("http://jabber.org/protocol/muc");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Best-effort global @username availability across users and rooms.
     * ejabberd exposes no user search, so user detection relies on positive
     * evidence (see userExists); room detection via disco is authoritative.
     */
    public boolean usernameTaken(@NonNull String username) {
        String u = com.haligali.messenger.util.Usernames.normalize(username);
        if (u.isEmpty()) return true;
        try {
            if (userExists(u + "@" + domain)) return true;
        } catch (Throwable ignored) {}
        try {
            for (String f : com.haligali.messenger.util.FriendsStore.list(ctx)) {
                if (u.equals(com.haligali.messenger.util.Usernames.localpart(f))) return true;
            }
        } catch (Throwable ignored) {}
        return roomExists(u + "@conference." + domain);
    }

    /** Usernames (nicks) of current room occupants, for @mention autocomplete. */
    @NonNull public java.util.List<String> roomOccupants(@Nullable String roomJid) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (conn == null || roomJid == null) return out;
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null) return out;
            for (org.jxmpp.jid.Jid j : muc.getOccupants()) {
                try {
                    String full = j.toString();
                    int slash = full.lastIndexOf('/');
                    String nick = slash >= 0 ? full.substring(slash + 1) : full;
                    String u = com.haligali.messenger.util.Usernames.localpart(nick);
                    if (!u.isEmpty()) out.add(u);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("MUC", "occupants failed " + roomJid + ": " + t);
        }
        if (out.isEmpty()) {
            for (String bare : channelMembers(roomJid)) {
                String u = com.haligali.messenger.util.Usernames.localpart(bare);
                if (!u.isEmpty()) out.add(u);
            }
        }
        return out;
    }

    public boolean userExists(@NonNull String jid) {
        String normalized = normalizeJid(jid);
        if (normalized == null || normalized.isEmpty()) return false;
        if (isConferenceJid(normalized)) return false;
        if (ownBareJid() != null && normalized.equalsIgnoreCase(ownBareJid())) return true;
        try {
            if (com.haligali.messenger.util.FriendsStore.isFriend(ctx, normalized)) return true;
        } catch (Throwable ignored) {}
        org.jxmpp.jid.EntityBareJid e;
        try { e = org.jxmpp.jid.impl.JidCreate.entityBareFrom(normalized); }
        catch (Throwable t) { return false; }
        org.jivesoftware.smack.AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return false;
        try {
            org.jivesoftware.smack.roster.Roster roster =
                    org.jivesoftware.smack.roster.Roster.getInstanceFor(c);
            if (roster != null && roster.getEntry(e) != null) return true;
        } catch (Throwable ignored) {}
        try {
            org.jivesoftware.smackx.vcardtemp.VCardManager vm =
                    org.jivesoftware.smackx.vcardtemp.VCardManager.getInstanceFor(c);
            org.jivesoftware.smackx.vcardtemp.packet.VCard vc = vm.loadVCard(e);
            if (vc == null) return false;
            byte[] avatar = vc.getAvatar();
            if (avatar != null && avatar.length > 0) return true;
            try {
                java.lang.reflect.Method m = vc.getClass().getMethod("getFieldNames");
                Object names = m.invoke(vc);
                if (names instanceof java.util.Collection
                        && !((java.util.Collection<?>) names).isEmpty()) return true;
                if (names instanceof java.util.Map
                        && !((java.util.Map<?, ?>) names).isEmpty()) return true;
            } catch (Throwable ignored) {}
            String xml = vc.toXML().toString();
            return xml.contains("PHOTO") || xml.contains("<FN>") || xml.contains("<NICKNAME>");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Best-effort global user search through the server's jabber:iq:search
     * service. Returns bare JIDs (localpart@domain). Empty if the server does
     * not expose search or the query returns nothing.
     */
    @NonNull public java.util.List<String> searchUsers(@Nullable String query) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (query == null) return out;
        String q = query.trim();
        if (q.isEmpty()) return out;

        // HTTP directory first: the server runs without mod_search, so its
        // public users endpoint is the reliable source. A successful HTTP
        // response (even with zero matches) is authoritative — skip the
        // slow XMPP probe; fall through to it only when HTTP is unreachable.
        String httpQ = q.startsWith("@") ? q.substring(1) : q;
        boolean httpOk = false;
        try {
            java.net.HttpURLConnection hc = (java.net.HttpURLConnection) new java.net.URL(
                    "https://panel.hydrachat.online/api/public/users?q="
                            + java.net.URLEncoder.encode(httpQ, "UTF-8")).openConnection();
            hc.setConnectTimeout(5000);
            hc.setReadTimeout(5000);
            hc.setRequestProperty("Accept", "application/json");
            int code = hc.getResponseCode();
            if (code >= 200 && code < 300) {
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(hc.getInputStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                org.json.JSONArray users = new org.json.JSONObject(sb.toString()).optJSONArray("users");
                httpOk = true;
                if (users != null) {
                    for (int i = 0; i < users.length(); i++) {
                        org.json.JSONObject u = users.optJSONObject(i);
                        String normalized = normalizeJid(u != null ? u.optString("jid", "") : "");
                        if (normalized.isEmpty()) continue;
                        if (ownBareJid() != null && normalized.equalsIgnoreCase(ownBareJid())) continue;
                        if (!out.contains(normalized)) out.add(normalized);
                    }
                }
            }
            hc.disconnect();
        } catch (Throwable ignored) {}
        if (httpOk) return out;

        org.jivesoftware.smack.AbstractXMPPConnection c = conn;
        if (c == null || !c.isAuthenticated()) return out;

        java.util.List<Object> services = new java.util.ArrayList<>();
        try {
            java.util.List<?> s = org.jivesoftware.smackx.search.UserSearchManager.getSearchServices(c);
            if (s != null) services.addAll(s);
        } catch (Throwable ignored) {}
        if (services.isEmpty()) {
            try { services.add(org.jxmpp.jid.impl.JidCreate.domainBareFrom("search." + domain)); } catch (Throwable ignored) {}
        }

        java.util.regex.Pattern itemPattern =
                java.util.regex.Pattern.compile("<item[^>]*>(.*?)</item>", java.util.regex.Pattern.DOTALL);
        java.util.regex.Pattern fieldPattern =
                java.util.regex.Pattern.compile("<field[^>]*var=['\"]([^'\"]+)['\"][^>]*>(.*?)</field>", java.util.regex.Pattern.DOTALL);
        java.util.regex.Pattern valuePattern =
                java.util.regex.Pattern.compile("<value>([^<]*)</value>");

        for (Object svc : services) {
            org.jxmpp.jid.DomainBareJid serviceJid;
            try {
                if (svc instanceof org.jxmpp.jid.DomainBareJid) serviceJid = (org.jxmpp.jid.DomainBareJid) svc;
                else serviceJid = org.jxmpp.jid.impl.JidCreate.domainBareFrom(String.valueOf(svc));
            } catch (Throwable t) { continue; }
            try {
                final String queryFinal = q;
                org.jivesoftware.smack.packet.IQ iq = new org.jivesoftware.smack.packet.IQ("query", "jabber:iq:search") {
                    @Override
                    protected org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder getIQChildElementBuilder(
                            org.jivesoftware.smack.packet.IQ.IQChildElementXmlStringBuilder xml) {
                        xml.rightAngleBracket();
                        xml.halfOpenElement("x").xmlnsAttribute("jabber:x:data").attribute("type", "submit").rightAngleBracket();
                        xml.halfOpenElement("field").attribute("var", "FORM_TYPE").attribute("type", "hidden").rightAngleBracket();
                        xml.halfOpenElement("value").rightAngleBracket();
                        xml.escape("jabber:iq:search");
                        xml.closeElement("value");
                        xml.closeElement("field");
                        xml.halfOpenElement("field").attribute("var", "Username").rightAngleBracket();
                        xml.halfOpenElement("value").rightAngleBracket();
                        xml.escape(queryFinal);
                        xml.closeElement("value");
                        xml.closeElement("field");
                        xml.closeElement("x");
                        return xml;
                    }
                };
                iq.setType(org.jivesoftware.smack.packet.IQ.Type.set);
                iq.setTo(serviceJid);
                org.jivesoftware.smack.StanzaCollector collector = c.createStanzaCollectorAndSend(iq);
                org.jivesoftware.smack.packet.Stanza response = collector.nextResult(10000);
                collector.cancel();
                if (!(response instanceof org.jivesoftware.smack.packet.IQ)) continue;
                org.jivesoftware.smack.packet.IQ iqResp = (org.jivesoftware.smack.packet.IQ) response;
                if (iqResp.getType() != org.jivesoftware.smack.packet.IQ.Type.result) continue;
                String xml = iqResp.toXML().toString();
                java.util.regex.Matcher itemMatcher = itemPattern.matcher(xml);
                while (itemMatcher.find()) {
                    String itemXml = itemMatcher.group(1);
                    String candidate = null;
                    java.util.regex.Matcher fieldMatcher = fieldPattern.matcher(itemXml);
                    while (fieldMatcher.find()) {
                        String var = fieldMatcher.group(1);
                        String fieldXml = fieldMatcher.group(2);
                        String lower = var.toLowerCase(java.util.Locale.ROOT);
                        if (lower.contains("jid") || lower.contains("user") || lower.contains("name")) {
                            java.util.regex.Matcher valueMatcher = valuePattern.matcher(fieldXml);
                            if (valueMatcher.find()) {
                                String val = valueMatcher.group(1).trim();
                                if (!val.isEmpty()) { candidate = val; break; }
                            }
                        }
                    }
                    if (candidate == null) continue;
                    String normalized = normalizeJid(candidate);
                    if (normalized.isEmpty()) continue;
                    if (ownBareJid() != null && normalized.equalsIgnoreCase(ownBareJid())) continue;
                    if (!out.contains(normalized)) out.add(normalized);
                }
            } catch (Throwable ignored) {}
        }
        return out;
    }


    void applyReplyMetadata(org.jivesoftware.smack.packet.Message m, Msg msgObj, String peer) {
        if (m == null || msgObj == null) return;
        try {
            org.jivesoftware.smack.packet.XmlElement re = m.getExtensionElement("reply", "urn:xmpp:reply:0");
            String rid = null;
            if (re instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                rid = ((org.jivesoftware.smack.packet.StandardExtensionElement) re).getAttributeValue("id");
            }
            // Fallback: our custom extension also carries id (helps if XEP element missing)
            org.jivesoftware.smack.packet.XmlElement hg = m.getExtensionElement("hg-reply", "urn:haligali:reply:0");
            String hgPreview = null;
            if (hg instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                org.jivesoftware.smack.packet.StandardExtensionElement hge = (org.jivesoftware.smack.packet.StandardExtensionElement) hg;
                if (rid == null || rid.isEmpty()) rid = hge.getAttributeValue("id");
                hgPreview = hge.getAttributeValue("preview");
            }
            if (rid != null && !rid.isEmpty()) {
                msgObj.replyToId = rid;
                Msg ref = com.haligali.messenger.data.ChatStore.getMessage(peer, rid);
                if (ref != null) {
                    msgObj.replyPreview = buildReplyPreview(ref, peer);
                } else if (hgPreview != null && !hgPreview.trim().isEmpty()) {
                    msgObj.replyPreview = normalizeIncomingReplyPreview(hgPreview, msgObj.outgoing, peer, msgObj.author);
                } else {
                    msgObj.replyPreview = com.haligali.messenger.util.Str.get(R.string.xmpp_reply_default_author) + "\u241F" + com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Meta for channel comments: post-level comments switch + comment->post link. */
    void applyChannelCommentMetadata(org.jivesoftware.smack.packet.Message stanza,
                                             Msg msgObj, String peer) {
        if (stanza == null || msgObj == null) return;
        try {
            org.jivesoftware.smack.packet.XmlElement comments =
                    stanza.getExtensionElement("comments", CHANNEL_NS);
            if (comments instanceof org.jivesoftware.smack.packet.StandardExtensionElement
                    && ctx != null && peer != null) {
                String enabled = ((org.jivesoftware.smack.packet.StandardExtensionElement) comments)
                        .getAttributeValue("enabled");
                if (enabled != null) {
                    boolean on = "1".equals(enabled) || "true".equalsIgnoreCase(enabled);
                    long changedAt = msgObj.timestamp > 0L ? msgObj.timestamp : 0L;
                    com.haligali.messenger.util.ChannelSettings.setCommentsEnabled(ctx, peer, on, changedAt);
                    if (on) joinDiscussionRoomIfCommentsEnabled(peer);
                }
            }
            org.jivesoftware.smack.packet.XmlElement comment =
                    stanza.getExtensionElement("comment", CHANNEL_NS);
            if (comment instanceof org.jivesoftware.smack.packet.StandardExtensionElement) {
                String post = ((org.jivesoftware.smack.packet.StandardExtensionElement) comment)
                        .getAttributeValue("post");
                if (post != null && !post.trim().isEmpty()) {
                    String postId = post.trim();
                    // A reply whose XEP-0461/hg-reply target is another comment
                    // keeps that as its quote; replyToId stays the thread post.
                    if (msgObj.replyToId != null && !msgObj.replyToId.isEmpty()
                            && !msgObj.replyToId.equals(postId)) {
                        msgObj.quoteToId = msgObj.replyToId;
                        if (msgObj.quotePreview == null) msgObj.quotePreview = msgObj.replyPreview;
                    }
                    msgObj.replyToId = postId;
                }
            }
        } catch (Throwable ignored) {}
    }

    /** Real bare JID of a MUC sender, from the muc#user item extension when present. */
    private String mucSenderBare(org.jivesoftware.smack.packet.Message stanza) {
        try {
            org.jivesoftware.smackx.muc.packet.MUCUser mucUser =
                    org.jivesoftware.smackx.muc.packet.MUCUser.getFrom(stanza);
            if (mucUser != null && mucUser.getItem() != null && mucUser.getItem().getJid() != null) {
                return mucUser.getItem().getJid().asBareJid().toString();
            }
        } catch (Throwable ignored) {}
        try {
            return stanza.getFrom() != null ? stanza.getFrom().asBareJid().toString() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * True when the MUC sender currently holds a manager affiliation
     * (owner/admin) or the moderator role. Judged on the exact occupant from
     * the stanza's From JID — unlike a bare-JID comparison (the room bare JID
     * matches every occupant), this identifies the actual sender. When the
     * occupant is not in the local presence cache (archived stanzas), falls
     * back to the real JID exposed on the occupant, if any.
     */
    boolean isMucManagerSender(String roomJid, org.jivesoftware.smack.packet.Message stanza) {
        try {
            org.jivesoftware.smackx.muc.MultiUserChat muc = mucFor(roomJid);
            if (muc == null || !(stanza.getFrom() instanceof org.jxmpp.jid.EntityFullJid)) return false;
            org.jivesoftware.smackx.muc.Occupant occ =
                    muc.getOccupant((org.jxmpp.jid.EntityFullJid) stanza.getFrom());
            if (occ == null) {
                // Archived stanzas arrive without a live presence cache: fall
                // back to the real JID exposed on muc#user and check the room
                // affiliation list (owner/admin).
                String real = mucSenderBare(stanza);
                if (real != null && !real.isEmpty() && !real.equalsIgnoreCase(roomJid)) {
                    return isRoomManager(roomJid, real);
                }
                return false;
            }
            org.jivesoftware.smackx.muc.MUCAffiliation aff = occ.getAffiliation();
            if (aff == org.jivesoftware.smackx.muc.MUCAffiliation.owner
                    || aff == org.jivesoftware.smackx.muc.MUCAffiliation.admin) return true;
            if (occ.getRole() == org.jivesoftware.smackx.muc.MUCRole.moderator) return true;
            try {
                org.jxmpp.jid.Jid real = occ.getJid();
                if (real != null && real.asBareJid() != null) {
                    String realBare = real.asBareJid().toString();
                    if (!realBare.equalsIgnoreCase(roomJid)) {
                        return isRoomManager(roomJid, realBare);
                    }
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return false;
    }

    /** Occupant nick (resource part) of a MUC stanza sender, or null. */
    static String mucSenderNick(org.jivesoftware.smack.packet.Message stanza) {
        try {
            if (stanza != null && stanza.getFrom() instanceof org.jxmpp.jid.EntityFullJid) {
                org.jxmpp.jid.EntityFullJid full = (org.jxmpp.jid.EntityFullJid) stanza.getFrom();
                return full.getResourcepart() == null ? null : full.getResourcepart().toString();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * May this MUC retraction apply? Managers (owner/admin/moderator) may
     * retract anyone's message; anyone else only their own (sender nick ==
     * stored author). Logged either way so a silently dropped delete is
     * visible in diagnostics.
     */
    boolean retractionAllowed(String roomJid, org.jivesoftware.smack.packet.Message stanza,
                                      String targetId) {
        boolean mgr = isMucManagerSender(roomJid, stanza);
        boolean own = false;
        try {
            com.haligali.messenger.model.Msg target =
                    com.haligali.messenger.data.ChatStore.getMessage(roomJid, targetId);
            String nick = mucSenderNick(stanza);
            if (target != null && nick != null && !nick.isEmpty()) {
                own = nick.equals(target.author)
                        || (target.outgoing && username != null && username.equalsIgnoreCase(nick));
            }
        } catch (Throwable t) {
            // Fail closed (own stays false): a retraction we cannot attribute is
            // only honoured for a manager.
            com.haligali.messenger.util.DiagLog.w("DELETE",
                    "retraction ownership check failed room=" + roomJid
                            + " id=" + targetId + ": " + t);
        }
        com.haligali.messenger.util.DiagLog.i("DELETE",
                "retraction gate room=" + roomJid + " id=" + targetId
                        + " manager=" + mgr + " own=" + own);
        return mgr || own;
    }

    /**
     * Display name of the sender of a replied message. Room JIDs (especially
     * Telegram bridge rooms like hydra-tg-s123) are not people: showing the
     * room localpart as "@hydra-tg-s123" in quote cards is wrong. Prefer the
     * stored sender name/occupant nick and only fall back to the peer JID in
     * one-to-one chats.
     */
    @NonNull
    public static String replyAuthorName(@Nullable Msg ref, @Nullable String peer) {
        if (ref == null) return com.haligali.messenger.util.Str.get(R.string.msg_reply_quote);
        if (ref.outgoing) return com.haligali.messenger.util.Str.get(R.string.msg_reply_you);
        String a = ref.author != null ? ref.author.trim() : "";
        if (!a.isEmpty()) {
            if (com.haligali.messenger.data.ChatStore.isBridgePeer(peer)) return a;
            if (a.contains("@") || a.contains("/")) return displayName(a);
            return a;
        }
        if (isConferenceJid(peer)) return com.haligali.messenger.util.Str.get(R.string.msg_reply_quote);
        return atNameOrDisplay(peer == null ? "" : peer);
    }

    private String buildReplyPreview(Msg ref, String peer) {
        if (ref == null) return com.haligali.messenger.util.Str.get(R.string.xmpp_reply_default_author) + "\u241F" + com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
        String author = replyAuthorName(ref, peer);
        String text;
        if (ref.deletedForAll) {
            text = com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
        } else if (ref.mediaKind != null && !"text".equals(ref.mediaKind)) {
            String label = com.haligali.messenger.util.MediaStore.displayLabel(ref);
            if (ref.text != null && !ref.text.isEmpty() && !ref.text.equals(label)
                    && !ref.text.startsWith("📷") && !ref.text.startsWith("🎬")
                    && !ref.text.startsWith("🎤") && !ref.text.startsWith("🎵") && !ref.text.startsWith("📎")) {
                text = label + ": " + ref.text.replace("\n", " ");
            } else {
                text = (label != null && !label.isEmpty()) ? label : com.haligali.messenger.util.Str.get(R.string.msg_reply_media);
            }
        } else if (ref.text != null && !ref.text.isEmpty()) {
            text = ref.text.replace("\n", " ");
        } else {
            text = com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
        }
        return author + "\u241F" + text;
    }

    private String normalizeIncomingReplyPreview(String raw, boolean outgoingMsg, String peer, String senderAuthor) {
        if (raw == null) return com.haligali.messenger.util.Str.get(R.string.xmpp_reply_default_author) + "\u241F" + com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
        int sep = raw.indexOf('\u241F');
        if (sep < 0) sep = raw.indexOf('\u001F');
        if (sep < 0) return com.haligali.messenger.util.Str.get(R.string.xmpp_reply_default_author) + "\u241F" + xmlSafe(raw);
        String author = raw.substring(0, sep);
        String text = raw.substring(sep + 1);
        // Sender encoded from its own perspective: "Вы" means "original was mine".
        // For an incoming reply, "mine" (sender's own) should be shown as sender name.
        if (!outgoingMsg && "Вы".equals(author)) {
            String sa = senderAuthor != null ? senderAuthor.trim() : "";
            if (!sa.isEmpty()) {
                author = com.haligali.messenger.data.ChatStore.isBridgePeer(peer) ? sa : displayName(sa);
            } else if (isConferenceJid(peer)) {
                author = com.haligali.messenger.util.Str.get(R.string.msg_reply_quote);
            } else {
                author = atNameOrDisplay(peer);
            }
        }
        // For outgoing synced copy (rare), keep as-is.
        if (author == null || author.trim().isEmpty()) author = com.haligali.messenger.util.Str.get(R.string.xmpp_reply_default_author);
        if (text == null || text.trim().isEmpty()) text = com.haligali.messenger.util.Str.get(R.string.msg_reply_message);
        return xmlSafe(author) + "\u241F" + xmlSafe(text);
    }

    /** Remove characters that XML 1.0 cannot carry in an attribute (control chars). */
    private static String xmlSafe(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '\t' || ch == '\n' || ch == '\r') { out.append(' '); continue; }
            if (ch == '\u001F') { out.append('\u241F'); continue; } // legacy separator
            if (ch < 0x20) continue;
            out.append(ch);
        }
        return out.toString().trim();
    }

    static String bare(String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        return slash >= 0 ? jid.substring(0, slash) : jid;
    }

    static String localpart(String username, String domain) {
        if (username == null) return "";
        String u = username.trim();
        int at = u.indexOf('@');
        return at >= 0 ? u.substring(0, at) : u;
    }

    static String describe(Throwable t) {
        if (t == null) return "unknown";
        String s = t.getMessage();
        if ("XEP-0077".equals(s)) return "XEP-0077";
        String name = t.getClass().getSimpleName();
        String base = (s == null || s.isEmpty()) ? name : name + ": " + s;
        // Include root cause and top frame for diagnosability (AssertionError often has no message).
        try {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            if (root != t) {
                String rs = root.getMessage();
                base += " | cause=" + root.getClass().getSimpleName() + (rs == null || rs.isEmpty() ? "" : ": " + rs);
            }
            StackTraceElement[] st = t.getStackTrace();
            if (st != null && st.length > 0) {
                StackTraceElement top = st[0];
                base += " @ " + top.getClassName() + "." + top.getMethodName() + ":" + top.getLineNumber();
            }
        } catch (RuntimeException ignoredDescribe) {
            // best-effort diagnostics only; keep base description
        }
        return base;
    }

    @NonNull public List<XmppListener> listeners() { return listeners; }
}
