package com.haligali.messenger.util;

import android.content.Context;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.packet.Message;
import org.jivesoftware.smack.packet.MessageBuilder;
import org.jivesoftware.smack.packet.Stanza;
import org.jivesoftware.smackx.carbons.packet.CarbonExtension;
import org.jivesoftware.smackx.omemo.OmemoManager;
import org.jivesoftware.smackx.omemo.OmemoMessage;
import org.jivesoftware.smackx.omemo.OmemoService;
import org.jivesoftware.smackx.omemo.element.OmemoElement;
import org.jivesoftware.smackx.muc.MultiUserChat;
import org.jivesoftware.smackx.omemo.internal.OmemoDevice;
import org.jivesoftware.smackx.omemo.listener.OmemoMessageListener;
import org.jivesoftware.smackx.omemo.listener.OmemoMucMessageListener;
import org.jivesoftware.smackx.omemo.signal.SignalFileBasedOmemoStore;
import org.jivesoftware.smackx.omemo.signal.SignalOmemoService;
import org.jivesoftware.smackx.omemo.trust.OmemoFingerprint;
import org.jivesoftware.smackx.omemo.trust.OmemoTrustCallback;
import org.jivesoftware.smackx.omemo.trust.TrustState;
import org.jxmpp.jid.BareJid;
import org.jxmpp.jid.impl.JidCreate;

import java.io.File;

/**
 * Real end-to-end encryption via <b>XEP-0384 OMEMO</b> (Signal protocol),
 * backed by Smack's {@code smack-omemo} + {@code smack-omemo-signal}.
 *
 * <p>OMEMO provides per-message forward secrecy, future secrecy, multi-device
 * support and device identities, and requires a server with <b>XEP-0163 PEP</b>
 * (XEP-0060 PubSub) to publish key bundles. Our built-in server must support
 * PEP. On top of OMEMO we keep {@link Crypto} as a fallback when a peer is not
 * OMEMO-capable.
 *
 * <p>Trust policy: TOFU (a first-seen device fingerprint is accepted and
 * shown as unverified), but a changed fingerprint on a known device is
 * rejected (fail closed) on both send and receive until the user confirms
 * the new fingerprint in the verification screen.
 */
public final class OmemoSupport {

    public interface Receiver {
        void onOmemoReceived(Stanza stanza, String body);
    }

    /** Decrypted posts from an OMEMO-enabled MUC channel. */
    public interface MucReceiver {
        void onOmemoMucReceived(MultiUserChat muc, Stanza stanza, String body);
    }

    private volatile MucReceiver mucReceiver;

    public void setMucReceiver(MucReceiver receiver) { this.mucReceiver = receiver; }

    private OmemoManager omemoManager;
    private final OmemoDecryptLedger decryptLedger = new OmemoDecryptLedger();
    public volatile boolean available;

    /** Ledger that stops the same room post from being decrypted twice. */
    public OmemoDecryptLedger decryptLedger() { return decryptLedger; }

    /** Connection the current OMEMO manager is bound to (null if unbound). */
    private volatile AbstractXMPPConnection boundConn;
    /** Latest connection/context/receiver, kept so a failed init can retry. */
    private volatile AbstractXMPPConnection lastConn;
    private volatile Context appCtx;
    private volatile Receiver appReceiver;
    /** Manager whose trust callback and listeners are already registered. */
    private volatile OmemoManager configuredManager;
    private volatile long lastInitAttemptAt;
    private static final long INIT_RETRY_INTERVAL_MS = 15_000L;
    private static final long DEVICE_LIST_PROBE_INTERVAL_MS = 30_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> deviceListProbeAt =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static volatile OmemoSupport instance;

    public static synchronized OmemoSupport get() {
        if (instance == null) instance = new OmemoSupport();
        return instance;
    }

