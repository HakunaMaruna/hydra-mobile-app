package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * App-side OMEMO identity store: trust on first use (TOFU) plus a key-change alert.
 *
 * <p>Smack's own {@code TrustState} has only three values and returning
 * {@code undecided}/{@code untrusted} blocks encryption or drops messages. This
 * store keeps the UX trust state separately:
 * <ul>
 *   <li>{@link #STATE_UNVERIFIED} - first fingerprint seen, messages flow, user has not checked it;</li>
 *   <li>{@link #STATE_VERIFIED} - user compared the fingerprint and confirmed it;</li>
 *   <li>{@link #STATE_CHANGED} - the same device now advertises a different fingerprint.
 *       The old baseline stays, the new one is pending, and the UI shows a warning.</li>
 * </ul>
 * The key keyed by bare JID + OMEMO device id, so a normal new device (new id)
 * is just a new unverified key, while a changed identity on an existing device
 * is flagged. Confirming accepts the current fingerprint and marks it verified.
 */
public final class OmemoTrustStore {
    private static final String PREF = "omemo_trust";

    public static final String STATE_UNVERIFIED = "unverified";
    public static final String STATE_VERIFIED = "verified";
    public static final String STATE_CHANGED = "changed";

    /** A peer device as shown on the verification screen. */
    public static final class PeerDevice {
        public final String jid;
        public final int deviceId;
        public final String fingerprint;
        public final String previousFingerprint;
        public final String state;

        public PeerDevice(String jid, int deviceId, String fingerprint,
                          String previousFingerprint, String state) {
            this.jid = jid;
            this.deviceId = deviceId;
            this.fingerprint = fingerprint;
            this.previousFingerprint = previousFingerprint == null ? "" : previousFingerprint;
            this.state = state;
        }
    }

    private static final Set<Runnable> LISTENERS = new CopyOnWriteArraySet<>();

    private OmemoTrustStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static String normJid(String jid) {
        if (jid == null) return "";
        String j = jid.trim();
        int slash = j.indexOf('/');
        if (slash >= 0) j = j.substring(0, slash);
        return j.toLowerCase(Locale.ROOT);
    }

    private static String normFp(String fp) {
        if (fp == null) return "";
        return fp.replaceAll("\\s+", "").replace(":", "").toUpperCase(Locale.ROOT);
    }

    private static String baseKey(String jid, int deviceId) { return "base|" + jid + "|" + deviceId; }
    private static String pendingKey(String jid, int deviceId) { return "pending|" + jid + "|" + deviceId; }
    private static String prevKey(String jid, int deviceId) { return "prev|" + jid + "|" + deviceId; }
    private static String verifiedKey(String jid, int deviceId) { return "verified|" + jid + "|" + deviceId; }

    public static void addListener(@Nullable Runnable listener) {
        if (listener != null) LISTENERS.add(listener);
    }

    public static void removeListener(@Nullable Runnable listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    private static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Record a fingerprint seen for a peer device (from an encrypted stanza, a
     * bundle refresh or Smack's trust callback). Returns the resulting state.
     */
    @NonNull public static String observe(@Nullable Context ctx, @NonNull String peerJid, int deviceId, @NonNull String fingerprint) {
        if (ctx == null) return STATE_UNVERIFIED;
        String j = normJid(peerJid);
        String fp = normFp(fingerprint);
        if (j.isEmpty() || fp.isEmpty()) return STATE_UNVERIFIED;

        String state;
        boolean fire = false;
        synchronized (OmemoTrustStore.class) {
            SharedPreferences p = sp(ctx);
            String base = p.getString(baseKey(j, deviceId), "");
            String pending = p.getString(pendingKey(j, deviceId), "");
            boolean verified = p.getBoolean(verifiedKey(j, deviceId), false);

            if (base.isEmpty()) {
                p.edit()
                        .putString(baseKey(j, deviceId), fp)
                        .putBoolean(verifiedKey(j, deviceId), false)
                        .remove(pendingKey(j, deviceId))
                        .remove(prevKey(j, deviceId))
                        .apply();
                state = STATE_UNVERIFIED;
            } else if (base.equalsIgnoreCase(fp)) {
                // The peer is back on the accepted key: drop any stale change pending.
                if (!pending.isEmpty() && !pending.equalsIgnoreCase(fp)) {
                    p.edit()
                            .remove(pendingKey(j, deviceId))
                            .remove(prevKey(j, deviceId))
                            .apply();
                    fire = true;
                }
                state = verified ? STATE_VERIFIED : STATE_UNVERIFIED;
            } else {
                if (!pending.equalsIgnoreCase(fp)) {
                    p.edit()
                            .putString(pendingKey(j, deviceId), fp)
                            .putString(prevKey(j, deviceId), base)
                            .apply();
                    fire = true;
                }
                state = STATE_CHANGED;
            }
        }
        if (fire) notifyListeners();
        return state;
    }

    /**
     * User compared the current fingerprint and confirmed it. The passed
     * fingerprint must match the currently displayed (pending or baseline) key,
     * so a stale screen can never silently accept a newer key.
     */
    public static boolean confirm(@Nullable Context ctx, @NonNull String peerJid, int deviceId, @NonNull String fingerprint) {
        if (ctx == null) return false;
        String j = normJid(peerJid);
        String fp = normFp(fingerprint);
        if (j.isEmpty() || fp.isEmpty()) return false;

        boolean ok = false;
        synchronized (OmemoTrustStore.class) {
            SharedPreferences p = sp(ctx);
            String base = p.getString(baseKey(j, deviceId), "");
            String pending = p.getString(pendingKey(j, deviceId), "");
            boolean currentMatches;
            if (!pending.isEmpty()) {
                currentMatches = pending.equalsIgnoreCase(fp);
            } else {
                currentMatches = !base.isEmpty() && base.equalsIgnoreCase(fp);
            }
            if (currentMatches) {
                p.edit()
                        .putString(baseKey(j, deviceId), fp)
                        .putBoolean(verifiedKey(j, deviceId), true)
                        .remove(pendingKey(j, deviceId))
                        .remove(prevKey(j, deviceId))
                        .apply();
                ok = true;
            }
        }
        if (ok) notifyListeners();
        return ok;
    }

    /** True when at least one device of the peer has an unconfirmed key change. */
    public static boolean hasChangedKey(@Nullable Context ctx, @NonNull String peerJid) {
        if (ctx == null) return false;
        String j = normJid(peerJid);
        if (j.isEmpty()) return false;
        SharedPreferences p = sp(ctx);
        String prefix = "pending|" + j + "|";
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
            String key = e.getKey();
            if (key == null || !key.startsWith(prefix)) continue;
            Object value = e.getValue();
            if (!(value instanceof String)) continue;
            String pending = (String) value;
            if (pending.isEmpty()) continue;
            String dev = key.substring(prefix.length());
            String base = p.getString("base|" + j + "|" + dev, "");
            if (!base.isEmpty() && !base.equalsIgnoreCase(pending)) return true;
        }
        return false;
    }

    /**
     * Build the verification list for a peer. {@code live} holds fingerprints
     * fetched from the OMEMO device list right now; stored devices stay visible
     * even when the list could not be refreshed.
     */
    @NonNull public static List<PeerDevice> describe(@Nullable Context ctx, @NonNull String peerJid, @Nullable Map<Integer, String> live) {
        List<PeerDevice> out = new ArrayList<>();
        if (ctx == null) return out;
        String j = normJid(peerJid);
        if (j.isEmpty()) return out;

        Map<Integer, String> liveNorm = new HashMap<>();
        if (live != null) {
            for (Map.Entry<Integer, String> e : live.entrySet()) {
                if (e.getKey() == null) continue;
                String fp = normFp(e.getValue());
                if (!fp.isEmpty()) liveNorm.put(e.getKey(), fp);
            }
        }
        for (Map.Entry<Integer, String> e : liveNorm.entrySet()) {
            observe(ctx, j, e.getKey(), e.getValue());
        }

        SharedPreferences p = sp(ctx);
        TreeSet<Integer> ids = new TreeSet<>();
        String basePrefix = "base|" + j + "|";
        String pendingPrefix = "pending|" + j + "|";
        for (String key : p.getAll().keySet()) {
            if (key == null) continue;
            String rest = null;
            if (key.startsWith(basePrefix)) rest = key.substring(basePrefix.length());
            else if (key.startsWith(pendingPrefix)) rest = key.substring(pendingPrefix.length());
            if (rest == null) continue;
            try { ids.add(Integer.parseInt(rest)); } catch (Throwable ignored) {}
        }
        ids.addAll(liveNorm.keySet());

        for (int id : ids) {
            String base = p.getString(baseKey(j, id), "");
            String pending = p.getString(pendingKey(j, id), "");
            boolean verified = p.getBoolean(verifiedKey(j, id), false);
            String liveFp = liveNorm.get(id);
            String fingerprint;
            String prev = "";
            String state;
            if (!pending.isEmpty() && !base.isEmpty() && !pending.equalsIgnoreCase(base)) {
                fingerprint = pending;
                prev = base;
                state = STATE_CHANGED;
            } else if (!base.isEmpty()) {
                if (liveFp != null && !liveFp.equalsIgnoreCase(base)) {
                    fingerprint = liveFp;
                    prev = base;
                    state = STATE_CHANGED;
                } else {
                    fingerprint = base;
                    state = verified ? STATE_VERIFIED : STATE_UNVERIFIED;
                }
            } else if (liveFp != null) {
                fingerprint = liveFp;
                state = STATE_UNVERIFIED;
            } else {
                continue;
            }
            out.add(new PeerDevice(j, id, fingerprint, prev, state));
        }
        Collections.sort(out, (a, b) -> Integer.compare(a.deviceId, b.deviceId));
        return out;
    }
}
