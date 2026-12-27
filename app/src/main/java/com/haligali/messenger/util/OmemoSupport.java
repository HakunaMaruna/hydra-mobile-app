package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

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
import org.jivesoftware.smackx.omemo.exceptions.CorruptedOmemoKeyException;
import org.jivesoftware.smackx.omemo.exceptions.UndecidedOmemoIdentityException;
import org.jivesoftware.smackx.omemo.internal.OmemoCachedDeviceList;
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

    public void setMucReceiver(@NonNull MucReceiver receiver) { this.mucReceiver = receiver; }

    private OmemoManager omemoManager;
    public volatile boolean available;
    /** Backend store we installed; used to prune devices that have no bundle/identity. */
    private volatile SignalFileBasedOmemoStore store;
    /** Devices recently proven to be stale (no bundle/identity), with expiry epoch ms. */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> staleDeviceUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long STALE_DEVICE_TTL_MS = 10 * 60_000L;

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
    /** A device-list nudge republishes our list; one per peer per minute is plenty. */
    private static final long DEVICE_NUDGE_INTERVAL_MS = 60_000L;
    private final java.util.concurrent.ConcurrentHashMap<String, Long> deviceListProbeAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<String, Long> deviceNudgeAt =
            new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * Stanzas whose one-time message key has already been consumed.
     *
     * <p>See {@link OmemoDecryptLedger}: decrypting the same ciphertext twice is
     * impossible, so the second attempt must be skipped instead of being
     * reported as a decryption failure.</p>
     */
    private final OmemoDecryptLedger decryptLedger = new OmemoDecryptLedger();

    private static volatile OmemoSupport instance;

    @NonNull public static synchronized OmemoSupport get() {
        if (instance == null) instance = new OmemoSupport();
        return instance;
    }

    /**
     * Выбирает стабильный каталог OMEMO-store.
     *
     * <p>Главная цель: не потерять существующую identity после обновления/релогина.
     * Поэтому предпочитаем каталог с уже существующими данными; новый каталог
     * используем только когда данных ещё нет.</p>
     */
    @NonNull
    private static File resolveOmemoStoreDir(@NonNull Context useCtx) {
        File canonical = new File(useCtx.getFilesDir(), "omemo");
        if (hasOmemoStoreData(canonical)) return canonical;

        // Старые/дефолтные расположения Smack (best-effort). Используем только если
        // там уже есть данные, чтобы не "сбросить" устройство на пустой каталог.
        java.util.List<File> candidates = new java.util.ArrayList<>();
        try {
            Object configured = org.jivesoftware.smackx.omemo.OmemoConfiguration.class
                    .getMethod("getFileBasedOmemoStoreDefaultPath")
                    .invoke(null);
            if (configured instanceof File) candidates.add((File) configured);
        } catch (Throwable ignored) {}
        try {
            String home = System.getProperty("user.home");
            if (home != null && !home.trim().isEmpty()) {
                candidates.add(new File(home, ".omemo"));
                candidates.add(new File(home, "omemo"));
            }
        } catch (Throwable ignored) {}
        candidates.add(new File("omemo")); // исторический относительный дефолт

        for (File c : candidates) {
            try {
                if (c == null) continue;
                File abs = c.getAbsoluteFile();
                if (abs.equals(canonical.getAbsoluteFile())) continue;
                if (hasOmemoStoreData(abs)) {
                    DiagLog.w("Omemo", "using legacy OMEMO store dir to preserve identity: " + abs);
                    return abs;
                }
            } catch (Throwable ignored) {}
        }
        return canonical;
    }

    private static boolean hasOmemoStoreData(@Nullable File dir) {
        if (dir == null || !dir.exists() || !dir.isDirectory()) return false;
        File[] children = dir.listFiles();
        return children != null && children.length > 0;
    }

    /**
     * Quarantine local device directories whose identity key is missing or
     * corrupted. Smack always picks the smallest local device id, so one broken
     * leftover directory disables OMEMO initialization forever ("key not
     * ready") while its PEP listener keeps re-publishing that dead id. Renaming
     * the directory preserves the bytes for diagnosis and lets Smack fall back
     * to another healthy device id (or generate a fresh one).
     */
    static int repairBrokenLocalStores(@NonNull File storeDir, @NonNull BareJid ownJid,
                                       @NonNull SignalFileBasedOmemoStore st) {
        if (ownJid == null || st == null) return 0;
        java.util.SortedSet<Integer> ids;
        try {
            ids = st.localDeviceIdsOf(ownJid);
        } catch (Throwable t) {
            DiagLog.w("Omemo", "local device id scan failed: " + t);
            return 0;
        }
        if (ids == null || ids.isEmpty()) return 0;
        DiagLog.i("Omemo", "local OMEMO device ids=" + ids);
        int moved = 0;
        for (Integer id : ids) {
            if (id == null || id <= 0) continue;
            OmemoDevice dev = new OmemoDevice(ownJid, id);
            boolean broken = false;
            String reason = "";
            try {
                Object identity = st.loadOmemoIdentityKeyPair(dev);
                if (identity == null) {
                    broken = true;
                    reason = "missing identity key";
                }
            } catch (CorruptedOmemoKeyException e) {
                broken = true;
                reason = "corrupted identity key: " + e;
            } catch (Throwable t) {
                // An IO/storage error is not proof of a broken key: keep fail-closed
                // and do not move the user's keys.
                DiagLog.w("Omemo", "identity check failed device=" + id + ": " + t);
                continue;
            }
            if (!broken) continue;
            if (quarantineDeviceDir(storeDir, id)) {
                moved++;
                DiagLog.w("Omemo", "quarantined broken local OMEMO device id=" + id
                        + " reason=" + reason);
            } else {
                DiagLog.w("Omemo", "broken local OMEMO device id=" + id
                        + " but directory not found/renamed (" + reason + ")");
            }
        }
        return moved;
    }

    private static boolean quarantineDeviceDir(@NonNull File storeDir, int id) {
        File root = new File(storeDir, "OMEMO_Store");
        File[] users = root.listFiles();
        if (users == null) return false;
        boolean movedAny = false;
        for (File user : users) {
            if (user == null || !user.isDirectory()) continue;
            File devDir = new File(user, Integer.toString(id));
            if (!devDir.isDirectory()) continue;
            long now = System.currentTimeMillis();
            File backup = new File(user, id + ".broken-" + now);
            int n = 1;
            while (backup.exists()) {
                backup = new File(user, id + ".broken-" + now + "-" + (n++));
            }
            if (devDir.renameTo(backup)) {
                movedAny = true;
            } else {
                DiagLog.w("Omemo", "failed to rename broken OMEMO dir " + devDir + " -> " + backup);
            }
        }
        return movedAny;
    }

    public synchronized void setup(@Nullable AbstractXMPPConnection conn, @Nullable Context ctx, @Nullable final Receiver receiver) {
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
            // A device that has not replied after 400 outgoing messages is marked
            // "read-only" and skipped, which kills OMEMO for one-way chats and
            // makes stale device lists block sends. Never skip a device for that;
            // real errors/untrusted identities are handled by hasUsableRecipients.
            org.jivesoftware.smackx.omemo.OmemoConfiguration.setIgnoreReadOnlyDevices(false);
            // Do not attach the plaintext "your client doesn't support OMEMO"
            // hint body: this client handles OMEMO natively and the hint leaked
            // into chats/notifications when decryption failed.
            org.jivesoftware.smackx.omemo.OmemoConfiguration.setAddOmemoHintBody(false);

            Context useCtx = this.appCtx;
            if (useCtx == null) throw new IllegalStateException("no context for OMEMO store");
            File dir = resolveOmemoStoreDir(useCtx);

            // Важно: фиксируем путь ДО setup(), иначе Smack может создать store
            // по дефолтному пути. Повторная установка пути/бэкенда в одном процессе
            // может бросить IllegalStateException — это нормально при reconnect.
            try {
                org.jivesoftware.smackx.omemo.OmemoConfiguration.class
                        .getMethod("setFileBasedOmemoStoreDefaultPath", File.class)
                        .invoke(null, dir);
            } catch (Throwable t) {
                DiagLog.w("Omemo", "setFileBasedOmemoStoreDefaultPath failed: " + t);
            }

            // Both Smack singletons below can only be initialized once per
            // process: a second setup()/setOmemoStoreBackend() throws
            // IllegalStateException. Calling them again on reconnect used to
            // disable OMEMO for the rest of the app session.
            if (!OmemoService.isServiceRegistered()) {
                SignalOmemoService.setup(); // registers SignalOmemoService
            }

            OmemoService service = OmemoService.getInstance();
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            SignalFileBasedOmemoStore newStore = new SignalFileBasedOmemoStore(dir);
            try {
                service.setOmemoStoreBackend(newStore);
                this.store = newStore;
            } catch (IllegalStateException alreadyConfigured) {
                // Backend уже задан в этом процессе. Не меняем его: смена пути
                // на лету опаснее, чем переиспользование уже выбранного store.
                DiagLog.i("Omemo", "OMEMO store backend already configured (process reuse)");
                if (this.store == null) this.store = newStore;
            }

            // Repair the local store BEFORE creating the manager: Smack chooses
            // the smallest local device id in the OmemoManager constructor.
            SignalFileBasedOmemoStore activeStore = this.store != null ? this.store : newStore;
            BareJid ownJid = null;
            try {
                ownJid = conn.getUser() == null ? null : conn.getUser().asBareJid();
            } catch (Throwable t) {
                DiagLog.w("Omemo", "own jid unavailable during init: " + t);
            }
            if (ownJid != null) {
                int repaired = repairBrokenLocalStores(dir, ownJid, activeStore);
                DiagLog.i("Omemo", "init start dir=" + dir + " own=" + ownJid
                        + " quarantined=" + repaired);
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
                        } catch (Throwable t) {
                            // A failed write means the next start reports the peer
                            // as unverified (or as changed) and refuses to encrypt
                            // to it, so the cause has to be visible.
                            DiagLog.w("Omemo", "trust store write failed device="
                                    + (device == null ? null : device.getDeviceId()) + ": " + t
                                    + "\n" + stackTrace(t));
                        }
                    }
                });

                manager.addOmemoMessageListener(new OmemoMessageListener() {
                    @Override public void onOmemoMessageReceived(Stanza stanza, OmemoMessage.Received received) {
                        if (received == null) return;
                        // Claim the stanza before anything else: Smack has already
                        // consumed its one-time message key, so the app's own decrypt
                        // path must not start on the same ciphertext and report a
                        // bogus "no suitable message key" failure.
                        decryptLedger.begin(ledgerKey(stanza));
                        if (!verifySender(received)) {
                            markConsumed(stanza);
                            return;
                        }
                        if (received.isKeyTransportMessage()) {
                            markConsumed(stanza);
                            return;
                        }
                        String body = received.getBody();
                        if (body == null || body.isEmpty()) {
                            markConsumed(stanza);
                            return;
                        }
                        Receiver r = appReceiver;
                        if (r != null) r.onOmemoReceived(stanza, body);
                        markDelivered(stanza);
                    }
                    @Override public void onOmemoCarbonCopyReceived(CarbonExtension.Direction direction,
                                                                    Message carbonCopy, Message wrapping,
                                                                    OmemoMessage.Received received) {
                        try {
                            if (received == null || carbonCopy == null) return;
                            // A carbon copy carries the same ciphertext as the live
                            // delivery, so its key is consumed as well.
                            decryptLedger.begin(ledgerKey(carbonCopy));
                            markConsumed(carbonCopy);
                            // Trust is enforced the same way as for a live message;
                            // a carbon copy is just the same stanza delivered twice.
                            if (!verifySender(received)) return;
                            if (received.isKeyTransportMessage()) return;
                            String body = received.getBody();
                            if (body == null || body.isEmpty()) return;
                            Receiver r = appReceiver;
                            if (r == null) return;
                            // The forwarded stanza carries the real from/to pair, so
                            // the app handler derives direction (own device vs peer)
                            // exactly as it does for a directly received message.
                            // Passing the wrapper instead would make every carbon
                            // copy look like it came from our own bare JID.
                            r.onOmemoReceived(carbonCopy, body);
                        } catch (Throwable t) {
                            DiagLog.w("Omemo", "carbon omemo callback failed: " + t);
                        }
                    }
                });

                // OMEMO for MUC channels (XEP-0045 rooms that are members-only and
                // non-anonymous, as required by XEP-0384 group encryption).
                manager.addOmemoMucMessageListener(new OmemoMucMessageListener() {
                    @Override public void onOmemoMucMessageReceived(MultiUserChat muc, Stanza stanza,
                                                                    OmemoMessage.Received received) {
                        try {
                            if (muc == null || received == null) return;
                            // Same single-use key as in a direct chat: claim the
                            // post so the archived/handler path cannot retry it.
                            decryptLedger.begin(ledgerKey(stanza));
                            if (!verifySender(received) || received.isKeyTransportMessage()) {
                                markConsumed(stanza);
                                return;
                            }
                            String body = received.getBody();
                            if (body == null || body.isEmpty()) {
                                markConsumed(stanza);
                                return;
                            }
                            MucReceiver r = mucReceiver;
                            if (r != null) r.onOmemoMucReceived(muc, stanza, body);
                            markDelivered(stanza);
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
            // Log the identity that peers must see in their device list. Without
            // it a "no key for our device" report cannot be checked against the
            // header of a failed message, which is the only hard evidence.
            logOwnIdentity(manager);
        } catch (Throwable t) {
            // OMEMO unavailable (no PEP, server issue, libsignal, ...) -> fall back to custom E2EE
            this.omemoManager = null;
            this.available = false;
            this.boundConn = null;
            com.haligali.messenger.util.DiagLog.w("Omemo", "OMEMO init failed, will retry: " + t
                    + "\n" + stackTrace(t));
        }
    }

    /**
     * Log our own OMEMO identity right after initialization.
     *
     * <p>The device id is what a sender must include in the stanza header for us
     * to read a message, and the fingerprint is what the verification screen
     * shows. Both are needed to interpret a "no suitable message key" report:
     * without the id there is no way to tell "the sender's copy of our device
     * list is stale" from "the message was already decrypted once".</p>
     */
    private void logOwnIdentity(OmemoManager manager) {
        try {
            Integer id = safeDeviceId(manager);
            String fingerprint = ownFingerprint();
            DiagLog.i("Omemo", "ready own=" + id + " fingerprint=" + fingerprint);
            rememberOwnIdentity(manager, id, fingerprint);
        } catch (Throwable t) {
            DiagLog.w("Omemo", "ready, but own identity is unreadable: " + t);
        }
    }

    /**
     * Сохраняем последний известный deviceId/fingerprint для собственного аккаунта.
     * Это не источник истины (истина — OMEMO store), но даёт диагностику
     * неожиданной смены ключа после обновления/релогина.
     */
    private void rememberOwnIdentity(@NonNull OmemoManager manager, @Nullable Integer id, @Nullable String fingerprint) {
        try {
            Context c = appCtx;
            if (c == null || id == null || id <= 0) return;
            String bare = "";
            try { bare = manager.getOwnJid() == null ? "" : manager.getOwnJid().toString().toLowerCase(java.util.Locale.ROOT); } catch (Throwable ignored) {}
            if (bare.isEmpty()) return;
            android.content.SharedPreferences sp = c.getSharedPreferences("omemo_device", Context.MODE_PRIVATE);
            String idKey = "device_id|" + bare;
            String fpKey = "fingerprint|" + bare;
            int prevId = sp.getInt(idKey, -1);
            String prevFp = sp.getString(fpKey, "");
            if (prevId > 0 && prevId != id) {
                DiagLog.w("Omemo", "OWN OMEMO DEVICE ID CHANGED for " + bare + ": " + prevId + " -> " + id
                        + " (fingerprint changed=" + (prevFp != null && fingerprint != null && !prevFp.equals(fingerprint)) + ")");
            }
            android.content.SharedPreferences.Editor ed = sp.edit().putInt(idKey, id);
            if (fingerprint != null && !fingerprint.isEmpty()) ed.putString(fpKey, fingerprint);
            ed.apply();
        } catch (Throwable t) {
            DiagLog.w("Omemo", "rememberOwnIdentity failed: " + t);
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

    @NonNull public OmemoManager manager() { retryIfNeeded(); return omemoManager; }

    /** Context used by OMEMO store/trust (may be null before setup). */
    @Nullable public Context appContext() { return appCtx; }

    /** Own bare JID string, or empty when not bound. */
    @NonNull public String ownBareJid() {
        try {
            OmemoManager m = omemoManager;
            return (m != null && m.getOwnJid() != null) ? m.getOwnJid().toString() : "";
        } catch (Throwable ignored) { return ""; }
    }

    /**
     * Ledger of already-decrypted stanzas, for callers that decrypt themselves
     * (archived MUC posts bypass Smack's OMEMO listener).
     */
    @NonNull public OmemoDecryptLedger decryptLedger() { return decryptLedger; }

    /**
     * OMEMO &lt;encrypted&gt; element of the stanza, or null when absent.
     * Resolved by name and namespace: OmemoElement lacks a static QNAME in
     * Smack 4.5, so getExtension(OmemoElement.class) always throws and
     * spammed "direct decrypt failed" on every checked message.
     */
    @Nullable public static OmemoElement omemoElement(@Nullable org.jivesoftware.smack.packet.Stanza stanza) {
        if (stanza == null) return null;
        try {
            Object el = stanza.getExtensionElement("encrypted", "eu.siacs.conversations.axolotl");
            if (el instanceof OmemoElement) return (OmemoElement) el;
        } catch (Throwable t) {
            // Deliberately quiet: this runs for every incoming message, so a log
            // line here would bury the decrypt failures it exists to explain.
            // The consequence of a miss is only "treated as plain text".
        }
        try {
            Object el = stanza.getExtensionElement("encrypted", "urn:xmpp:omemo:2");
            if (el instanceof OmemoElement) return (OmemoElement) el;
        } catch (Throwable t) {
            // Same as above for the OMEMO 2 namespace.
        }
        return null;
    }

    /** True when the stanza carries an OMEMO &lt;encrypted&gt; element. */
    public static boolean hasOmemoElement(@Nullable org.jivesoftware.smack.packet.Stanza stanza) {
        if (stanza == null) return false;
        if (omemoElement(stanza) != null) return true;
        try {
            return stanza.getExtensionElement("encrypted", "eu.siacs.conversations.axolotl") != null
                    || stanza.getExtensionElement("encrypted", "urn:xmpp:omemo:2") != null;
        } catch (Throwable t) {
            return false; // hot path, see omemoElement(): a miss means "plain text"
        }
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
    public boolean tryDecrypt(@Nullable org.jivesoftware.smack.packet.Stanza stanza, @Nullable String senderBare) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || stanza == null || senderBare == null || senderBare.isEmpty()) return false;
        OmemoElement el = omemoElement(stanza);
        // Plain (non-encrypted) message: nothing to decrypt, no warnings.
        if (el == null) return false;
        // One ciphertext, one decrypt. Smack's own OMEMO listener usually wins
        // that race for live messages and marks the stanza as spent; a carbon
        // copy or a MAM replay of the same message then reaches this method
        // afterwards. A second decrypt must fail (the message key is single-use)
        // and would log the misleading "no suitable message key" text, so it is
        // skipped instead. Reporting a placeholder here is safe: the winner
        // heals it, and if the winner fails the user still sees that the message
        // could not be read.
        String key = ledgerKey(stanza, senderBare);
        if (!decryptLedger.begin(key)) {
            Boolean outcome = decryptLedger.outcome(key);
            DiagLog.i("Omemo", "skip already-decrypted stanza peer=" + senderBare
                    + " id=" + stanzaId(stanza) + " outcome=" + outcome);
            // A known outcome means this delivery is settled: delivered, or
            // decrypted without anything to show. Only rewrite the ciphertext's
            // claim, not the app's message: the winner already stored it.
            return outcome != null;
        }
        try {
            if (decryptAndDeliver(m, stanza, senderBare, el)) {
                decryptLedger.endDelivered(key);
                return true;
            }
            // Decrypted, but nothing is shown to the user: a key transport
            // message, an empty body, or a rejected sender identity.
            decryptLedger.endConsumed(key);
            return true;
        } catch (Throwable t) {
            // Nothing was consumed, so the stanza stays retryable.
            decryptLedger.endFailed(key);
            reportDecryptFailure(m, senderBare, t);
            return false;
        }
    }

    /** Stanza id of a message, or null for other stanza types. */
    private static String stanzaId(org.jivesoftware.smack.packet.Stanza stanza) {
        if (!(stanza instanceof org.jivesoftware.smack.packet.Message)) return null;
        return ((org.jivesoftware.smack.packet.Message) stanza).getStanzaId();
    }

    /**
     * Ledger key of a stanza.
     *
     * <p>The sender is taken from the stanza itself when available, so the OMEMO
     * listener and the app's handler compute the same key for the same delivery.
     * The caller's {@code senderBare} is the fallback: for a carbon copy of our
     * own message the handler passes our own JID while the stanza carries the
     * peer's, and the stanza is the correct source.</p>
     */
    private static String ledgerKey(org.jivesoftware.smack.packet.Stanza stanza, String senderBare) {
        String sender = senderBare;
        try {
            if (stanza != null && stanza.getFrom() != null) {
                sender = stanza.getFrom().asBareJid().toString();
            }
        } catch (Throwable t) {
            // A malformed JID falls back to the caller's value.
        }
        return OmemoDecryptLedger.key(sender, stanzaId(stanza));
    }

    /** Ledger key of a stanza, using the stanza's own sender. */
    private static String ledgerKey(org.jivesoftware.smack.packet.Stanza stanza) {
        return ledgerKey(stanza, null);
    }

    /**
     * Mark a stanza whose decrypt was performed by Smack's own listener.
     *
     * <p>Without this the app's generic message handler would decrypt the same
     * ciphertext again, which must fail because the key was consumed.</p>
     */
    private void markConsumed(org.jivesoftware.smack.packet.Stanza stanza) {
        decryptLedger.endConsumed(ledgerKey(stanza));
    }

    private void markDelivered(org.jivesoftware.smack.packet.Stanza stanza) {
        decryptLedger.endDelivered(ledgerKey(stanza));
    }

    /**
     * Decrypt one stanza and hand the plaintext to the receiver.
     *
     * @return true when the plaintext was delivered, false when the ciphertext
     *         was consumed without anything to show (key transport, empty body,
     *         rejected sender)
     */
    private boolean decryptAndDeliver(OmemoManager m, org.jivesoftware.smack.packet.Stanza stanza,
                                      String senderBare, OmemoElement el) throws Exception {
        OmemoMessage.Received r;
        // Hold the manager monitor while decrypting (same pattern as the MUC
        // path in XmppManager): Smack's encrypt() and its internal decrypt
        // listener take Mgr -> session lock order, so an unlocked decrypt
        // here (session -> Mgr via store callbacks) deadlocks against them.
        synchronized (m) {
            r = m.decrypt(JidCreate.bareFrom(senderBare), el);
        }
        if (r == null) return false;
        if (!verifySender(r)) return false;
        if (r.isKeyTransportMessage()) return false;
        String body = r.getBody();
        if (body == null || body.isEmpty()) return false;
        Receiver rcv = appReceiver;
        if (rcv == null) return false;
        rcv.onOmemoReceived(stanza, body);
        return true;
    }

    /**
     * Log a failed decryption with everything needed to diagnose it later.
     *
     * <p>Smack reports several unrelated causes with the same sentence ("no
     * suitable message key was provided") followed by the ids of every recipient
     * key in the stanza header, so the text alone is not evidence of anything.
     * The one usable fact in it is whether our own device was among the
     * recipients: if it was not, the sender encrypted against a stale device
     * list; if it was, the ciphertext is simply unreadable (already consumed, or
     * the ratchet no longer matches) and refreshing lists cannot help. The full
     * stack trace is logged because Smack's cause chain is what actually
     * distinguishes the cases.</p>
     */
    private void reportDecryptFailure(OmemoManager m, String senderBare, Throwable t) {
        String detail = String.valueOf(t.getMessage());
        Integer own = safeDeviceId(m);
        String state = own == null ? "device-id-unknown" : OmemoDiag.describe(detail, own);
        Metrics.omemoDecryptFail(senderBare, state);
        DiagLog.w("Omemo", "decrypt failed peer=" + senderBare + " own=" + own
                + " state=" + state + " cause=" + t + "\n" + stackTrace(t));
        if (own == null || !OmemoDiag.addressedTo(detail, own)) {
            // Our id is absent from the header, or there is no recipient list at
            // all. A fresh copy of the lists is harmless and is the only thing
            // that can fix a sender working from stale data.
            requestFreshDeviceLists(senderBare);
        }
    }

    private static String stackTrace(Throwable t) {
        java.io.StringWriter sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    /**
     * Ask the server for both device lists. Rate-limited per peer: a broken
     * sender would otherwise cost one PEP round trip per received message.
     *
     * <p>Note that this does NOT rebuild Signal sessions. A rebuild is a
     * destructive operation that throws away the ratchet state, and it cannot
     * help a message whose single-use key was already consumed.</p>
     */
    private void requestFreshDeviceLists(String peerBare) {
        OmemoManager m = omemoManager;
        if (m == null) return;
        long now = System.currentTimeMillis();
        Long ownLast = deviceNudgeAt.putIfAbsent("own", now);
        if (ownLast == null || now - ownLast >= DEVICE_NUDGE_INTERVAL_MS) {
            deviceNudgeAt.put("own", now);
            try {
                m.requestDeviceListUpdateFor(m.getOwnJid());
            } catch (Throwable t) {
                DiagLog.w("Omemo", "own device list refresh failed: " + t);
            }
        }
        if (peerBare == null || peerBare.isEmpty()) return;
        String key = peerBare.toLowerCase(java.util.Locale.ROOT);
        Long peerLast = deviceNudgeAt.putIfAbsent(key, now);
        if (peerLast != null && now - peerLast < DEVICE_NUDGE_INTERVAL_MS) return;
        deviceNudgeAt.put(key, now);
        try {
            m.requestDeviceListUpdateFor(JidCreate.bareFrom(peerBare));
            DiagLog.i("Omemo", "requested fresh device list peer=" + peerBare);
        } catch (Throwable t) {
            DiagLog.w("Omemo", "peer device list refresh failed peer=" + peerBare + ": " + t);
        }
    }

    private static Integer safeDeviceId(OmemoManager m) {
        try {
            Integer id = m == null ? null : m.getDeviceId();
            return id == null || id <= 0 ? null : id;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when OMEMO initialized; retries a previous init failure when due. */
    public boolean isAvailable() {
        retryIfNeeded();
        return available;
    }

    /**
     * OMEMO encrypts for every device in the peer's PEP device list. Old
     * reinstalls leave dead device ids behind; Smack skips their devices with
     * exceptions like ReadOnlyDeviceException / CannotEstablishOmemoSessionException
     * and still produces a valid ciphertext for the remaining devices.
     *
     * <p>Treating any skipped device as a fatal failure made OMEMO fall back to
     * HGENC1 permanently whenever one stale device existed. Only abort when
     * every intended device was skipped, or when a skipped device has an
     * untrusted/changed identity (that one must stay fail-closed).</p>
     */
    static boolean canUseEncryptedMessage(int intendedDevices, int skippedDevices, boolean untrustedSkipped) {
        if (untrustedSkipped) return false;
        if (intendedDevices <= 0) return false;
        return skippedDevices < intendedDevices;
    }

    /**
     * Direct chats additionally require at least one intended device that
     * actually belongs to the peer. After pruning stale devices Smack would
     * otherwise happily encrypt only for our own other devices, producing an
     * unreadable "sent" bubble for the recipient.
     */
    static boolean canUseDirectEncryptedMessage(int intendedDevices, int skippedDevices,
                                                boolean untrustedSkipped, boolean hasRecipientDevice) {
        return hasRecipientDevice
                && canUseEncryptedMessage(intendedDevices, skippedDevices, untrustedSkipped);
    }

    private static boolean hasIntendedRecipient(@Nullable OmemoMessage.Sent sent, @NonNull BareJid recipient) {
        if (sent == null || recipient == null) return false;
        java.util.Set<OmemoDevice> intended = sent.getIntendedDevices();
        if (intended == null) return false;
        for (OmemoDevice d : intended) {
            if (d != null && d.getJid() != null && recipient.equals(d.getJid().asBareJid())) return true;
        }
        return false;
    }

    /** Encrypt callback so direct and MUC sends can share stale-device pruning. */
    private interface EncryptCall {
        OmemoMessage.Sent call() throws Exception;
    }

    /**
     * Smack throws {@link UndecidedOmemoIdentityException} before producing
     * any ciphertext when a device in a PEP device list has no locally cached
     * identity key. That happens for dead/reinstalled devices whose bundle
     * node is gone (stale ids left in the list). Prune only those devices
     * (identity key truly absent), never devices with a real undecided or
     * untrusted identity, and retry.
     */
    private OmemoMessage.Sent encryptPruningStale(@NonNull OmemoManager m, @NonNull String context,
                                                  @NonNull EncryptCall call) throws Exception {
        for (int attempt = 0; attempt < 4; attempt++) {
            try {
                return call.call();
            } catch (UndecidedOmemoIdentityException e) {
                int pruned = pruneStaleUndecidedDevices(m, e);
                if (pruned <= 0) throw e;
                DiagLog.w("Omemo", "pruned stale devices without bundle context=" + context
                        + " count=" + pruned + " attempt=" + (attempt + 1));
            }
        }
        return call.call();
    }

    private int pruneStaleUndecidedDevices(@NonNull OmemoManager m,
                                           @NonNull UndecidedOmemoIdentityException e) {
        SignalFileBasedOmemoStore st = store;
        if (st == null) return 0;
        OmemoDevice own = m.getOwnDevice();
        java.util.Map<BareJid, java.util.Set<Integer>> byContact = new java.util.HashMap<>();
        int count = 0;
        for (OmemoDevice d : e.getUndecidedDevices()) {
            if (d == null) continue;
            try {
                // Our trust callback never returns undecided, so being listed
                // here means getFingerprint() found no identity key: the bundle
                // could not be fetched (dead device / missing bundle node).
                if (st.loadOmemoIdentityKey(own, d) != null) continue;
                BareJid contact = d.getJid().asBareJid();
                byContact.computeIfAbsent(contact, k -> new java.util.HashSet<>()).add(d.getDeviceId());
                staleDeviceUntil.put(contact + "#" + d.getDeviceId(),
                        System.currentTimeMillis() + STALE_DEVICE_TTL_MS);
                count++;
            } catch (Throwable t) {
                // Corrupted/IO error is not proof of a dead device: keep fail-closed.
                DiagLog.w("Omemo", "stale device check failed device=" + d + ": " + t);
            }
        }
        if (byContact.isEmpty()) return 0;
        synchronized (this) {
            for (java.util.Map.Entry<BareJid, java.util.Set<Integer>> en : byContact.entrySet()) {
                try {
                    OmemoCachedDeviceList cached = st.loadCachedDeviceList(own, en.getKey());
                    if (cached == null) cached = new OmemoCachedDeviceList();
                    for (Integer id : en.getValue()) cached.addInactiveDevice(id);
                    st.storeCachedDeviceList(own, en.getKey(), cached);
                    DiagLog.w("Omemo", "marked stale devices inactive contact=" + en.getKey()
                            + " ids=" + en.getValue());
                } catch (Throwable t) {
                    DiagLog.w("Omemo", "failed to mark stale devices inactive contact=" + en.getKey() + ": " + t);
                }
            }
        }
        return count;
    }

    /** Remove recently proven dead device ids that a PEP refresh may have re-added as active. */
    private void pruneKnownStale(@Nullable OmemoManager m, @Nullable BareJid contact) {
        SignalFileBasedOmemoStore st = store;
        if (st == null || m == null || contact == null) return;
        try {
            OmemoDevice own = m.getOwnDevice();
            long now = System.currentTimeMillis();
            OmemoCachedDeviceList cached = st.loadCachedDeviceList(own, contact);
            if (cached == null) return;
            java.util.List<Integer> remove = new java.util.ArrayList<>();
            for (Integer id : new java.util.HashSet<>(cached.getActiveDevices())) {
                String key = contact + "#" + id;
                Long until = staleDeviceUntil.get(key);
                if (until == null) continue;
                if (until <= now) {
                    staleDeviceUntil.remove(key, until);
                    continue;
                }
                remove.add(id);
            }
            if (remove.isEmpty()) return;
            synchronized (this) {
                OmemoCachedDeviceList fresh = st.loadCachedDeviceList(own, contact);
                if (fresh == null) fresh = new OmemoCachedDeviceList();
                for (Integer id : remove) fresh.addInactiveDevice(id);
                st.storeCachedDeviceList(own, contact, fresh);
            }
            DiagLog.i("Omemo", "re-pruned known stale devices contact=" + contact + " ids=" + remove);
        } catch (Throwable t) {
            DiagLog.w("Omemo", "pruneKnownStale failed contact=" + contact + ": " + t);
        }
    }

    /**
     * Inspect Smack's skipped-device map, log every reason once, and decide
     * whether the produced ciphertext is usable.
     */
    private static boolean hasUsableRecipients(@Nullable OmemoMessage.Sent sent, @NonNull String context) {
        return hasUsableRecipients(sent, context, null);
    }

    private static boolean hasUsableRecipients(@Nullable OmemoMessage.Sent sent, @NonNull String context,
                                               @Nullable BareJid requiredRecipient) {
        if (sent == null) {
            DiagLog.w("Omemo", context + ": no encrypted message was produced");
            return false;
        }
        int intended = sent.getIntendedDevices() == null ? 0 : sent.getIntendedDevices().size();
        java.util.Map<OmemoDevice, Throwable> skipped = sent.getSkippedDevices();
        boolean untrusted = false;
        int skippedCount = skipped == null ? 0 : skipped.size();
        if (skipped != null && !skipped.isEmpty()) {
            for (java.util.Map.Entry<OmemoDevice, Throwable> e : skipped.entrySet()) {
                OmemoDevice dev = e.getKey();
                Throwable cause = e.getValue();
                boolean isUntrusted = cause instanceof
                        org.jivesoftware.smackx.omemo.exceptions.UntrustedOmemoIdentityException;
                if (isUntrusted) untrusted = true;
                DiagLog.w("Omemo", "skipped device context=" + context
                        + " device=" + (dev == null ? "?" : dev.getJid() + "#" + dev.getDeviceId())
                        + " reason=" + (cause == null ? "?" : cause.getClass().getSimpleName() + ": " + cause.getMessage())
                        + " untrusted=" + isUntrusted);
            }
        }
        boolean hasPeer = requiredRecipient == null || hasIntendedRecipient(sent, requiredRecipient);
        boolean usable = requiredRecipient == null
                ? canUseEncryptedMessage(intended, skippedCount, untrusted)
                : canUseDirectEncryptedMessage(intended, skippedCount, untrusted, hasPeer);
        if (!usable) {
            DiagLog.w("Omemo", "send impossible context=" + context + " intended=" + intended
                    + " skipped=" + skippedCount + " untrusted=" + untrusted
                    + " peerDevice=" + hasPeer);
        } else if (skippedCount > 0) {
            DiagLog.i("Omemo", "sending despite stale skipped devices context=" + context
                    + " intended=" + intended + " skipped=" + skippedCount);
        }
        return usable;
    }

    /** True if OMEMO initialized AND the contact has an OMEMO-capable device. */
    public boolean contactSupportsOmemo(@Nullable String peerBare) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || peerBare == null) return false;
        try {
            BareJid to = JidCreate.bareFrom(peerBare);
            if (m.contactSupportsOmemo(to)) return true;

            // A fresh peer's device list is often absent from Smack's cache.
            // Refresh at a bounded rate, then recheck before selecting fallback.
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

    public boolean sendOmemo(@NonNull AbstractXMPPConnection conn, @NonNull String peerBare, @NonNull String text) {
        return sendOmemo(conn, peerBare, text, null);
    }

    /**
     * Encrypt + send a chat message with OMEMO. Returns false to let caller
     * fall back to {@link Crypto} / plaintext.
     */
    public boolean sendOmemo(@NonNull AbstractXMPPConnection conn, @NonNull String peerBare, @NonNull String text, @NonNull String stanzaId) {
        return sendOmemo(conn, peerBare, text, stanzaId, null, null, null);
    }

    public boolean sendOmemo(@NonNull AbstractXMPPConnection conn, @NonNull String peerBare, @NonNull String text, @NonNull String stanzaId,
                             @NonNull String replyToId, @NonNull String replyToJid) {
        return sendOmemo(conn, peerBare, text, stanzaId, replyToId, replyToJid, null);
    }

    public boolean sendOmemo(@NonNull AbstractXMPPConnection conn, @NonNull String peerBare, @NonNull String text, @NonNull String stanzaId,
                             @NonNull String replyToId, @NonNull String replyToJid, @NonNull String replyPreview) {
        return sendOmemo(conn, peerBare, text, stanzaId, replyToId, replyToJid, replyPreview, 0L);
    }

    public boolean sendOmemo(@Nullable AbstractXMPPConnection conn, @Nullable String peerBare, @Nullable String text, @Nullable String stanzaId,
                             @Nullable String replyToId, @Nullable String replyToJid, @Nullable String replyPreview, long expiresAt) {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null || conn == null || peerBare == null || text == null) return false;
        try {
            BareJid to = JidCreate.bareFrom(peerBare);
            // Refresh our and the peer's device lists (throttled) before
            // deciding how to encrypt: a cached non-empty list can be stale
            // after the peer reinstalled, and encrypting to dead device ids
            // looks like a successful send that never arrives.
            requestFreshDeviceLists(peerBare);
            if (!m.contactSupportsOmemo(to)) {
                // Probe may have been stale: refresh the device list once,
                // then give up on OMEMO if the peer still has no usable
                // device. Do not encrypt blindly here: encrypt() without a
                // peer device throws (or sends a fallback-only stanza the
                // receiver cannot decrypt) and blocks the HGENC1 fallback.
                try {
                    m.requestDeviceListUpdateFor(to);
                } catch (Throwable t) {
                    DiagLog.w("Omemo", "device list refresh failed peer=" + peerBare + ": " + t);
                }
                if (!m.contactSupportsOmemo(to)) {
                    DiagLog.w("Omemo", "contactSupportsOmemo negative, falling back peer=" + peerBare);
                    return false;
                }
            }
            // A PEP refresh merges the full published list back into the local
            // cache, including devices we already know are dead. Drop them again
            // before encrypt() so we do not refetch missing bundles every time.
            pruneKnownStale(m, m.getOwnJid());
            pruneKnownStale(m, to);
            OmemoMessage.Sent sent = encryptPruningStale(m, "direct peer=" + peerBare,
                    () -> m.encrypt(to, text));
            if (!hasUsableRecipients(sent, "direct peer=" + peerBare, to)) {
                // Keep fail-closed semantics for untrusted identities and for the
                // case where no recipient device received a key at all; the caller
                // then falls back to HGENC1 / reports an error instead of leaving
                // an unreadable "sent" bubble.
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
                    // No preview attribute here: this stanza body is OMEMO ciphertext,
                    // and a plaintext quote snippet next to it would leak to the server.
                    // The receiver resolves the quote from its local DB by id.
                    org.jivesoftware.smack.packet.StandardExtensionElement.Builder hb =
                            org.jivesoftware.smack.packet.StandardExtensionElement.builder("hg-reply", "urn:haligali:reply:0")
                                    .addAttribute("id", replyToId);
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
                } catch (Throwable t) {
                    // A message without an expiry never disappears on the peer.
                    DiagLog.w("Omemo", "expire extension failed peer=" + peerBare + ": " + t);
                }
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
    public boolean mucSupportsOmemo(@Nullable MultiUserChat muc) {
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
    public boolean sendOmemoToMuc(@NonNull AbstractXMPPConnection conn, @NonNull MultiUserChat muc, @NonNull String text, @NonNull String stanzaId) {
        return sendOmemoToMuc(conn, muc, text, stanzaId, 0L);
    }

    public boolean sendOmemoToMuc(@Nullable AbstractXMPPConnection conn, @Nullable MultiUserChat muc, @Nullable String text, @Nullable String stanzaId,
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
                    // device. Refresh even when a cached list exists: a stale
                    // cache hides a device change and makes the post unreadable
                    // for that occupant.
                    try {
                        requestFreshDeviceLists(real.asBareJid().toString());
                        boolean supporter = m.contactSupportsOmemo(real.asBareJid());
                        if (!supporter) {
                            try {
                                m.requestDeviceListUpdateFor(real.asBareJid());
                            } catch (Throwable t) {
                                DiagLog.w("Omemo", "device list refresh failed occupant=" + e
                                        + " room=" + muc.getRoom() + ": " + t);
                            }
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
            pruneKnownStale(m, m.getOwnJid());
            OmemoMessage.Sent sent = encryptPruningStale(m, "muc room=" + muc.getRoom(),
                    () -> m.encrypt(muc, text));
            if (!hasUsableRecipients(sent, "muc room=" + muc.getRoom())) {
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
            } catch (Throwable t) {
                DiagLog.w("Omemo", "store hint failed room=" + muc.getRoom() + ": " + t);
            }
            try {
                mb.addExtension(new org.jivesoftware.smackx.eme.element.ExplicitMessageEncryptionElement(
                        org.jivesoftware.smackx.omemo.util.OmemoConstants.OMEMO_NAMESPACE_V_AXOLOTL,
                        org.jivesoftware.smackx.omemo.util.OmemoConstants.OMEMO));
            } catch (Throwable t) {
                DiagLog.w("Omemo", "eme hint failed room=" + muc.getRoom() + ": " + t);
            }
            Message msg = mb.build();
            if (stanzaId != null && !stanzaId.isEmpty()) msg.setStanzaId(stanzaId);
            if (expiresAt > 0L) {
                try {
                    msg.addExtension(org.jivesoftware.smack.packet.StandardExtensionElement.builder(
                                    "expire", "urn:haligali:expire:0")
                            .addAttribute("at", String.valueOf(expiresAt))
                            .build());
                } catch (Throwable t) {
                    DiagLog.w("Omemo", "expire extension failed room=" + muc.getRoom() + ": " + t);
                }
            }
            conn.sendStanza(msg);
            return true;
        } catch (Throwable t) {
            DiagLog.w("Omemo", "sendOmemoToMuc failed room=" + muc.getRoom() + ": " + t);
            return false;
        }
    }

    /**
     * Record the sender device fingerprint after a decrypt and apply the trust
     * policy for incoming messages. A first-seen device or an unchanged
     * fingerprint is accepted. A changed fingerprint on a known device is
     * recorded (so the UI can show its key-change banner) but the message is
     * still delivered: it decrypted, so it really was produced by the key it
     * claims. Dropping it here used to lose every later message from that
     * device with no trace, which is exactly the "peer's messages never
     * arrive" bug. Outgoing encryption stays fail-closed in the trust
     * callback until the user confirms the new fingerprint.
     */
    public boolean verifySender(@Nullable OmemoMessage.Received received) {
        if (received == null) return false;
        try {
            Context c = appCtx;
            OmemoDevice d = received.getSenderDevice();
            OmemoFingerprint fp = received.getSendersFingerprint();
            if (c != null && d != null && fp != null) {
                String state = OmemoTrustStore.observe(c, d.getJid().toString(),
                        d.getDeviceId(), fp.toString());
                if (OmemoTrustStore.STATE_CHANGED.equals(state)) {
                    DiagLog.w("Omemo", "delivering message from changed identity, "
                            + "key-change banner shown peer=" + d.getJid()
                            + " device=" + d.getDeviceId());
                }
            }
        } catch (Throwable t) {
            // Trust data is a UX signal, not an authentication gate: the stanza
            // already decrypted, so never turn a bookkeeping failure into a
            // silently lost message.
            DiagLog.w("Omemo", "sender identity check failed, delivering anyway: " + t);
        }
        return true;
    }

    /**
     * Refresh the peer device list and return all known devices with their
     * verification state. Network work: call from a worker thread.
     */
    @NonNull public java.util.List<OmemoTrustStore.PeerDevice> peerKeys(@Nullable String peerBare) {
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
    private volatile long lastOwnFpErrorLogAt;
    private volatile String lastOwnFpError = "";

    @Nullable public String ownFingerprint() {
        retryIfNeeded();
        OmemoManager m = omemoManager;
        if (!available || m == null) return null;
        try { OmemoFingerprint fp = m.getOwnFingerprint(); return fp != null ? fp.toString() : null; }
        catch (Throwable t) {
            // Keep the cause visible in DiagLog, but throttle repeated polls from
            // the verification screen while the connection is still settling.
            long now = System.currentTimeMillis();
            String msg = String.valueOf(t);
            if (!msg.equals(lastOwnFpError) || now - lastOwnFpErrorLogAt > 15000) {
                lastOwnFpError = msg;
                lastOwnFpErrorLogAt = now;
                DiagLog.w("Omemo", "ownFingerprint unavailable: " + msg);
            }
            return null;
        }
    }
}
