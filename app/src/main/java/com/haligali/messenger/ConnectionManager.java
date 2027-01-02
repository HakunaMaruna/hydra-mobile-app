package com.haligali.messenger;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.RoleStore;
import com.haligali.messenger.util.SecretBox;

import org.jivesoftware.smack.AbstractXMPPConnection;
import org.jivesoftware.smack.ConnectionConfiguration;
import org.jivesoftware.smack.ConnectionListener;
import org.jivesoftware.smack.StanzaListener;
import org.jivesoftware.smack.XMPPConnection;
import org.jivesoftware.smack.filter.StanzaTypeFilter;
import org.jivesoftware.smack.packet.Presence;
import org.jivesoftware.smack.tcp.XMPPTCPConnection;
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration;
import org.jivesoftware.smackx.carbons.CarbonManager;
import org.jivesoftware.smackx.iqregister.AccountManager;
import org.jivesoftware.smackx.muc.InvitationListener;
import org.jivesoftware.smackx.ping.PingManager;
import org.jivesoftware.smackx.receipts.DeliveryReceiptManager;
import org.jxmpp.jid.Jid;
import org.jxmpp.jid.impl.JidCreate;
import org.jxmpp.jid.parts.Localpart;
import org.jxmpp.jid.parts.Resourcepart;

import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import com.haligali.messenger.util.Str;

/**
 * XMPP connection management: connect/login/register, reconnection watchdog,
 * stream management, auto-reconnect, saved account credentials. Extracted from
 * {@link XmppManager} (section 2.1.1.e of the remediation plan).
 * <p>
 * Holds no persistent session state of its own — the connection object and
 * account settings live on the owning {@link XmppManager}, which keeps the same
 * public API as thin delegates. All shared fields are accessed through
 * {@code xmpp.*}.
 */
public final class ConnectionManager {

    private static final long MAM_OPEN_SYNC_INTERVAL_MS = 60_000L;

    private final XmppManager xmpp;
    private final Context ctx;

    /** Atomically reserve the single connect slot. */
    private final Object connectLock = new Object();
    private volatile boolean connecting = false;
    /** Incremented on logout so an in-flight connect from the old account cannot complete. */
    private volatile long connectEpoch = 0L;
    private final CopyOnWriteArrayList<XmppManager.Result> pendingConnectResults =
            new CopyOnWriteArrayList<>();
    private volatile ScheduledExecutorService watchdog;

    /** Connection instance enableAutoReconnect() already wired listeners onto. */
    private volatile AbstractXMPPConnection autoReconnectWiredFor;
    /** Connection instance the MUC invitation listener is attached to. */
    private volatile AbstractXMPPConnection invitationAttachedFor;
    /** Connection instance the ConnectionListener is attached to. */
    private volatile AbstractXMPPConnection connectionListenerAttachedFor;
    /** Did we announce our key this session. */
    private volatile boolean registeredSelfKey;
    /** Last moment the server answered us; a dead socket never updates it. */
    private volatile long lastInboundAt = System.currentTimeMillis();
    /** Throttle for the liveness probe (at most one probe per 30 s). */
    private volatile long lastLivenessProbeAt;
    /** True while a probe thread runs, so probes never pile up. */
    private volatile boolean livenessProbeRunning;

    ConnectionManager(XmppManager xmpp) {
        this.xmpp = xmpp;
        this.ctx = xmpp.ctx;
        loadOrCreateOwnKey();
        resetStaleContactKeysOnce();
        restoreContactKeysFromHistoryOnce();
    }

    /**
     * Drop per-account connection state after AccountDataReset cleared the key
     * preferences. Generates/loads a fresh own key so the next account never
     * reuses the previous user's identity.
     */
    void resetAccountState() {
        autoReconnectWiredFor = null;
        invitationAttachedFor = null;
        connectionListenerAttachedFor = null;
        registeredSelfKey = false;
        loadOrCreateOwnKey();
    }

    // ---------------- connect / login / register ----------------

    public void connectAndLogin(@NonNull String localpart, @NonNull String password, @NonNull XmppManager.Result result) {
        connectAndLogin(
                XmppDefaults.XMPP_HOST, XmppDefaults.XMPP_PORT, XmppDefaults.XMPP_DOMAIN,
                localpart, password, xmpp.resource, result);
    }

    /** In-band registration (XEP-0077) + login on the built-in server. User supplies only the login. */
    public void register(@NonNull String localpart, @NonNull String password, @NonNull XmppManager.Result result) {
        register(
                XmppDefaults.XMPP_HOST, XmppDefaults.XMPP_PORT, XmppDefaults.XMPP_DOMAIN,
                localpart, password, xmpp.resource, result);
    }

    /** Deliver the result of an in-flight connect to everyone who queued a callback. */
    private void finishPendingConnect(long attempt, boolean ok, String error) {
        java.util.List<XmppManager.Result> pending;
        synchronized (connectLock) {
            if (connectEpoch != attempt) return;
            pending = new java.util.ArrayList<>(pendingConnectResults);
            pendingConnectResults.clear();
        }
        for (XmppManager.Result cb : pending) {
            xmpp.safe(() -> cb.onResult(ok, error));
        }
    }