    public synchronized void setup(AbstractXMPPConnection conn, Context ctx, final Receiver receiver) {
        if (conn == null) { available = false; return; }
        this.lastConn = conn;
        if (ctx != null) {
            Context app = ctx.getApplicationContext();
            this.appCtx = app != null ? app : ctx;
        }
        if (receiver != null) this.appReceiver = receiver;
        // A new connection (reconnect/restart) must rebind the OMEMO manager;
        // the previous manager belongs to the closed connection.
        if (conn == boundConn && omemoManager != null && available) return;
        lastInitAttemptAt = System.currentTimeMillis();
        try {
            // Smack requires explicitly accepting the libsignal license in OMEMO-Signal.
            SignalOmemoService.acknowledgeLicense();
            // Both Smack singletons below can only be initialized once per
            // process: a second setup()/setOmemoStoreBackend() throws
            // IllegalStateException. Calling them again on reconnect used to
            // disable OMEMO for the rest of the app session.
            if (!OmemoService.isServiceRegistered()) {
                SignalOmemoService.setup(); // registers SignalOmemoService
            }

            Context useCtx = this.appCtx;
            if (useCtx == null) throw new IllegalStateException("no context for OMEMO store");
            OmemoService service = OmemoService.getInstance();
            File dir = new File(useCtx.getFilesDir(), "omemo");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            try {
                service.setOmemoStoreBackend(new SignalFileBasedOmemoStore(dir));
            } catch (IllegalStateException alreadyConfigured) {
                // Store backend was set earlier in this process (same directory).
            }

            OmemoManager manager = OmemoManager.getInstanceFor(conn);
            if (configuredManager != manager) {
                manager.setTrustCallback(new OmemoTrustCallback() {
                    @Override public TrustState getTrust(OmemoDevice device, OmemoFingerprint fingerprint) {
                        // TOFU: the first fingerprint of a device is recorded and
                        // accepted (shown as unverified in the UI). A fingerprint
                        // that differs from the stored baseline (STATE_CHANGED) is
                        // rejected so Smack refuses to encrypt for / build sessions
                        // with the changed identity until the user confirms the new
                        // fingerprint. Any failure here also fails closed.
                        try {
                            Context c = appCtx;
                            if (c == null || device == null || fingerprint == null) {
                                return TrustState.untrusted;
                            }
                            String state = OmemoTrustStore.observe(c, device.getJid().toString(),
                                    device.getDeviceId(), fingerprint.toString());
                            if (OmemoTrustStore.STATE_CHANGED.equals(state)) {
                                DiagLog.w("Omemo", "rejecting changed identity peer=" + device.getJid()
                                        + " device=" + device.getDeviceId());
                                return TrustState.untrusted;
                            }
                            return TrustState.trusted;
                        } catch (Throwable t) {
                            DiagLog.w("Omemo", "trust check failed, rejecting device: " + t);
                            return TrustState.untrusted;
                        }
                    }
                    @Override public void setTrust(OmemoDevice device, OmemoFingerprint fingerprint, TrustState state) {
                        try {
                            Context c = appCtx;
                            if (c != null && device != null && fingerprint != null
                                    && state == TrustState.trusted) {
                                OmemoTrustStore.confirm(c, device.getJid().toString(),
                                        device.getDeviceId(), fingerprint.toString());
                            }
                        } catch (Throwable ignored) {}
                    }
                });

                manager.addOmemoMessageListener(new OmemoMessageListener() {
                    @Override public void onOmemoMessageReceived(Stanza stanza, OmemoMessage.Received received) {
                        if (received == null) return;
                        if (!verifySender(received)) return;
                        if (received.isKeyTransportMessage()) return;
                        String body = received.getBody();
                        if (body == null || body.isEmpty()) return;
                        Receiver r = appReceiver;
                        if (r != null) r.onOmemoReceived(stanza, body);
                    }
                    @Override public void onOmemoCarbonCopyReceived(CarbonExtension.Direction direction,
                                                                    Message carbonCopy, Message wrapping,
                                                                    OmemoMessage.Received received) {
                        // carbon copies / MAM are out of scope for this demo
                    }
                });

                // OMEMO for MUC channels (XEP-0045 rooms that are members-only and
                // non-anonymous, as required by XEP-0384 group encryption).
                manager.addOmemoMucMessageListener(new OmemoMucMessageListener() {
                    @Override public void onOmemoMucMessageReceived(MultiUserChat muc, Stanza stanza,
                                                                    OmemoMessage.Received received) {
                        try {
                            if (muc == null || received == null) return;
                            if (!verifySender(received)) return;
                            if (received.isKeyTransportMessage()) return;
                            String body = received.getBody();
                            if (body == null || body.isEmpty()) return;
                            MucReceiver r = mucReceiver;
                            if (r != null) r.onOmemoMucReceived(muc, stanza, body);
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("Omemo", "muc omemo callback failed: " + t);
                        }
                    }
                });
                configuredManager = manager;
            }

            manager.initialize(); // build + publish our device + prekeys (needs PEP on server)
            this.omemoManager = manager;
            this.available = true;
            this.boundConn = conn;
            com.haligali.messenger.util.DiagLog.i("Omemo", "OMEMO ready");
        } catch (Throwable t) {
            // OMEMO unavailable (no PEP, server issue, libsignal, ...) -> fall back to custom E2EE
            this.omemoManager = null;
            this.available = false;
            this.boundConn = null;
            com.haligali.messenger.util.DiagLog.w("Omemo", "OMEMO init failed, will retry: " + t);
        }
    }

