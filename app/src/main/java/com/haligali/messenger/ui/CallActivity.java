package com.haligali.messenger.ui;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.call.CallManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.util.AvatarStore;

import java.util.Locale;

/**
 * Full-screen call screen, Telegram style: photo, name, one status line and
 * round buttons over a dark gradient. Two button sets swap by state:
 * answer/decline while ringing, mic/speaker/hang-up otherwise.
 */
public class CallActivity extends BaseActivity {

    private CallManager calls;
    private TextView name;
    private TextView status;
    private TextView letter;
    private ImageView photo;
    private ImageButton btnMute;
    private ImageButton btnSpeaker;
    private ImageButton btnSpeakerIncoming;
    private ImageButton btnEnd;
    private ImageButton btnAccept;
    private ImageButton btnDecline;
    private View activeRow;
    private View incomingRow;

    private final Handler ticker = new Handler(Looper.getMainLooper());
    private final Handler soundHandler = new Handler(Looper.getMainLooper());
    private boolean finishPending;
    private MediaPlayer ringPlayer;
    private ToneGenerator toneGen;
    private Runnable toneLoop;
    private String pendingPeer;

    private final CallManager.Listener listener = this::render;

    private final ActivityResultLauncher<String> micPermission =
            registerForActivityResult(new ActivityResultContracts.RequestPermission(), granted -> {
                if (!granted) {
                    Toast.makeText(this, R.string.call_mic_denied, Toast.LENGTH_LONG).show();
                    if (calls != null) calls.hangup();
                    finish();
                    return;
                }
                if (calls != null && calls.state() == CallManager.State.RINGING) calls.accept();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_call);

        calls = CallManager.get(this);
        if (calls.state() == CallManager.State.IDLE) { finish(); return; }
        pendingPeer = calls.peer();

        name = findViewById(R.id.callName);
        status = findViewById(R.id.callStatus);
        letter = findViewById(R.id.callAvatar);
        photo = findViewById(R.id.callPhoto);
        btnMute = findViewById(R.id.callMute);
        btnSpeaker = findViewById(R.id.callSpeaker);
        btnSpeakerIncoming = findViewById(R.id.callSpeakerIncoming);
        btnEnd = findViewById(R.id.callEnd);
        btnAccept = findViewById(R.id.callAccept);
        btnDecline = findViewById(R.id.callDecline);
        activeRow = findViewById(R.id.callActiveRow);
        incomingRow = findViewById(R.id.callIncomingRow);

        findViewById(R.id.callBack).setOnClickListener(v -> {
            calls.hangup();
            finish();
        });
        btnMute.setOnClickListener(v -> calls.toggleMute());
        btnSpeaker.setOnClickListener(v -> calls.toggleSpeaker());
        if (btnSpeakerIncoming != null) btnSpeakerIncoming.setOnClickListener(v -> calls.toggleSpeaker());
        btnEnd.setOnClickListener(v -> {
            calls.hangup();
            finish();
        });
        btnAccept.setOnClickListener(v -> acceptWithPermission());
        btnDecline.setOnClickListener(v -> {
            calls.decline();
            finish();
        });

        bindPeer();
        render();

        if (calls.state() == CallManager.State.RINGING
                && !hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO);
        }
        startTicker();
    }

    private boolean hasMicPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void acceptWithPermission() {
        if (!hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO);
            return;
        }
        calls.accept();
        render();
    }

    @Override
    protected void onStart() {
        super.onStart();
        calls.addListener(listener);
        render();
    }

    @Override
    protected void onStop() {
        super.onStop();
        calls.removeListener(listener);
        stopAllSound();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ticker.removeCallbacksAndMessages(null);
        soundHandler.removeCallbacksAndMessages(null);
        stopAllSound();
    }

    /** Photo, monogram and the display name of the other side. */
    private void bindPeer() {
        String peer = calls.peer();
        String shown = peer == null ? "" : peer;
        try {
            String titleCandidate = ChatStore.titleFor(peer);
            if (titleCandidate == null || titleCandidate.trim().isEmpty()) titleCandidate = peer;
            shown = XmppManager.displayName(titleCandidate);
            if (shown == null || shown.trim().isEmpty()) shown = XmppManager.displayName(peer);
        } catch (Throwable ignored) {}
        if (name != null) name.setText(shown);
        if (letter != null) {
            String mono = CommunityUi.monogram(shown);
            letter.setText(mono);
            letter.setTextSize(mono.codePointCount(0, mono.length()) >= 2 ? 40f : 52f);
        }
        boolean hasAvatar = false;
        if (photo != null && peer != null) {
            try { hasAvatar = AvatarStore.setImage(photo, this, peer); } catch (Exception ignored) {}
        }
        if (photo != null && letter != null) {
            if (hasAvatar) {
                photo.setVisibility(View.VISIBLE);
                letter.setVisibility(View.GONE);
            } else {
                photo.setVisibility(View.GONE);
                letter.setVisibility(View.VISIBLE);
            }
        }
    }

    private void render() {
        CallManager.State s = calls.state();
        boolean ringing = s == CallManager.State.RINGING;

        if (incomingRow != null) incomingRow.setVisibility(ringing ? View.VISIBLE : View.GONE);
        if (activeRow != null) activeRow.setVisibility(ringing ? View.GONE : View.VISIBLE);
        btnAccept.setVisibility(ringing ? View.VISIBLE : View.GONE);
        btnDecline.setVisibility(ringing ? View.VISIBLE : View.GONE);
        btnMute.setVisibility(ringing ? View.GONE : View.VISIBLE);
        btnSpeaker.setVisibility(ringing ? View.GONE : View.VISIBLE);
        btnEnd.setVisibility(ringing ? View.GONE : View.VISIBLE);

        btnMute.setImageResource(calls.muted() ? R.drawable.ic_mic_off : R.drawable.ic_mic);
        int spIcon = calls.speakerOn() ? R.drawable.ic_volume_on : R.drawable.ic_volume_off;
        btnSpeaker.setImageResource(spIcon);
        if (btnSpeakerIncoming != null) btnSpeakerIncoming.setImageResource(spIcon);

        status.setText(statusText(s));

        updateSound(s);

        if ((s == CallManager.State.ENDED || s == CallManager.State.FAILED) && !finishPending) {
            finishPending = true;
            ticker.postDelayed(() -> {
                if (!isFinishing()) finish();
            }, 1500L);
        }
    }

    private String statusText(CallManager.State s) {
        switch (s) {
            case DIALING: return getString(R.string.call_status_calling);
            case RINGING: return getString(R.string.call_status_incoming);
            case CONNECTING: return getString(R.string.call_status_connecting);
            case CONNECTED: return elapsed();
            case ENDED: return endText(calls.endReason(), false);
            case FAILED: return endText(calls.endReason(), true);
            default: return "";
        }
    }

    private String endText(String reason, boolean failed) {
        if (reason == null) reason = "";
        switch (reason) {
            case "declined": return getString(R.string.call_status_declined);
            case "busy": return getString(R.string.call_status_busy);
            case "no_answer": return getString(R.string.call_status_no_answer);
            case "missed": return getString(R.string.call_status_missed);
            case "network": return getString(R.string.call_status_failed);
            default: return getString(failed ? R.string.call_status_failed : R.string.call_status_ended);
        }
    }

    /** Duration like Telegram: mm:ss, then h:mm:ss after an hour. */
    private String elapsed() {
        long started = calls.connectedAt();
        long sec = started <= 0 ? 0 : Math.max(0, (System.currentTimeMillis() - started) / 1000);
        if (sec >= 3600) {
            return String.format(Locale.getDefault(), "%d:%02d:%02d", sec / 3600, (sec % 3600) / 60, sec % 60);
        }
        return String.format(Locale.getDefault(), "%02d:%02d", sec / 60, sec % 60);
    }

    private void updateSound(CallManager.State s) {
        if (s == CallManager.State.RINGING) {
            stopTones();
            startRingtone();
        } else if (s == CallManager.State.DIALING) {
            stopRingtone();
            startTones();
        } else {
            stopAllSound();
        }
    }

    private void startRingtone() {
        if (ringPlayer != null) return;
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            if (uri == null) uri = Uri.parse("android.resource://" + getPackageName() + "/" + R.raw.hydra_notify);
            ringPlayer = new MediaPlayer();
            ringPlayer.setDataSource(this, uri);
            ringPlayer.setAudioStreamType(AudioManager.STREAM_RING);
            ringPlayer.setLooping(true);
            ringPlayer.prepare();
            ringPlayer.start();
        } catch (Throwable t) {
            try { if (ringPlayer != null) ringPlayer.release(); } catch (Throwable ignored) {}
            ringPlayer = null;
        }
    }

    private void stopRingtone() {
        if (ringPlayer == null) return;
        try { ringPlayer.stop(); } catch (Throwable ignored) {}
        try { ringPlayer.release(); } catch (Throwable ignored) {}
        ringPlayer = null;
    }

    private void startTones() {
        if (toneGen != null) return;
        try {
            toneGen = new ToneGenerator(AudioManager.STREAM_VOICE_CALL, 100);
        } catch (Throwable t) {
            toneGen = null;
            return;
        }
        toneLoop = new Runnable() {
            @Override public void run() {
                if (toneGen == null || calls == null || calls.state() != CallManager.State.DIALING) return;
                try { toneGen.startTone(ToneGenerator.TONE_SUP_RINGTONE, 1500); } catch (Throwable ignored) {}
                soundHandler.postDelayed(this, 3000);
            }
        };
        soundHandler.post(toneLoop);
    }

    private void stopTones() {
        soundHandler.removeCallbacksAndMessages(null);
        if (toneLoop != null) { soundHandler.removeCallbacks(toneLoop); toneLoop = null; }
        if (toneGen != null) { try { toneGen.release(); } catch (Throwable ignored) {} toneGen = null; }
    }

    private void stopAllSound() {
        stopRingtone();
        stopTones();
    }

    private void startTicker() {
        ticker.post(new Runnable() {
            @Override public void run() {
                if (calls.state() == CallManager.State.CONNECTED && status != null) {
                    status.setText(elapsed());
                }
                ticker.postDelayed(this, 500L);
            }
        });
    }
}