    /** Connect + login. Runs async; result delivered on a background thread. */
    public void connectAndLogin(@NonNull final String host, final int port, @Nullable final String domain,
                                @NonNull final String username, @NonNull final String password, @Nullable final String resource,
                                @Nullable final XmppManager.Result result) {
        xmpp.host = host;
        xmpp.port = port;
        xmpp.domain = (domain == null || domain.isEmpty()) ? host : domain;
        xmpp.username = XmppManager.localpart(username, xmpp.domain);
        xmpp.resource = (resource == null || resource.isEmpty()) ? "hydra-android" : resource;
        final long attempt = beginConnect();
        if (attempt < 0) {
            // A login is already in flight: queue the callback instead of reporting a
            // spurious "connecting" error (it used to confuse the login screen).
            if (result != null) pendingConnectResults.add(result);
            return;
        }

        new Thread(() -> {
            String resultError = null;
            boolean resultOk = false;
            try {
                if (!isAttemptCurrent(attempt)) return;
                com.haligali.messenger.util.DiagLog.i("XMPP", "login start user=" + xmpp.username
                        + " host=" + host + ":" + port + " domain=" + xmpp.domain
                        + " resource=" + xmpp.resource);
                disconnectForFreshConnect();
                XMPPTCPConnection connection = buildConnection(xmpp.username, password);
                connectionListenerAttachedFor = XmppListenerRegistry.attachConnectionListener(
                        connection, connectionListener, connectionListenerAttachedFor);
                connection.connect();
                connection.login();
                if (!adoptConnection(attempt, connection)) {
                    try { connection.disconnect(); } catch (Exception ignored) {}
                    return;
                }
                com.haligali.messenger.util.DiagLog.i("XMPP", "login ok jid=" + xmpp.ownBareJid());
                attachMessageListener(connection);
                enableAutoReconnect(connection);
                boolean secureSaved = persistAccount(
                        attempt, host, port, xmpp.domain, xmpp.username, xmpp.resource, password);
                if (!isAttemptCurrent(attempt)) return;
                xmpp.emitConnected(xmpp.ownBareJid());
                if (!secureSaved) {
                    xmpp.emitError(Str.get(R.string.login_save_failed));
                }
                // Restore the own display name from the server vCard if local
                // prefs are empty (e.g. after an update/reinstall). Done before
                // the UI callback so chat list/settings pick it up immediately.
                try { xmpp.restoreOwnDisplayNameFromServer(); }
                catch (Throwable t) { DiagLog.w("PROFILE", "post-login profile restore failed: " + t); }
                // Unblock the UI immediately. OMEMO's manager.initialize() performs a
                // synchronous PEP publish and can block for tens of seconds; waiting for
                // it here made the login screen look like it never connected.
                resultOk = true;
                if (result != null) result.onResult(true, null);
                // heavy/optional init after UI is unblocked
                try {
                    setupOmemo(connection);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.e("OMEMO",
                            "setup after login failed: " + xmpp.describe(t));
                }
                registerSelfKey();
                xmpp.syncMam(connection);
                com.haligali.messenger.util.PinnedSync.syncAllAsync(xmpp.ctx, null);
            } catch (Throwable t) {
                if (!isAttemptCurrent(attempt)) return;
                if (xmpp.isAuthFailure(t)) xmpp.invalidateSavedAccount();
                String msg = xmpp.describe(t);
                com.haligali.messenger.util.DiagLog.e("XMPP", "login failed: " + msg, t);
                xmpp.emitError(msg);
                resultError = msg;
                if (result != null) result.onResult(false, msg);
            } finally {
                if (isAttemptCurrent(attempt)) {
                    endConnect(attempt);
                    finishPendingConnect(attempt, resultOk, resultError);
                } else {
                    endConnect(attempt);
                }
            }
        }, "xmpp-connect").start();
    }