    /** Retry a failed initialization at most once per interval (send paths call this). */
    private void retryIfNeeded() {
        if (available) return;
        AbstractXMPPConnection c = lastConn;
        Context ctx = appCtx;
        if (c == null || ctx == null || !c.isAuthenticated()) return;
        long now = System.currentTimeMillis();
        if (now - lastInitAttemptAt < INIT_RETRY_INTERVAL_MS) return;
        setup(c, ctx, appReceiver);
    }

    public OmemoManager manager() { retryIfNeeded(); return omemoManager; }

    /**
     * OMEMO &lt;encrypted&gt; element of the stanza, or null when absent.
     * Resolved by name and namespace: OmemoElement lacks a static QNAME in
     * Smack 4.5, so getExtension(OmemoElement.class) always throws and
     * spammed "direct decrypt failed" on every checked message.
     */
    public static OmemoElement omemoElement(org.jivesoftware.smack.packet.Stanza stanza) {
        if (stanza == null) return null;
        try {
            Object el = stanza.getExtensionElement("encrypted", "eu.siacs.conversations.axolotl");
            if (el instanceof OmemoElement) return (OmemoElement) el;
        } catch (Throwable ignored) {}
        try {
            Object el = stanza.getExtensionElement("encrypted", "urn:xmpp:omemo:2");
            if (el instanceof OmemoElement) return (OmemoElement) el;
        } catch (Throwable ignored) {}
        return null;
    }

    /** True when the stanza carries an OMEMO &lt;encrypted&gt; element. */
    public static boolean hasOmemoElement(org.jivesoftware.smack.packet.Stanza stanza) {
        if (stanza == null) return false;
        if (omemoElement(stanza) != null) return true;
        try {
            return stanza.getExtensionElement("encrypted", "eu.siacs.conversations.axolotl") != null
                    || stanza.getExtensionElement("encrypted", "urn:xmpp:omemo:2") != null;
        } catch (Throwable ignored) { return false; }
    }

