package com.haligali.messenger.call;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.ui.CallActivity;
import com.haligali.messenger.util.DiagLog;

import org.json.JSONObject;
import org.webrtc.AudioSource;
import org.webrtc.AudioTrack;
import org.webrtc.DataChannel;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * One audio call at a time, 1:1.
 *
 * <p>Signaling goes over the chat connection as a plain control body
 * ({@link #SIGNAL_PREFIX} plus JSON). Both ends run this app, so the payload
 * carries the full session description instead of a stanza-per-candidate
 * stream. Media is real WebRTC audio: ICE with the public STUN server, plus
 * TURN when credentials are configured.</p>
 */
public final class CallManager {

    /** Control body marker: "HGCALL1\n{json}". Never stored as a chat message. */
    public static final String SIGNAL_PREFIX = "HGCALL1\n";

    private static final String STUN_URL = "stun:turn.hydrachat.online:3478";
    private static final String[] TURN_URLS = {
            "turn:turn.hydrachat.online:3478?transport=udp",
            "turn:turn.hydrachat.online:3478?transport=tcp",
            "turns:turn.hydrachat.online:5349?transport=tcp"
    };
    private static final long RING_TIMEOUT_MS = 45_000L;
    private static final long GATHER_TIMEOUT_MS = 3_000L;

    public enum State { IDLE, DIALING, RINGING, CONNECTING, CONNECTED, ENDED, FAILED }

    /** UI hook: called on the main thread after every visible change. */
    public interface Listener {
        void onCallChanged();
    }

    private static CallManager instance;

    private final Context ctx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AudioManager audioManager;

    private State state = State.IDLE;
    private String peer;
    private String sessionId;
    private boolean outgoing;
    private long connectedAt;
    private String endReason = "";
    private boolean muted;
    private boolean speaker;

    private PeerConnectionFactory factory;
    private JavaAudioDeviceModule adm;
    private PeerConnection pc;
    private AudioSource source;
    private AudioTrack track;
    private String pendingOffer;

    // Guards against replayed/duplicate incoming offers (MAM, offline queue,
    // reconnect) turning into phantom calls. Bounded to avoid unbounded growth.
    private final java.util.Set<String> seenIncomingSessions =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<String>());

    private Runnable ringTimeout;

    private CallManager(Context ctx) {
        this.ctx = ctx;
        this.audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    }

    @NonNull public static synchronized CallManager get(@NonNull Context ctx) {
        if (instance == null) instance = new CallManager(ctx.getApplicationContext());
        return instance;
    }

    // ---------------- read-only state for the UI ----------------

    @NonNull public State state() { return state; }
    @NonNull public String peer() { return peer; }
    public boolean outgoing() { return outgoing; }
    public long connectedAt() { return connectedAt; }
    public boolean muted() { return muted; }
    public boolean speakerOn() { return speaker; }
    @NonNull public String endReason() { return endReason; }

    public void addListener(@Nullable Listener l) { if (l != null) listeners.add(l); }
    public void removeListener(@NonNull Listener l) { listeners.remove(l); }

    private void notifyChanged() {
        main.post(() -> {
            for (Listener l : listeners) {
                try { l.onCallChanged(); } catch (Throwable ignored) {}
            }
        });
    }

    private void setState(State s) {
        state = s;
        notifyChanged();
    }

    // ---------------- outgoing ----------------

    /** Starts an outgoing call. False when another call is already running. */
    public boolean startCall(@Nullable String peerBare) {
        if (peerBare == null || peerBare.trim().isEmpty()) return false;
        if (state != State.IDLE && state != State.ENDED && state != State.FAILED) return false;
        peer = peerBare;
        sessionId = UUID.randomUUID().toString();
        outgoing = true;
        muted = false;
        speaker = false;
        connectedAt = 0L;
        endReason = "";
        pendingOffer = null;
        setState(State.DIALING);
        openCallScreen();
        prepareAudio();
        worker.execute(() -> {
            try {
                ensureFactory();
                buildPeerConnection();
                createLocalAudio();
                pc.createOffer(new Sdp() {
                    @Override public void onCreateSuccess(SessionDescription sdp) {
                        pc.setLocalDescription(new Sdp(), sdp);
                        sendLocalSdpWhenReady("offer");
                    }
                    @Override public void onCreateFailure(String error) { fail("offer"); }
                }, audioConstraints());
                DiagLog.i("CALL", "outgoing offer started peer=" + peer);
            } catch (Throwable t) {
                DiagLog.w("CALL", "outgoing start failed: " + t);
                fail("init");
            }
        });
        scheduleRingTimeout();
        return true;
    }

    // ---------------- incoming ----------------

    /**
     * Signal entry point, called from the chat connection on its own thread.
     * The body after the marker is one JSON object.
     */
    public void onSignal(@NonNull String fromPeer, @NonNull String payload) {
        onSignal(fromPeer, payload, 0L);
    }

    public void onSignal(@NonNull String fromPeer, @NonNull String payload, long timestampOverride) {
        try {
            JSONObject o = new JSONObject(payload);
            String action = o.optString("a", "");
            String sid = o.optString("id", "");
            String sdp = o.optString("sdp", "");
            DiagLog.i("CALL", "signal action=" + action + " from=" + fromPeer);
            switch (action) {
                case "offer": onRemoteOffer(fromPeer, sid, sdp, timestampOverride); break;
                case "answer": onRemoteAnswer(fromPeer, sid, sdp); break;
                case "decline": remoteEnd(fromPeer, "declined", sid); break;
                case "busy": remoteEnd(fromPeer, "busy", sid); break;
                case "end": remoteEnd(fromPeer, "ended", sid); break;
                default: break;
            }
        } catch (Throwable t) {
            DiagLog.w("CALL", "bad signal: " + t);
        }
    }

    private void onRemoteOffer(String fromPeer, String sid, String sdp, long ts) {
        if (sdp == null || sdp.isEmpty()) return;
        final String key = (sid == null || sid.trim().isEmpty())
                ? (fromPeer + "#" + sdp.hashCode()) : sid.trim();
        // Drop replayed/duplicate offers so a stale stanza cannot start a call.
        if (!seenIncomingSessions.add(key)) {
            DiagLog.i("CALL", "duplicate offer ignored sid=" + key);
            return;
        }
        // Bound memory: keep only the most recent entries.
        synchronized (seenIncomingSessions) {
            while (seenIncomingSessions.size() > 128) {
                java.util.Iterator<String> it = seenIncomingSessions.iterator();
                if (it.hasNext()) { it.next(); it.remove(); }
                else break;
            }
        }
        // Any delayed/offline/archived offer is never a live call: do not ring,
        // just record a missed call. Only a truly live stanza (no delay stamp)
        // may start ringing.
        if (ts > 0L) {
            DiagLog.i("CALL", "delayed offer treated as missed peer=" + fromPeer + " ts=" + ts);
            logMissedCall(fromPeer, true);
            return;
        }
        if (state != State.IDLE && state != State.ENDED && state != State.FAILED) {
            // Already on a call: tell the other side instead of stealing the slot.
            sendSignalTo(fromPeer, sid, "busy", null);
            return;
        }
        peer = fromPeer;
        sessionId = sid == null || sid.isEmpty() ? UUID.randomUUID().toString() : sid;
        outgoing = false;
        muted = false;
        speaker = false;
        connectedAt = 0L;
        endReason = "";
        pendingOffer = sdp;
        setState(State.RINGING);
        openCallScreen();
        scheduleRingTimeout();
    }

    private void onRemoteAnswer(String fromPeer, String sid, String sdp) {
        if (!outgoing || sdp == null || sdp.isEmpty()) return;
        if (sid != null && !sid.isEmpty() && !sid.equals(sessionId)) return;
        prepareAudio();
        setState(State.CONNECTING);
        worker.execute(() -> {
            try {
                if (pc == null) {
                    ensureFactory();
                    buildPeerConnection();
                    createLocalAudio();
                }
                pc.setRemoteDescription(new Sdp(), new SessionDescription(
                        SessionDescription.Type.ANSWER, sdp));
            } catch (Throwable t) {
                fail("answer");
            }
        });
    }

    /** Accept the ringing call: answer with our own description. */
    public void accept() {
        if (state != State.RINGING || pendingOffer == null) return;
        cancelRingTimeout();
        prepareAudio();
        setState(State.CONNECTING);
        final String offer = pendingOffer;
        pendingOffer = null;
        worker.execute(() -> {
            try {
                ensureFactory();
                buildPeerConnection();
                createLocalAudio();
                pc.setRemoteDescription(new Sdp(), new SessionDescription(
                        SessionDescription.Type.OFFER, offer));
                pc.createAnswer(new Sdp() {
                    @Override public void onCreateSuccess(SessionDescription sdp) {
                        pc.setLocalDescription(new Sdp(), sdp);
                        sendLocalSdpWhenReady("answer");
                    }
                    @Override public void onCreateFailure(String error) { fail("answer"); }
                }, audioConstraints());
            } catch (Throwable t) {
                fail("accept");
            }
        });
    }

    /** Decline the ringing call. */
    public void decline() {
        if (state != State.RINGING) return;
        final String to = peer, sid = sessionId;
        sendSignalTo(to, sid, "decline", null);
        finishCall(State.ENDED, "declined");
    }

    /** Hang up: cancel a dialing call, decline a ringing one, end a live call. */
    public void hangup() {
        if (state == State.RINGING) { decline(); return; }
        if (state == State.IDLE || state == State.ENDED || state == State.FAILED) return;
        final String to = peer, sid = sessionId;
        sendSignalTo(to, sid, "end", null);
        finishCall(State.ENDED, "ended");
    }

    public void toggleMute() {
        muted = !muted;
        try {
            if (track != null) track.setEnabled(!muted);
            if (adm != null) adm.setMicrophoneMute(muted);
        } catch (Throwable ignored) {}
        notifyChanged();
    }

    public void toggleSpeaker() {
        speaker = !speaker;
        applySpeaker();
    }

    private void applySpeaker() {
        try {
            if (audioManager == null) return;
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            audioManager.setSpeakerphoneOn(speaker);
        } catch (Throwable ignored) {}
        notifyChanged();
    }

    /** Records a missed/unanswered call into the chat thread (Telegram-style). */
    private void logMissedCall(final String missedPeer, final boolean incomingMissed) {
        if (missedPeer == null) return;
        main.post(() -> {
            try {
                ChatStore.init(ctx);
                ChatStore.ensureThread(missedPeer, null);
                String text = incomingMissed
                        ? ctx.getString(R.string.call_status_missed)
                        : ctx.getString(R.string.call_status_no_answer);
                ChatStore.addMessage(new Msg(missedPeer, !incomingMissed,
                        "\ud83d\udcde " + text, false));
            } catch (Throwable ex) {
                com.haligali.messenger.util.DiagLog.w("CALL", "missed-call log failed: " + ex);
            }
        });
    }

    private void remoteEnd(String fromPeer, String reason, String sid) {
        if (peer == null || !peer.equalsIgnoreCase(fromPeer)) return;
        if (state == State.IDLE || state == State.ENDED || state == State.FAILED) return;
        // A late decline/end from a previous call with the same peer must not
        // tear down the current one.
        if (sid != null && !sid.trim().isEmpty() && sessionId != null
                && !sessionId.trim().isEmpty() && !sid.trim().equals(sessionId.trim())) {
            DiagLog.i("CALL", "stale " + reason + " signal ignored sid=" + sid + " current=" + sessionId);
            return;
        }
        finishCall(State.ENDED, reason);
    }

    // ---------------- media ----------------

    private void prepareAudio() {
        try {
            if (audioManager != null) audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        } catch (Throwable ignored) {}
        applySpeaker();
    }

    private void resetAudio() {
        try {
            if (audioManager != null) {
                audioManager.setSpeakerphoneOn(false);
                audioManager.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Throwable ignored) {}
    }

    private synchronized void ensureFactory() {
        if (factory != null) return;
        PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(ctx)
                        .setEnableInternalTracer(false)
                        .createInitializationOptions());
        adm = JavaAudioDeviceModule.builder(ctx)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule();
        factory = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .createPeerConnectionFactory();
        DiagLog.i("CALL", "webrtc factory ready");
    }

    private MediaConstraints audioConstraints() {
        MediaConstraints c = new MediaConstraints();
        c.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"));
        c.mandatory.add(new MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"));
        c.optional.add(new MediaConstraints.KeyValuePair("DtlsSrtpKeyAgreement", "true"));
        return c;
    }

    private void buildPeerConnection() {
        if (pc != null) return;
        List<PeerConnection.IceServer> ice = new ArrayList<>();
        try {
            ice.add(PeerConnection.IceServer.builder(STUN_URL).createIceServer());
        } catch (Throwable t) {
            DiagLog.w("CALL", "stun server rejected: " + t);
        }
        String turnUser = ctx.getSharedPreferences("haligali_prefs", Context.MODE_PRIVATE)
                .getString("call_turn_user", "hydra");
        String turnPass = ctx.getSharedPreferences("haligali_prefs", Context.MODE_PRIVATE)
                .getString("call_turn_pass", "HydraTurn2026!");
        if (turnUser == null || turnUser.trim().isEmpty()) turnUser = "hydra";
        if (turnPass == null || turnPass.trim().isEmpty()) turnPass = "HydraTurn2026!";
        if (turnUser != null && !turnUser.isEmpty() && turnPass != null && !turnPass.isEmpty()) {
            try {
                ice.add(PeerConnection.IceServer.builder(Arrays.asList(TURN_URLS))
                        .setUsername(turnUser)
                        .setPassword(turnPass)
                        .createIceServer());
            } catch (Throwable t) {
                DiagLog.w("CALL", "turn server rejected: " + t);
            }
        }
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(ice);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        cfg.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY;
        cfg.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE;
        cfg.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE;
        pc = factory.createPeerConnection(cfg, pcObserver);
        if (pc == null) throw new IllegalStateException("peer connection is null");
        DiagLog.i("CALL", "peer connection created turn=" + (turnUser != null && !turnUser.isEmpty()));
    }

    private void createLocalAudio() {
        if (source == null) source = factory.createAudioSource(audioConstraints());
        if (track == null) {
            track = factory.createAudioTrack("hydra-audio", source);
            track.setEnabled(!muted);
        }
        try { pc.addTrack(track, Collections.singletonList("hydra-call")); } catch (Throwable ignored) {}
    }

    private final PeerConnection.Observer pcObserver = new PeerConnection.Observer() {
        @Override public void onSignalingChange(PeerConnection.SignalingState s) {}
        @Override public void onIceConnectionReceivingChange(boolean receiving) {}
        @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) {}
        @Override public void onIceCandidate(IceCandidate candidate) {}
        @Override public void onIceCandidatesRemoved(IceCandidate[] candidates) {}
        @Override public void onAddStream(MediaStream stream) {}
        @Override public void onRemoveStream(MediaStream stream) {}
        @Override public void onDataChannel(DataChannel channel) {}
        @Override public void onRenegotiationNeeded() {}
        @Override public void onAddTrack(RtpReceiver receiver, MediaStream[] streams) {}
        @Override public void onTrack(RtpTransceiver transceiver) {}

        @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) {
            if (s == PeerConnection.IceConnectionState.CONNECTED
                    || s == PeerConnection.IceConnectionState.COMPLETED) {
                markConnected();
            } else if (s == PeerConnection.IceConnectionState.DISCONNECTED) {
                if (state == State.CONNECTED) setState(State.CONNECTING);
            } else if (s == PeerConnection.IceConnectionState.FAILED) {
                fail("network");
            }
        }

        @Override public void onConnectionChange(PeerConnection.PeerConnectionState s) {
            if (s == PeerConnection.PeerConnectionState.CONNECTED) markConnected();
            else if (s == PeerConnection.PeerConnectionState.FAILED) fail("network");
        }
    };

    private void markConnected() {
        if (state == State.CONNECTED) return;
        cancelRingTimeout();
        connectedAt = System.currentTimeMillis();
        setState(State.CONNECTED);
        DiagLog.i("CALL", "media connected peer=" + peer);
    }

    // ---------------- signaling out ----------------

    private void sendSignalTo(String toPeer, String sid, String action, String sdp) {
        if (toPeer == null || toPeer.isEmpty()) return;
        String payload;
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("id", sid == null ? "" : sid);
            o.put("a", action);
            if (sdp != null) o.put("sdp", sdp);
            payload = o.toString();
        } catch (Throwable t) {
            return;
        }
        final String body = SIGNAL_PREFIX + payload;
        final String to = toPeer;
        worker.execute(() -> {
            try { XmppManager.get(ctx).sendRawBody(to, body); } catch (Throwable t) {
                DiagLog.w("CALL", "signal send failed: " + t);
            }
        });
    }

    /** Waits for ICE gathering (or a short timeout), then sends the local SDP. */
    private void sendLocalSdpWhenReady(final String action) {
        final long deadline = System.currentTimeMillis() + GATHER_TIMEOUT_MS;
        main.post(new Runnable() {
            @Override public void run() {
                final PeerConnection p = pc;
                if (p == null) return;
                boolean complete;
                try {
                    complete = p.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE;
                } catch (Throwable t) {
                    complete = true;
                }
                if (!complete && System.currentTimeMillis() < deadline) {
                    main.postDelayed(this, 200);
                    return;
                }
                try {
                    SessionDescription sd = p.getLocalDescription();
                    if (sd != null) sendSignalTo(peer, sessionId, action, sd.description);
                } catch (Throwable t) {
                    DiagLog.w("CALL", "local sdp missing: " + t);
                }
            }
        });
    }

    // ---------------- timeouts and teardown ----------------

    private void scheduleRingTimeout() {
        cancelRingTimeout();
        ringTimeout = () -> {
            if (state == State.DIALING || state == State.RINGING) {
                final String to = peer, sid = sessionId;
                sendSignalTo(to, sid, outgoing ? "end" : "decline", null);
                finishCall(State.ENDED, outgoing ? "no_answer" : "missed");
            }
        };
        main.postDelayed(ringTimeout, RING_TIMEOUT_MS);
    }

    private void cancelRingTimeout() {
        if (ringTimeout != null) {
            main.removeCallbacks(ringTimeout);
            ringTimeout = null;
        }
    }

    private void fail(String reason) {
        DiagLog.w("CALL", "call failed reason=" + reason + " peer=" + peer);
        final String to = peer, sid = sessionId;
        if (to != null) sendSignalTo(to, sid, "end", null);
        finishCall(State.FAILED, reason);
    }

    private void finishCall(State finalState, String reason) {
        cancelRingTimeout();
        endReason = reason == null ? "" : reason;
        state = finalState;
        connectedAt = finalState == State.ENDED || finalState == State.FAILED ? connectedAt : 0L;
        notifyChanged();
        final PeerConnection p = pc;
        final AudioTrack t = track;
        final AudioSource s = source;
        pc = null;
        track = null;
        source = null;
        worker.execute(() -> {
            try { if (t != null) t.dispose(); } catch (Throwable ignored) {}
            try { if (s != null) s.dispose(); } catch (Throwable ignored) {}
            try { if (p != null) p.dispose(); } catch (Throwable ignored) {}
        });
        resetAudio();
        // Log a missed call into the chat thread, like Telegram's call history.
        final String missedPeer = peer;
        final String missedReason = reason == null ? "" : reason;
        if (missedPeer != null && ("missed".equals(missedReason) || "no_answer".equals(missedReason))) {
            final boolean incomingMissed = "missed".equals(missedReason);
            main.post(() -> {
                try {
                    ChatStore.init(ctx);
                    ChatStore.ensureThread(missedPeer, null);
                    String text = incomingMissed
                            ? ctx.getString(R.string.call_status_missed)
                            : ctx.getString(R.string.call_status_no_answer);
                    ChatStore.addMessage(new Msg(missedPeer, !incomingMissed,
                            "\ud83d\udcde " + text, false));
                } catch (Throwable ex) {
                    com.haligali.messenger.util.DiagLog.w("CALL", "missed-call log failed: " + ex);
                }
            });
        }
        muted = false;
        speaker = false;
        pendingOffer = null;
        main.postDelayed(() -> {
            if (state == State.ENDED || state == State.FAILED) {
                state = State.IDLE;
                peer = null;
                sessionId = null;
                connectedAt = 0L;
                notifyChanged();
            }
        }, 2500L);
    }

    private void openCallScreen() {
        main.post(() -> {
            try {
                Intent i = new Intent(ctx, CallActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                ctx.startActivity(i);
            } catch (Throwable t) {
                DiagLog.w("CALL", "cannot open call screen: " + t);
            }
        });
    }

    /** Minimal SDP callback: every call site handles only what it needs. */
    private static class Sdp implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription sdp) {}
        @Override public void onSetSuccess() {}
        @Override public void onCreateFailure(String error) {}
        @Override public void onSetFailure(String error) {}
    }
}