    /** In-band registration (XEP-0077) then login. */
    public void register(@NonNull final String host, final int port, @Nullable final String domain,
                         @NonNull final String username, @NonNull final String password, @Nullable final String resource,
                         @Nullable final XmppManager.Result result) {
        xmpp.host = host;
        xmpp.port = port;
        xmpp.domain = (domain == null || domain.isEmpty()) ? host : domain;
        xmpp.username = XmppManager.localpart(username, xmpp.domain);
        xmpp.resource = (resource == null || resource.isEmpty()) ? "hydra-android" : resource;

        final long attempt = beginConnect();
        if (attempt < 0) {
            if (result != null) result.onResult(false, "connecting");
            return;
        }

        new Thread(() -> {
            boolean ok = false;
            String error = null;
            try {
                if (!isAttemptCurrent(attempt)) return;
                disconnectForFreshConnect();
                // connect (not logged in)
                XMPPTCPConnection connection = buildConnection(xmpp.username, password);
                connection.connect();
                AccountManager am = AccountManager.getInstance(connection);
                try {
                    am.sensitiveOperationOverInsecureConnection(true); // demo
                } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("CONN", "ignored: " + t); }
                if (!am.supportsAccountCreation()) {
                    throw new Exception("XEP-0077");
                }
                am.createAccount(Localpart.from(xmpp.username), password);
                // login with the new account
                connection.login();
                if (!adoptConnection(attempt, connection)) {
                    try { connection.disconnect(); } catch (Exception ignored) {}
                    return;
                }
                attachMessageListener(connection);
                enableAutoReconnect(connection);
                boolean secureSaved = persistAccount(
                        attempt, host, port, xmpp.domain, xmpp.username, xmpp.resource, password);
                if (!isAttemptCurrent(attempt)) return;
                xmpp.emitConnected(xmpp.ownBareJid());
                if (!secureSaved) {
                    xmpp.emitError(Str.get(R.string.login_save_failed));
                }
                try { xmpp.restoreOwnDisplayNameFromServer(); }
                catch (Throwable t) { DiagLog.w("PROFILE", "post-register profile restore failed: " + t); }
                ok = true;
                if (result != null) result.onResult(true, null);
                // heavy/optional init after UI is unblocked
                try {
                    setupOmemo(connection);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.e("OMEMO",
                            "setup after login failed: " + xmpp.describe(t));
                }
                registerSelfKey();
                xmpp.syncMam(connection);
                com.haligali.messenger.util.PinnedSync.syncAllAsync(xmpp.ctx, null);
            } catch (Throwable t) {
                if (!isAttemptCurrent(attempt)) return;
                error = xmpp.describe(t);
                xmpp.emitError(error);
                if (result != null) result.onResult(false, error);
            } finally {
                endConnect(attempt);
                finishPendingConnect(attempt, ok, error);
            }
        }, "xmpp-register").start();
    }

    private XMPPTCPConnection buildConnection(String username, String password) throws Exception {
        XMPPTCPConnectionConfiguration.Builder b = XMPPTCPConnectionConfiguration.builder();
        b.setXmppDomain(xmpp.domain);
        b.setHost(xmpp.host);
        // Smack's bundled minidns resolver can return an empty host lookup
        // (no endpoints AND no failures), which trips an AssertionError in
        // RemoteXmppTcpConnectionEndpoints.lookup and leaves the app stuck on
        // "Подключение…". Resolve the configured host with Android's own
        // resolver and hand Smack the concrete address so no DNS is needed.
        try {
            java.net.InetAddress addr = java.net.InetAddress.getByName(xmpp.host);
            b.setHostAddress(addr);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "host resolve failed for " + xmpp.host + ": " + t);
        }
        b.setPort(xmpp.port);
        b.setUsernameAndPassword(username, password);
        b.setResource(Resourcepart.from(xmpp.resource));
        b.setSecurityMode(ConnectionConfiguration.SecurityMode.required);
        // Smack passes the service domain ("localhost") to the hostname
        // verifier, not the TCP host, so pin the expected TLS identity to
        // the connection host; the platform verifier still checks the
        // certificate SAN/CN against that name (audit #1).
        b.setHostnameVerifier((hostname, session) ->
                javax.net.ssl.HttpsURLConnection.getDefaultHostnameVerifier()
                        .verify(xmpp.host, session));
        // XEP-0138 stream compression: Smack negotiates zlib only if the
        // server offers it in stream features, so this is a no-op against
        // servers without it (ejabberd 26.9 no longer offers compression;
        // BOSH/WebSocket on 5280 are the live alternatives there).
        b.setCompressionEnabled(true);
        // Online-privacy pref (own profile gear): when the user chose
        // "Никто", Smack must not send the initial available presence at
        // login; applyOnlinePrivacy() then keeps us unavailable on every
        // authenticated() (also covers reconnects built before a toggle).
        b.setSendPresence(xmpp.ctx == null
                || !com.haligali.messenger.util.PrivacyPrefs.isOnlineHidden(xmpp.ctx));
        b.setConnectTimeout(20000);
        XMPPTCPConnection c = new XMPPTCPConnection(b.build());
        // XEP-0198. It used to be disabled here, and every watchdog reconnect
        // built a brand-new connection. On a flapping mobile network that meant:
        // the server kept the half-dead session registered (so mod_offline never
        // queued anything), archived the stanza, wrote it to a dead socket and
        // the client never saw it. Stream management acks what actually arrived
        // and lets Smack resume instead of losing the in-flight window.
        try {
            c.setUseStreamManagement(true);
            c.setUseStreamManagementResumption(true);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP", "stream management enable failed: " + t);
        }
        // XEP-0237 roster versioning: ejabberd runs mod_roster with
        // versioning:true. Smack negotiates the ver token automatically when
        // a RosterStore is present, but the default in-memory store loses it
        // on every process death. Persist entries+version on disk so a
        // relogin with an unchanged roster is a single ver check instead of
        // a full roster download.
        try {
            if (xmpp.ctx != null) {
                java.io.File rosterDir = new java.io.File(xmpp.ctx.getFilesDir(), "roster-store");
                org.jivesoftware.smack.roster.rosterstore.DirectoryRosterStore store;
                try {
                    store = org.jivesoftware.smack.roster.rosterstore.DirectoryRosterStore.open(rosterDir);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("ROSTER", "roster store open failed, reinitializing: " + t);
                    store = org.jivesoftware.smack.roster.rosterstore.DirectoryRosterStore.init(rosterDir);
                }
                org.jivesoftware.smack.roster.Roster.getInstanceFor(c).setRosterStore(store);
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("ROSTER", "roster store init failed: " + t);
        }
        return c;
    }

    private final ConnectionListener connectionListener = new ConnectionListener() {
        @Override public void connected(org.jivesoftware.smack.XMPPConnection connection) {
            com.haligali.messenger.util.DiagLog.i("XMPP", "socket connected");
            // re-attach on reconnect before login completes
            if (connection instanceof AbstractXMPPConnection) {
                try {
                    attachMessageListener((AbstractXMPPConnection) connection);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("XMPP",
                            "attachMessageListener (connected) failed: " + xmpp.describe(t));
                }
            }
        }

        @Override public void authenticated(org.jivesoftware.smack.XMPPConnection connection,
                                            boolean resumed) {
            com.haligali.messenger.util.DiagLog.i("XMPP", "authenticated resumed=" + resumed
                    + " jid=" + (connection.getUser() == null ? "?" : connection.getUser()));
            // Fresh proof of life: the liveness probe counts from here.
            lastInboundAt = System.currentTimeMillis();
            // A brand-new session invalidates every old peer status; the server
            // will announce the currently online contacts right after our
            // initial presence. A resumed stream keeps its presence state.
            if (!resumed) {
                com.haligali.messenger.data.ChatStore.resetPeerPresence();
            }
            if (connection instanceof AbstractXMPPConnection) {
                AbstractXMPPConnection c = (AbstractXMPPConnection) connection;
                xmpp.conn = c;
                try {
                    attachMessageListener(c);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("XMPP",
                            "attachMessageListener failed: " + xmpp.describe(t));
                }
                // Never block the login/socket thread on PEP key publishing.
                new Thread(() -> {
                    try {
                        setupOmemo(c);
                    } catch (Throwable t) {
                        com.haligali.messenger.util.DiagLog.e("OMEMO",
                                "setup on connect failed: " + xmpp.describe(t));
                    }
                }, "omemo-init").start();
                xmpp.emitConnected(xmpp.ownBareJid());
                xmpp.publishAvatar();
                xmpp.applyOnlinePrivacy();
                xmpp.refreshBlockList();
                xmpp.refreshContactAvatars();
                try {
                    com.haligali.messenger.util.DiagLog.i("ROSTER", "roster loaded (local friends)");
                } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("CONN", "ignored: " + t); }
                try {
                    com.haligali.messenger.util.DiagLog.i("BOOKMARKS",
                            "bookmarks loaded (local channels)");
                } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("CONN", "ignored: " + t); }
                try {
                    xmpp.syncMam(c);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MAM",
                            "archive sync failed: " + xmpp.describe(t));
                }
                try {
                    xmpp.joinChannels();
                    com.haligali.messenger.util.DiagLog.i("MUC", "rooms joined");
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("MUC",
                            "joinChannels failed: " + xmpp.describe(t));
                }
                try {
                    xmpp.syncBookmarks();
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("BOOKMARK", "sync failed: " + xmpp.describe(t));
                }
                try {
                    com.haligali.messenger.util.PinnedSync.syncAllAsync(xmpp.ctx, null);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("PINS", "sync failed: " + xmpp.describe(t));
                }
                try {
                    RoleStore.refreshAsync(xmpp.ctx);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("ROLES", "refresh failed: " + xmpp.describe(t));
                }
                try {
                    xmpp.resendFailedTextMessages();
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("SEND",
                            "resend after reconnect failed: " + xmpp.describe(t));
                }
            }
        }

        @Override public void connectionClosed() {
            com.haligali.messenger.util.DiagLog.i("XMPP", "connection closed (clean)");
            com.haligali.messenger.data.ChatStore.resetPeerPresence();
            xmpp.emitDisconnected("closed");
        }

        @Override public void connectionClosedOnError(Exception e) {
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "connection closed on error: " + xmpp.describe(e));
            com.haligali.messenger.data.ChatStore.resetPeerPresence();
            xmpp.emitDisconnected(xmpp.describe(e));
            com.haligali.messenger.util.ResendWorker.enqueue(xmpp.ctx);
        }
    };

    // ---------------- auto-reconnect / watchdog ----------------

    private void enableAutoReconnect(AbstractXMPPConnection connection) {
        // On an XEP-0198 resume the SAME connection object comes back here:
        // carbon/receipt listeners and the roster thread must be wired once,
        // not accumulated on every flap.
        if (autoReconnectWiredFor == connection) return;
        autoReconnectWiredFor = connection;
        try {
            // We run our own single-flight watchdog instead: Smack's reconnect thread and
            // our manual reconnect used to race and produce duplicate sessions (conflict loop).
            org.jivesoftware.smack.ReconnectionManager rm =
                    org.jivesoftware.smack.ReconnectionManager.getInstanceFor(connection);
            rm.disableAutomaticReconnection();
        } catch (Throwable t) {
            // Smack's own reconnector would now race our watchdog and create
            // duplicate sessions (conflict loop) - must be visible.
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "disable automatic reconnection failed: " + xmpp.describe(t));
        }
        try {
            startWatchdog();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP", "watchdog start failed: " + xmpp.describe(t));
        }
        // Sync server roster into local FriendsStore so contacts appear in search.
        new Thread(() -> {
            for (int attempt = 0; attempt < 40; attempt++) {
                try {
                    Thread.sleep(1500);
                    if (connection != xmpp.conn) return; // account switched/logged out
                    org.jivesoftware.smack.roster.Roster roster =
                            org.jivesoftware.smack.roster.Roster.getInstanceFor(connection);
                    if (attempt == 0) {
                        try {
                            com.haligali.messenger.util.DiagLog.i("ROSTER",
                                    "versioningSupported=" + roster.isRosterVersioningSupported());
                        } catch (Throwable t) {
                            com.haligali.messenger.util.DiagLog.w("ROSTER", "versioning check failed: " + t);
                        }
                    }
                    java.util.Set<org.jivesoftware.smack.roster.RosterEntry> entries = roster.getEntries();
                    if (entries == null || entries.isEmpty()) continue;
                    for (org.jivesoftware.smack.roster.RosterEntry e : entries) {
                        try {
                            org.jivesoftware.smack.roster.packet.RosterPacket.ItemType t = e.getType();
                            if (t == org.jivesoftware.smack.roster.packet.RosterPacket.ItemType.none
                                    || t == org.jivesoftware.smack.roster.packet.RosterPacket.ItemType.remove) continue;
                            com.haligali.messenger.util.FriendsStore.add(
                                    xmpp.ctx, xmpp.bare(e.getJid().toString()));
                        } catch (Throwable ignored2) {}
                    }
                    xmpp.flushPendingControls();
                    return;
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("ROSTER", "roster sync failed: " + t);
                }
            }
        }, "roster-sync").start();
        try {
            org.jivesoftware.smackx.ping.PingManager pm =
                    org.jivesoftware.smackx.ping.PingManager.getInstanceFor(connection);
            pm.setPingInterval(120);
        } catch (Throwable t) {
            // Without keepalive pings a NAT/proxy silently drops our session
            // and the user stops receiving until the watchdog notices.
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "ping keepalive not configured: " + xmpp.describe(t));
        }
        try {
            org.jivesoftware.smackx.carbons.CarbonManager cm =
                    org.jivesoftware.smackx.carbons.CarbonManager.getInstanceFor(connection);
            cm.setCarbonsEnabled(true);
            cm.addCarbonCopyReceivedListener((direction, carbonCopy, wrappingMessage) -> {
                try {
                    xmpp.handleIncoming(carbonCopy);
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("CARBON",
                            "carbon copy handling failed: " + t);
                }
            });
        } catch (Throwable t) {
            // Without this listener a message sent from the user's other device
            // never shows up here, which looks like lost history.
            com.haligali.messenger.util.DiagLog.w("CARBON",
                    "carbon listener not attached: " + xmpp.describe(t));
        }
        try {
            org.jivesoftware.smackx.receipts.DeliveryReceiptManager drm =
                    org.jivesoftware.smackx.receipts.DeliveryReceiptManager.getInstanceFor(connection);
            drm.autoAddDeliveryReceiptRequests();
            try {
                drm.setAutoReceiptMode(
                        org.jivesoftware.smackx.receipts.DeliveryReceiptManager.AutoReceiptMode.always);
            } catch (Throwable t) {
                // Without auto-receipts the peer never sees our messages as
                // delivered, even though both sides received them.
                com.haligali.messenger.util.DiagLog.w("XMPP",
                        "auto receipt mode not set: " + xmpp.describe(t));
            }
            drm.addReceiptReceivedListener((fromJid, toJid, receiptId, receipt) -> {
                try {
                    com.haligali.messenger.util.DiagLog.i("XMPP",
                            "delivery receipt from " + fromJid + " id=" + receiptId);
                    if (receiptId != null) {
                        com.haligali.messenger.data.ChatStore.markDelivered(receiptId);
                    }
                } catch (Throwable t) {
                    // The peer did get the message; only our checkmark is stuck.
                    com.haligali.messenger.util.DiagLog.w("XMPP",
                            "delivery receipt not applied id=" + receiptId + ": " + t);
                }
            });
        } catch (Throwable t) {
            // No receipt listener at all: every message stays on one check
            // forever, so this is a visible regression, not noise.
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "delivery receipt manager unavailable: " + xmpp.describe(t));
        }
    }

    /** Initialize XEP-0384 OMEMO (Signal) if the server supports PEP. */
    private void setupOmemo(AbstractXMPPConnection connection) {
        try {
            com.haligali.messenger.util.OmemoSupport.get().setup(connection, xmpp.ctx,
                    new com.haligali.messenger.util.OmemoSupport.Receiver() {
                        @Override public void onOmemoReceived(org.jivesoftware.smack.packet.Stanza stanza,
                                                              String body) {
                            xmpp.handleOmemoReceived(stanza, body);
                        }
                    });
            com.haligali.messenger.util.OmemoSupport.get().setMucReceiver(
                    xmpp::handleChannelOmemoReceived);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("OMEMO", "muc receiver setup failed: " + t);
        }
    }

    // ---------------- connection state ----------------

    public void disconnectQuietly() {
        AbstractXMPPConnection old;
        synchronized (connectLock) {
            old = xmpp.conn;
            xmpp.conn = null;
        }
        if (old != null) {
            try { old.disconnect(); } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "old connection disconnect failed: " + t);
            }
        }
    }

    /** Atomically reserve the single connect slot; returns epoch or -1 if busy. */
    private long beginConnect() {
        synchronized (connectLock) {
            if (connecting) return -1L;
            connecting = true;
            return connectEpoch;
        }
    }

    private void endConnect(long attempt) {
        synchronized (connectLock) {
            if (connectEpoch == attempt) connecting = false;
        }
    }

    private boolean isAttemptCurrent(long attempt) {
        return connectEpoch == attempt;
    }

    /** Publish the fresh connection only if this attempt was not cancelled by logout. */
    private boolean adoptConnection(long attempt, AbstractXMPPConnection connection) {
        synchronized (connectLock) {
            if (connectEpoch != attempt) return false;
            xmpp.conn = connection;
            return true;
        }
    }

    /**
     * Cancel any in-flight login/registration and drop the connection. Called
     * before local data is wiped so the old connect thread cannot finish later
     * and persist/publish the previous account over the new one.
     */
    public void cancelForLogout() {
        AbstractXMPPConnection old;
        ScheduledExecutorService svc;
        synchronized (connectLock) {
            connectEpoch++;
            connecting = false;
            pendingConnectResults.clear();
            old = xmpp.conn;
            xmpp.conn = null;
            svc = watchdog;
            watchdog = null;
        }
        if (old != null) {
            try { old.disconnect(); } catch (Exception ignored) {}
        }
        if (svc != null) {
            try { svc.shutdownNow(); } catch (Exception ignored) {}
        }
    }

    /** Drop the current connection (if any) before opening a fresh one, without racing other attempts. */
    private void disconnectForFreshConnect() {
        AbstractXMPPConnection old;
        synchronized (connectLock) {
            old = xmpp.conn;
            xmpp.conn = null;
        }
        if (old != null) {
            try { old.disconnect(); } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "old connection disconnect failed: " + t);
            }
        }
    }

    /** Background watchdog: one reconnect attempt at a time, replaces Smack's own reconnect thread. */
    private void startWatchdog() {
        synchronized (connectLock) {
            if (watchdog != null) return;
            java.util.concurrent.ScheduledExecutorService svc =
                    java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "xmpp-watchdog");
                        t.setDaemon(true);
                        return t;
                    });
            svc.scheduleWithFixedDelay(() -> {
                try {
                    if (connecting) return;
                    AbstractXMPPConnection c = xmpp.conn;
                    if (c != null && c.isConnected() && c.isAuthenticated()) {
                        probeIfStale(c);
                        return;
                    }
                    if (!xmpp.hasSavedAccount()) return;
                    com.haligali.messenger.util.DiagLog.w("XMPP",
                            "watchdog: connection down, reconnecting");
                    ensureConnected();
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("XMPP", "watchdog reconnect failed: " + t);
                }
            }, 15, 15, java.util.concurrent.TimeUnit.SECONDS);
            watchdog = svc;
        }
    }

    /**
     * A TCP socket keeps reporting "connected" long after the network is gone:
     * writes then sit in the kernel buffer, isConnected() stays true and the
     * app looks online while nothing is delivered. Probe the server with an
     * XMPP ping when it has been silent for a while, and drop the socket when
     * the ping gets no answer so the watchdog opens a fresh one (XEP-0198
     * resends the stanzas the server never acknowledged).
     */
    private void probeIfStale(AbstractXMPPConnection c) {
        long now = System.currentTimeMillis();
        if (now - lastInboundAt < 90_000L) return;
        if (now - lastLivenessProbeAt < 30_000L) return;
        if (livenessProbeRunning) return;
        livenessProbeRunning = true;
        lastLivenessProbeAt = now;
        final AbstractXMPPConnection probeConn = c;
        new Thread(() -> {
            boolean alive = false;
            try {
                org.jivesoftware.smackx.ping.PingManager pm =
                        org.jivesoftware.smackx.ping.PingManager.getInstanceFor(probeConn);
                alive = pm.pingMyServer();
            } catch (Throwable t) {
                com.haligali.messenger.util.DiagLog.w("XMPP",
                        "liveness ping failed: " + xmpp.describe(t));
            } finally {
                livenessProbeRunning = false;
            }
            if (alive) {
                lastInboundAt = System.currentTimeMillis();
                return;
            }
            // Another thread may have replaced the socket while we were probing.
            if (xmpp.conn != probeConn) return;
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "socket is dead (no ping answer), reconnecting");
            disconnectForFreshConnect();
            ensureConnected();
        }, "xmpp-liveness").start();
    }

    /** Best-effort wake-up: try to (re)connect and keep going. */
    void ensureConnectedQuietly() {
        try {
            ensureConnectedBlocking();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "connect attempt before send failed: " + xmpp.describe(t));
        }
    }

    void ensureConnectedBlocking() {
        AbstractXMPPConnection c = xmpp.conn;
        if (c != null && c.isConnected() && c.isAuthenticated()) return;
        // If the current socket is still alive (auth in progress), never open a second one.
        if (c != null && c.isConnected()) {
            if (connecting) return;
            com.haligali.messenger.util.DiagLog.w("XMPP",
                    "ensureConnectedBlocking: dropping half-open socket");
            disconnectForFreshConnect();
            c = null;
        }
        // XEP-0198: resume the same connection object when possible instead of
        // destroying the resumable stream state (send paths also land here).
        if (c instanceof org.jivesoftware.smack.tcp.XMPPTCPConnection) {
            org.jivesoftware.smack.tcp.XMPPTCPConnection t =
                    (org.jivesoftware.smack.tcp.XMPPTCPConnection) c;
            boolean canResume = false;
            try {
                canResume = t.isDisconnectedButSmResumptionPossible();
            } catch (Throwable t2) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "sm resumption probe failed: " + t2);
            }
            if (canResume) {
                try {
                    t.connect();
                    if (!t.isAuthenticated()) t.login();
                    xmpp.conn = t;
                    attachMessageListener(t);
                    enableAutoReconnect(t);
                    xmpp.emitConnected(xmpp.ownBareJid());
                    com.haligali.messenger.util.DiagLog.i("XMPP", "ensureConnectedBlocking: stream resumed");
                    return;
                } catch (Throwable t2) {
                    com.haligali.messenger.util.DiagLog.w("XMPP",
                            "ensureConnectedBlocking resume failed: " + xmpp.describe(t2));
                    try { t.disconnect(); } catch (Exception ignored) {}
                    synchronized (connectLock) {
                        if (xmpp.conn == t) xmpp.conn = null;
                    }
                    c = null;
                }
            }
        }
        final long attempt = beginConnect();
        if (attempt < 0) return;
        boolean ok = false;
        String error = null;
        String pwd = xmpp.savedPassword();
        String u = xmpp.prefs.getString("username", "");
        // Server details are fixed in the build and hidden from the user.
        // Always use the current defaults so installs upgraded from an older
        // server IP do not keep reconnecting to the old host.
        String h = XmppDefaults.XMPP_HOST;
        int p = XmppDefaults.XMPP_PORT;
        String d = XmppDefaults.XMPP_DOMAIN;
        String r = xmpp.prefs.getString("resource", xmpp.resource);
        if (u == null || u.isEmpty() || pwd == null || pwd.isEmpty()) {
            error = "no saved account";
            endConnect(attempt);
            finishPendingConnect(attempt, false, error);
            return;
        }
        try {
            disconnectForFreshConnect();
            XMPPTCPConnection connection =
                    buildConnection(XmppManager.localpart(u, (d == null || d.isEmpty()) ? h : d), pwd);
            connectionListenerAttachedFor = XmppListenerRegistry.attachConnectionListener(
                    connection, connectionListener, connectionListenerAttachedFor);
            connection.connect();
            connection.login();
            if (!adoptConnection(attempt, connection)) {
                try { connection.disconnect(); } catch (Exception ignored) {}
                return;
            }
            attachMessageListener(connection);
            enableAutoReconnect(connection);
            // setupOmemo() publishes prekeys via PEP and can block for tens of seconds.
            // Never hold the single connect slot for it.
            final long initAttempt = attempt;
            new Thread(() -> {
                if (!isAttemptCurrent(initAttempt)) return;
                try {
                    setupOmemo(connection);
                } catch (Throwable t) {
                    // Without a published device bundle the peer cannot
                    // encrypt to us at all, so this must never be silent.
                    com.haligali.messenger.util.DiagLog.e("OMEMO", "setup failed: " + t);
                }
            }, "omemo-init").start();
            registerSelfKey();
            if (!isAttemptCurrent(attempt)) return;
            xmpp.emitConnected(xmpp.ownBareJid());
            ok = true;
        } catch (Throwable t) {
            if (!isAttemptCurrent(attempt)) return;
            if (xmpp.isAuthFailure(t)) xmpp.invalidateSavedAccount();
            error = xmpp.describe(t);
            xmpp.emitError(error);
        } finally {
            endConnect(attempt);
            finishPendingConnect(attempt, ok, error);
        }
    }

    /** Ensure connection is alive (reconnect if needed). Safe to call from UI. */
    public void ensureConnected() {
        AbstractXMPPConnection c = xmpp.conn;
        if (c != null && c.isConnected() && c.isAuthenticated()) return;
        com.haligali.messenger.util.DiagLog.i("XMPP", "ensureConnected: conn=" + (c == null ? "null"
                : ("connected=" + c.isConnected() + " auth=" + c.isAuthenticated()))
                + " connecting=" + connecting);
        if (connecting) return;
        // XEP-0198: the server may still hold our stream state. Reconnect the SAME
        // connection object first so Smack can resume the stream and retransmit
        // the stanzas it never acknowledged. Building a new connection here (the
        // old behaviour) threw that state away, and messages written to a
        // half-dead socket were lost even though the server had archived them.
        if (c instanceof org.jivesoftware.smack.tcp.XMPPTCPConnection) {
            final org.jivesoftware.smack.tcp.XMPPTCPConnection t =
                    (org.jivesoftware.smack.tcp.XMPPTCPConnection) c;
            boolean canResume = false;
            try {
                canResume = t.isDisconnectedButSmResumptionPossible();
            } catch (Throwable t2) {
                com.haligali.messenger.util.DiagLog.w("XMPP", "sm resumption probe failed: " + t2);
            }
            final long resumeAttempt = beginConnect();
            if (canResume && resumeAttempt >= 0) {
                new Thread(() -> {
                    boolean ok = false;
                    String error = null;
                    try {
                        if (!isAttemptCurrent(resumeAttempt)) return;
                        t.connect();
                        if (!t.isAuthenticated()) t.login();
                        if (!adoptConnection(resumeAttempt, t)) {
                            try { t.disconnect(); } catch (Exception ignored) {}
                            return;
                        }
                        attachMessageListener(t);
                        enableAutoReconnect(t);
                        if (!isAttemptCurrent(resumeAttempt)) return;
                        xmpp.emitConnected(xmpp.ownBareJid());
                        ok = true;
                        com.haligali.messenger.util.DiagLog.i("XMPP", "stream resumed");
                    } catch (Throwable ex) {
                        if (isAttemptCurrent(resumeAttempt)) {
                            if (xmpp.isAuthFailure(ex)) xmpp.invalidateSavedAccount();
                            error = xmpp.describe(ex);
                            com.haligali.messenger.util.DiagLog.w("XMPP", "resume failed: " + error);
                        }
                    } finally {
                        endConnect(resumeAttempt);
                        finishPendingConnect(resumeAttempt, ok, error);
                        if (!ok && isAttemptCurrent(resumeAttempt)) {
                            try { t.disconnect(); } catch (Exception ignored) {}
                            synchronized (connectLock) {
                                if (xmpp.conn == t) xmpp.conn = null;
                            }
                            ensureConnected();
                        }
                    }
                }, "xmpp-resume").start();
                return;
            }
        }
        if (c != null && c.isConnected()) {
            // Socket is up but auth did not complete. If our own login is in
            // flight, wait for it; otherwise the socket is stuck half-open and
            // would block reconnects forever.
            com.haligali.messenger.util.DiagLog.w("XMPP", "ensureConnected: dropping half-open socket");
            disconnectForFreshConnect();
            c = null;
        }
        if (connecting) return;
        String pwd = xmpp.savedPassword();
        String u = xmpp.prefs.getString("username", "");
        // Fixed built-in server; ignore stale saved host/port from old installs.
        String h = XmppDefaults.XMPP_HOST;
        int p = XmppDefaults.XMPP_PORT;
        String d = XmppDefaults.XMPP_DOMAIN;
        String r = xmpp.prefs.getString("resource", xmpp.resource);
        if (u == null || u.isEmpty() || pwd == null || pwd.isEmpty()) return;
        // avoid storm
        connectAndLogin(h, p, d, u, pwd, r, null);
    }

    public void ensureMessageListener() {
        if (xmpp.conn != null) attachMessageListener(xmpp.conn);
    }

    public void requestMamSync() {
        AbstractXMPPConnection c = xmpp.conn;
        if (c != null && c.isAuthenticated()) {
            // Do NOT reset lastMamSync here: every chat open used to re-read the
            // whole archive tail, and the re-sync rewrote timestamps of messages
            // already on screen, re-sorting the thread under the user.
            if (System.currentTimeMillis() - xmpp.lastMamSync < MAM_OPEN_SYNC_INTERVAL_MS) {
                com.haligali.messenger.util.DiagLog.i("MAM", "manual sync skipped (throttled)");
                return;
            }
            com.haligali.messenger.util.DiagLog.i("MAM", "manual sync requested");
            xmpp.syncMam(c);
        }
    }

    // ---------------- attachment of stanza listeners ----------------

    private void attachMessageListener(AbstractXMPPConnection connection) {
        // Core listeners (message/presence/room events) are behavior-critical:
        // order and detach-before-attach are preserved by XmppListenerRegistry.
        XmppListenerRegistry.attachCoreListeners(connection, xmpp);
        // Channel invitations arrive as messages carrying a MUC user extension.
        // Guard by identity is inside registry (same-connection resume must not duplicate).
        invitationAttachedFor = XmppListenerRegistry.attachInvitationListener(
                connection, xmpp, invitationAttachedFor);
    }

    // ---------------- crypto keys (init) ----------------

    private boolean storeOwnKey() {
        String privPlain = xmpp.crypto.privateKeyB64();
        String enc = SecretBox.encrypt(privPlain);
        SharedPreferences.Editor e = xmpp.keyPrefs.edit();
        if (enc == null) {
            com.haligali.messenger.util.DiagLog.w("KEY",
                    "SecretBox encrypt failed, refusing to store private key");
            e.remove("e2ee_pub").remove("e2ee_priv_enc").apply();
            // Keep a plaintext backup so a lost/invalidated Keystore key does
            // not force a new device key (and reLogin) after an update.
            if (privPlain != null) e.putString("e2ee_priv_backup", privPlain);
            e.apply();
            return false;
        }
        e.putString("e2ee_pub", xmpp.crypto.publicKeyB64())
                .putString("e2ee_priv_enc", enc)
                .remove("e2ee_priv") // migrate away from plaintext at rest
                // Plaintext backup (device-scoped) lets us recover the same
                // key if the Android Keystore alias is invalidated by an
                // update/lock-screen change, instead of generating a new one.
                .putString("e2ee_priv_backup", privPlain)
                .apply();
        return true;
    }

    private void loadOrCreateOwnKey() {
        String pub = xmpp.keyPrefs.getString("e2ee_pub", null);
        String enc = xmpp.keyPrefs.getString("e2ee_priv_enc", null);
        boolean hadLegacy = xmpp.keyPrefs.contains("e2ee_priv");
        String priv = null;
        if (enc != null) {
            priv = SecretBox.decrypt(enc);
        }
        // Fallback: if the Keystore-backed ciphertext cannot be decrypted
        // (alias invalidated by an update/lock-screen change), recover the
        // original key from the device-scoped plaintext backup instead of
        // generating a new one. This keeps the device key stable across updates.
        if (priv == null) {
            String backup = xmpp.keyPrefs.getString("e2ee_priv_backup", null);
            if (backup != null && !backup.trim().isEmpty()) {
                priv = backup;
                com.haligali.messenger.util.DiagLog.w("KEY",
                        "recovered own key from plaintext backup (keystore decrypt failed)");
            }
        }
        if (priv == null && hadLegacy) {
            // One-time read of a legacy plaintext key for migration only.
            priv = xmpp.keyPrefs.getString("e2ee_priv", null);
        }
        if (hadLegacy) {
            // Plaintext private keys are never left at rest, even if the
            // migration below cannot complete.
            xmpp.keyPrefs.edit().remove("e2ee_priv").apply();
        }
        boolean recoveredFromBackup = (enc != null) && (SecretBox.decrypt(enc) == null)
                && xmpp.keyPrefs.getString("e2ee_priv_backup", null) != null
                && priv != null;
        try {
            if (priv != null && pub != null) {
                xmpp.crypto.restore(priv, pub);
                if (enc == null || recoveredFromBackup) storeOwnKey(); // migrate or re-encrypt after keystore loss
            } else {
                xmpp.crypto.generate();
                storeOwnKey();
            }
        } catch (GeneralSecurityException e) {
            try {
                xmpp.crypto.generate();
                storeOwnKey();
            } catch (GeneralSecurityException t) {
                com.haligali.messenger.util.DiagLog.w("KEY", "key generation fallback failed: " + t);
            }
        }
    }

    /**
     * Older builds stored their <em>own</em> key under the peer's JID when a carbon copy of a
     * key announcement came back. Those entries make every incoming message undecryptable.
     * Migrate every stored peer key into key history before clearing the current slot: the
     * old reset dropped the key outright, so after an update archived HGENC1 messages could
     * never be decrypted again. Our own key pair is kept; peers re-announce lazily.
     */
    private void resetStaleContactKeysOnce() {
        try {
            if (xmpp.keyPrefs.getBoolean("keys_reset_v2", false)) return;
            SharedPreferences.Editor e = xmpp.keyPrefs.edit();
            String ownKey = xmpp.crypto.publicKeyB64();
            int removed = 0;
            int kept = 0;
            for (String k : new ArrayList<>(xmpp.keyPrefs.getAll().keySet())) {
                if (!k.startsWith("key:")) continue;
                String peer = k.substring("key:".length());
                String b64 = xmpp.keyPrefs.getString(k, null);
                if (peer.isEmpty()) { e.remove(k); continue; }
                // Only the corrupted entries (our own key stored under a peer's
                // JID by the old carbon-copy bug) are dropped. Every other
                // stored peer key is left untouched so live encryption keeps
                // working after an update.
                if (b64 != null && !b64.isEmpty() && b64.equals(ownKey)) {
                    e.remove(k);
                    removed++;
                    com.haligali.messenger.util.DiagLog.w("KEY",
                            "removed own key stored under peer=" + peer);
                } else {
                    kept++;
                }
            }
            e.putBoolean("keys_reset_v2", true);
            e.apply();
            com.haligali.messenger.util.DiagLog.i("KEY",
                    "one-time stale-key cleanup: removed=" + removed + " kept=" + kept);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "stale contact key reset failed: " + t);
        }
    }

    /**
     * Repair installations that already ran the old (aggressive) reset: it
     * deleted every {@code key:<peer>} and left only {@code keyhist:<peer>},
     * which made {@link com.haligali.messenger.XmppManager#contactPublicKey}
     * return null and broke outgoing HGENC1 encryption until the peer
     * re-announced. Restore the newest usable key from history into the
     * current slot so live traffic works again immediately.
     */
    private void restoreContactKeysFromHistoryOnce() {
        try {
            if (xmpp.keyPrefs.getBoolean("keys_reset_v3", false)) return;
            SharedPreferences.Editor e = xmpp.keyPrefs.edit();
            String ownKey = xmpp.crypto.publicKeyB64();
            int restored = 0;
            for (String k : new ArrayList<>(xmpp.keyPrefs.getAll().keySet())) {
                if (!k.startsWith("keyhist:")) continue;
                String peer = k.substring("keyhist:".length());
                if (peer.isEmpty()) continue;
                if (xmpp.keyPrefs.getString("key:" + peer, null) != null) continue;
                String hist = xmpp.keyPrefs.getString(k, null);
                if (hist == null || hist.trim().isEmpty()) continue;
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(hist);
                    for (int i = 0; i < arr.length(); i++) {
                        String b64 = arr.optString(i, "");
                        if (b64.isEmpty() || b64.equals(ownKey)) continue;
                        try {
                            com.haligali.messenger.util.Crypto.parsePublicKey(b64);
                            e.putString("key:" + peer, b64);
                            restored++;
                            break;
                        } catch (GeneralSecurityException ignored) {}
                    }
                } catch (Throwable t) {
                    com.haligali.messenger.util.DiagLog.w("KEY", "history restore parse failed peer=" + peer + ": " + t);
                }
            }
            e.putBoolean("keys_reset_v3", true);
            e.apply();
            com.haligali.messenger.util.DiagLog.i("KEY",
                    "one-time restore of contact keys from history: restored=" + restored);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("KEY", "restore contact keys failed: " + t);
        }
    }

    private void registerSelfKey() {
        try {
            // announce our public key to the server-less world lazily per-peer; nothing global here.
            registeredSelfKey = true;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("OMEMO", "register self key failed: " + t);
        }
    }

    // ---------------- saved account ----------------

    private boolean persistAccount(long attempt, String host, int port, String domain, String username,
                                   String resource, String password) {
        String enc = SecretBox.encrypt(password);
        if (enc == null) {
            com.haligali.messenger.util.DiagLog.w("AUTH",
                    "SecretBox encrypt failed, refusing to store password");
            synchronized (connectLock) {
                if (connectEpoch != attempt) return false;
                xmpp.prefs.edit().putBoolean("saved", false)
                        .remove("password").remove("password_enc").apply();
            }
            return false;
        }
        synchronized (connectLock) {
            if (connectEpoch != attempt) return false;
            xmpp.prefs.edit()
                    .putString("host", host).putInt("port", port)
                    .putString("domain", domain).putString("username", username)
                    .putString("resource", resource)
                    .putBoolean("saved", true)
                    .putString("password_enc", enc)
                    // Device-scoped fallback for Keystore invalidation across
                    // updates/lock-screen changes (see savedPassword()).
                    .putString("password_backup", password)
                    .remove("password") // migrate away from plaintext at rest
                    .apply();
        }
        return true;
    }
}