    /**
     * Decrypt an OMEMO stanza directly (outside Smack's listener), delivering
     * the plaintext through the registered receiver. Covers MAM replay —
     * archived stanzas are fed to the app handler directly and never pass
     * the OMEMO listener — and listener-ordering races where the plain
     * handler would otherwise store the fallback body first (after which
     * the decrypted copy dedupes away by stanza id).
     *
     * @return true when the stanza was consumed (decrypted, or a key-transport
     *         message that only establishes a session)
     */
    public boolean tryDecrypt(org.jivesoftware.smack.packet.Stanza stanza, String senderBare) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || stanza == null || senderBare == null || senderBare.isEmpty()) return false;
        OmemoElement el = omemoElement(stanza);
        // Plain (non-encrypted) message: nothing to decrypt, no warnings.
        if (el == null) return false;
        try {
            OmemoMessage.Received r = m.decrypt(JidCreate.bareFrom(senderBare), el);
            if (r == null) return false;
            if (!verifySender(r)) return false;
            if (r.isKeyTransportMessage()) return true;
            String body = r.getBody();
            if (body == null || body.isEmpty()) return false;
            Receiver rcv = appReceiver;
            if (rcv == null) return false;
            rcv.onOmemoReceived(stanza, body);
            return true;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "direct decrypt failed peer=" + senderBare + ": " + t);
            return false;
        }
    }

    /** True if OMEMO initialized AND the contact has an OMEMO-capable device. */
    public boolean contactSupportsOmemo(String peerBare) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || peerBare == null) return false;
        try {
            BareJid to = JidCreate.bareFrom(peerBare);
            if (m.contactSupportsOmemo(to)) return true;

            // A fresh peer's device list is often absent from Smack's cache. The
            // send paths used this negative cache result to skip sendOmemo(),
            // so its own refresh/recheck never ran and we fell straight through
            // to the legacy key exchange. Refresh at a bounded rate, then
            // recheck before selecting the fallback cipher.
            String key = to.toString();
            long now = System.currentTimeMillis();
            Long last = deviceListProbeAt.putIfAbsent(key, now);
            if (last == null || now - last >= DEVICE_LIST_PROBE_INTERVAL_MS) {
                deviceListProbeAt.put(key, now);
                try {
                    m.requestDeviceListUpdateFor(to);
                } catch (Throwable t) {
                    DiagLog.w("Omemo", "device list refresh failed peer=" + key + ": " + t);
                }
                return m.contactSupportsOmemo(to);
            }
            return false;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "contactSupportsOmemo probe failed peer=" + peerBare + ": " + t);
            return false;
        }
    }

    public boolean sendOmemo(AbstractXMPPConnection conn, String peerBare, String text) {
        return sendOmemo(conn, peerBare, text, null);
    }

    /**
     * Encrypt + send a chat message with OMEMO. Returns false to let caller
     * fall back to {@link Crypto} / plaintext.
     */
    public boolean sendOmemo(AbstractXMPPConnection conn, String peerBare, String text, String stanzaId) {
        return sendOmemo(conn, peerBare, text, stanzaId, null, null, null);
    }

    public boolean sendOmemo(AbstractXMPPConnection conn, String peerBare, String text, String stanzaId,
                             String replyToId, String replyToJid) {
        return sendOmemo(conn, peerBare, text, stanzaId, replyToId, replyToJid, null);
    }

    public boolean sendOmemo(AbstractXMPPConnection conn, String peerBare, String text, String stanzaId,
                             String replyToId, String replyToJid, String replyPreview) {
        return sendOmemo(conn, peerBare, text, stanzaId, replyToId, replyToJid, replyPreview, 0L);
    }

    public boolean sendOmemo(AbstractXMPPConnection conn, String peerBare, String text, String stanzaId,
                             String replyToId, String replyToJid, String replyPreview, long expiresAt) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || conn == null || peerBare == null || text == null) return false;
        try {
            BareJid to = JidCreate.bareFrom(peerBare);
            if (!m.contactSupportsOmemo(to)) {
                // Probe may have been stale: refresh the device list once,
                // then give up on OMEMO if the peer still has no usable
                // device. Do not encrypt blindly here: encrypt() without a
                // peer device throws (or sends a fallback-only stanza the
                // receiver cannot decrypt) and blocks the HGENC1 fallback.
                try { m.requestDeviceListUpdateFor(to); } catch (Throwable ignored) {}
                if (!m.contactSupportsOmemo(to)) {
                    DiagLog.w("Omemo", "contactSupportsOmemo negative, falling back peer=" + peerBare);
                    return false;
                }
            }
            OmemoMessage.Sent sent = m.encrypt(to, text);
            if (sent == null || sent.isMissingRecipients()) {
                // Smack silently skips devices whose identity is untrusted (for
                // example a changed fingerprint) and still returns a Sent object.
                // Do not send an OMEMO stanza that the peer's device cannot
                // decrypt: report failure so the caller fails closed / uses an
                // explicitly pinned transport instead.
                DiagLog.w("Omemo", "sendOmemo aborted: untrusted or skipped recipient devices peer="
                        + peerBare + " skipped=" + (sent == null ? 0 : sent.getSkippedDevices().size()));
                return false;
            }
            MessageBuilder mb = conn.getStanzaFactory().buildMessageStanza()
                    .to(to).ofType(Message.Type.chat);
            // buildMessage() sets the stanza's to-field to its second argument:
            // passing our own JID here sent every OMEMO message to ourselves.
            Message msg = sent.buildMessage(mb, to);
            if (stanzaId != null && !stanzaId.isEmpty()) msg.setStanzaId(stanzaId);
            if (replyToId != null && !replyToId.isEmpty()) {
                try {
                    org.jivesoftware.smack.packet.StandardExtensionElement.Builder rb =
                            org.jivesoftware.smack.packet.StandardExtensionElement.builder("reply", "urn:xmpp:reply:0")
                                    .addAttribute("id", replyToId);
                    if (replyToJid != null && !replyToJid.isEmpty()) rb.addAttribute("to", replyToJid);
                    msg.addExtension(rb.build());
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("Omemo", "reply extension failed: " + t);
                }
                try {
                    org.jivesoftware.smack.packet.StandardExtensionElement.Builder hb =
                            org.jivesoftware.smack.packet.StandardExtensionElement.builder("hg-reply", "urn:haligali:reply:0")
                                    .addAttribute("id", replyToId);
                    if (replyPreview != null && !replyPreview.isEmpty()) hb.addAttribute("preview", replyPreview);
                    msg.addExtension(hb.build());
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("Omemo", "hg-reply extension failed: " + t);
                }
            }
            if (expiresAt > 0L) {
                try {
                    msg.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                                    "expire", "urn:haligali:expire:0")
                            .addAttribute("at", String.valueOf(expiresAt))
                            .build());
                } catch (Throwable ignored) {}
            }
            try { org.jivesoftware.smackx.receipts.DeliveryReceiptRequest.addTo(msg); } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("Omemo", "delivery receipt failed: " + t);
            }
            try { msg.addExtension(new org.jivesoftware.smack.packet.StandardExtensionElement("markable", "urn:xmpp:chat-markers:0")); } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("Omemo", "markable extension failed: " + t);
            }
            conn.sendStanza(msg);
            return true;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "sendOmemo failed peer=" + peerBare + ": " + t);
            return false;
        }
    }

    /** True if the room is members-only + non-anonymous, i.e. OMEMO group encryption is possible. */
    public boolean mucSupportsOmemo(MultiUserChat muc) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || muc == null) return false;
        try { return m.multiUserChatSupportsOmemo(muc); }
        catch (Throwable t) {
            DiagLog.w("Omemo", "mucSupportsOmemo probe failed room=" + muc.getRoom() + ": " + t);
            return false;
        }
    }

    /**
     * Encrypt a post for every occupant of the room and send it as a groupchat
     * stanza. Returns false when OMEMO is unavailable for this room, so the
     * caller can fall back to plain text.
     */
    public boolean sendOmemoToMuc(AbstractXMPPConnection conn, MultiUserChat muc, String text, String stanzaId) {
        return sendOmemoToMuc(conn, muc, text, stanzaId, 0L);
    }

    public boolean sendOmemoToMuc(AbstractXMPPConnection conn, MultiUserChat muc, String text, String stanzaId,
                                  long expiresAt) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || conn == null || muc == null || text == null) return false;
        try {
            // Smack's encrypt(MultiUserChat) encrypts only for devices that are
            // already in the local device-list cache. Nothing filled that cache
            // for room occupants who were never in a direct OMEMO chat (or whose
            // device changed since), so the post was encrypted for our own device
            // only and every other member got "не удалось расшифровать".
            // Refresh our own list and every occupant's list before encrypting.
            try { m.requestDeviceListUpdateFor(m.getOwnJid()); }
            catch (Throwable t) { DiagLog.w("Omemo", "own device list refresh failed: " + t); }
            try { m.contactSupportsOmemo(m.getOwnJid()); }
            catch (Throwable t) { DiagLog.w("Omemo", "own device list check failed: " + t); }
            for (org.jxmpp.jid.EntityFullJid e : muc.getOccupants()) {
                try {
                    org.jivesoftware.smackx.muc.Occupant occ = muc.getOccupant(e);
                    org.jxmpp.jid.Jid real = occ != null ? occ.getJid() : null;
                    if (real == null || real.asBareJid() == null) {
                        // Anonymous room or stale occupant entry: we cannot add
                        // this member's devices, so the post would be unreadable
                        // for them. Do not send a half-encrypted group message.
                        DiagLog.w("Omemo", "sendOmemoToMuc: no real JID for occupant " + e
                                + " room=" + muc.getRoom());
                        return false;
                    }
                    // Request the occupant's device list from PEP so that
                    // encrypt(muc, ...) can build key transport for every
                    // device. Without this, the occupant's device is unknown
                    // and the post is unreadable for them.
                    try {
                        boolean supporter = m.contactSupportsOmemo(real.asBareJid());
                        if (!supporter) {
                            try { m.requestDeviceListUpdateFor(real.asBareJid()); } catch (Throwable ignored) {}
                            supporter = m.contactSupportsOmemo(real.asBareJid());
                        }
                        if (!supporter) {
                            DiagLog.w("Omemo", "sendOmemoToMuc: occupant does not support OMEMO "
                                    + real + " room=" + muc.getRoom());
                            return false;
                        }
                    } catch (Throwable t) { DiagLog.w("Omemo", "device list check failed occupant=" + e
                            + " room=" + muc.getRoom() + ": " + t); return false; }
                } catch (Throwable t) {
                    DiagLog.w("Omemo", "device list refresh failed occupant=" + e
                            + " room=" + muc.getRoom() + ": " + t);
                    return false;
                }
            }
            OmemoMessage.Sent sent = m.encrypt(muc, text);
            if (sent == null || sent.isMissingRecipients()) {
                DiagLog.w("Omemo", "sendOmemoToMuc aborted: untrusted or skipped occupant devices room="
                        + muc.getRoom() + " skipped=" + (sent == null ? 0 : sent.getSkippedDevices().size()));
                return false;
            }
            // Do NOT use Sent.buildMessage() here: it forces Message.Type.chat
            // and adds the plaintext "your client doesn't support OMEMO" hint
            // body. A MUC room drops/echoes a chat-type stanza, and the hint
            // body made receivers store a fake message instead of the
            // encrypted post (which carries no <body> at all). Build the
            // groupchat stanza manually with the same extensions.
            MessageBuilder mb = conn.getStanzaFactory().buildMessageStanza()
                    .to(muc.getRoom()).ofType(Message.Type.groupchat);
            mb.addExtension(sent.getElement());
            try {
                org.jivesoftware.smackx.hints.element.StoreHint.set(mb);
            } catch (Throwable ignored) {}
            try {
                mb.addExtension(new org.jivesoftware.smackx.eme.element.ExplicitMessageEncryptionElement(
                        org.jivesoftware.smackx.omemo.util.OmemoConstants.OMEMO_NAMESPACE_V_AXOLOTL,
                        org.jivesoftware.smackx.omemo.util.OmemoConstants.OMEMO));
            } catch (Throwable ignored) {}
            Message msg = mb.build();
            if (stanzaId != null && !stanzaId.isEmpty()) msg.setStanzaId(stanzaId);
            if (expiresAt > 0L) {
                try {
                    msg.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                                    "expire", "urn:haligali:expire:0")
                            .addAttribute("at", String.valueOf(expiresAt))
                            .build());
                } catch (Throwable ignored) {}
            }
            conn.sendStanza(msg);
            return true;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "sendOmemoToMuc failed room=" + muc.getRoom() + ": " + t);
            return false;
        }
    }

    /**
     * Record the sender device fingerprint after a decrypt and enforce the
     * fail-closed trust policy for incoming messages: a first-seen device or an
     * unchanged fingerprint is accepted, while a changed fingerprint on a known
     * device is rejected (returns false) until the user confirms the new key.
     * Missing trust data also fails closed so a message is never delivered
     * without a recorded identity.
     */
    public boolean verifySender(OmemoMessage.Received received) {
        try {
            Context c = appCtx;
            if (c == null || received == null) return false;
            OmemoDevice d = received.getSenderDevice();
            OmemoFingerprint fp = received.getSendersFingerprint();
            if (d == null || fp == null) return false;
            String state = OmemoTrustStore.observe(c, d.getJid().toString(),
                    d.getDeviceId(), fp.toString());
            if (OmemoTrustStore.STATE_CHANGED.equals(state)) {
                DiagLog.w("Omemo", "dropping message from changed identity peer=" + d.getJid()
                        + " device=" + d.getDeviceId());
                return false;
            }
            return true;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "sender trust check failed, dropping message: " + t);
            return false;
        }
    }

    /**
     * Refresh the peer device list and return all known devices with their
     * verification state. Network work: call from a worker thread.
     */
    public java.util.List<OmemoTrustStore.PeerDevice> peerKeys(String peerBare) {
        retryIfNeeded();
        java.util.Map<Integer, String> live = new java.util.HashMap<>();
        OmemoManager m = omemoManager;
        if (available && m != null && peerBare != null) {
            try {
                BareJid to = JidCreate.bareFrom(peerBare);
                try { m.requestDeviceListUpdateFor(to); }
                catch (Throwable t) { DiagLog.w("Omemo", "device list refresh failed peer=" + peerBare + ": " + t); }
                java.util.Map<OmemoDevice, OmemoFingerprint> fps = m.getActiveFingerprints(to);
                if (fps != null) {
                    for (java.util.Map.Entry<OmemoDevice, OmemoFingerprint> e : fps.entrySet()) {
                        if (e.getKey() != null && e.getValue() != null) {
                            live.put(e.getKey().getDeviceId(), e.getValue().toString());
                        }
                    }
                }
            } catch (Throwable t) {
                DiagLog.w("Omemo", "peerKeys failed peer=" + peerBare + ": " + t);
            }
        }
        Context c = appCtx;
        if (c == null) return new java.util.ArrayList<>();
        return OmemoTrustStore.describe(c, peerBare, live);
    }

    /** Own OMEMO fingerprint (for display / verification), or null. */
    public String ownFingerprint() {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null) return null;
        try { OmemoFingerprint fp = m.getOwnFingerprint(); return fp != null ? fp.toString() : null; }
        catch (Throwable t) { return null; }
    }
}
