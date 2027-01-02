package com.haligali.messenger.ui;

import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.haligali.messenger.R;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.data.ChatStore;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.UiHaptics;

import java.util.Locale;

/**
 * Fullscreen video player (tap target for inline videos): sound on,
 * seek and ±10s controls in the app's glass-island style, double-tap toggles
 * a ❤️ reaction on the message, long-press returns to the chat with the
 * message menu open.
 */
public class VideoViewerActivity extends BaseActivity {
    public static final String EXTRA_URI = "videoUri";
    public static final String EXTRA_PATH = "videoPath";
    public static final String EXTRA_PEER = "peer";
    public static final String EXTRA_MSG_ID = "msgId";

    private static final int SEEK_MAX = 1000;
    private static final int SEEK_STEP_MS = 10_000;
    private static final long HIDE_DELAY_MS = 4_000L;
    private static final long PROGRESS_TICK_MS = 500L;

    private VideoView player;
    private View controls;
    private ImageButton playPauseButton;
    private SeekBar seekBar;
    private TextView positionLabel;
    private TextView durationLabel;
    private TextView heartOverlay;
    private String peer;
    private String msgId;

    private boolean prepared;
    private boolean controlsVisible = true;
    private boolean isSeeking;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final Runnable hideControlsRunnable = new Runnable() {
        @Override public void run() {
            if (player != null && player.isPlaying()) hideControls();
        }
    };

    private final Runnable progressRunnable = new Runnable() {
        @Override public void run() {
            updateProgress();
            handler.postDelayed(this, PROGRESS_TICK_MS);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_video_viewer);
        try {
            getWindow().setStatusBarColor(Color.TRANSPARENT);
            getWindow().setNavigationBarColor(Color.TRANSPARENT);
        } catch (Throwable ignored) {}
        hideBars();

        player = findViewById(R.id.videoPlayer);
        controls = findViewById(R.id.videoChrome);
        playPauseButton = findViewById(R.id.videoPlayPause);
        seekBar = findViewById(R.id.videoSeek);
        positionLabel = findViewById(R.id.videoPosition);
        durationLabel = findViewById(R.id.videoDuration);
        heartOverlay = findViewById(R.id.heartOverlay);
        peer = getIntent() != null ? getIntent().getStringExtra(EXTRA_PEER) : null;
        msgId = getIntent() != null ? getIntent().getStringExtra(EXTRA_MSG_ID) : null;
        String path = getIntent() != null ? getIntent().getStringExtra(EXTRA_PATH) : null;
        String uri = getIntent() != null ? getIntent().getStringExtra(EXTRA_URI) : null;
        if ((path == null || path.isEmpty()) && (uri == null || uri.isEmpty())) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        setupControls();
        setupControlsInsets();

        player.setOnPreparedListener(mp -> {
            prepared = true;
            int dur = mp.getDuration();
            durationLabel.setText(formatTime(dur));
            if (dur > 0) seekBar.setMax(SEEK_MAX);
            player.start();
            setPlayPauseIcon(true);
            showControls(HIDE_DELAY_MS);
            handler.removeCallbacks(progressRunnable);
            handler.post(progressRunnable);
        });
        player.setOnCompletionListener(mp -> {
            setPlayPauseIcon(false);
            showControls(0);
            updateProgress();
        });
        player.setOnErrorListener((mp, what, extra) -> {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
            finish();
            return true;
        });

        final android.view.GestureDetector gestures = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        toggleLike();
                        return true;
                    }
                    @Override public boolean onSingleTapConfirmed(android.view.MotionEvent e) {
                        if (controlsVisible) hideControls();
                        else showControls(HIDE_DELAY_MS);
                        hideBars();
                        return true;
                    }
                    @Override public void onLongPress(android.view.MotionEvent e) {
                        UiHaptics.longPress(player);
                        if (peer != null && msgId != null) {
                            MessageAdapter.requestMenuOnReturn(peer, msgId);
                        }
                        finish();
                    }
                });
        player.setOnTouchListener((v, event) -> {
            gestures.onTouchEvent(event);
            return true;
        });

        try {
            if (path != null && !path.isEmpty()) player.setVideoPath(path);
            else player.setVideoURI(Uri.parse(uri));
        } catch (Throwable t) {
            Toast.makeText(this, R.string.download_failed, Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        player.requestFocus();
    }

    private void setupControls() {
        View close = findViewById(R.id.videoClose);
        if (close != null) close.setOnClickListener(v -> finish());
        ImageButton rewind = findViewById(R.id.videoRewind);
        if (rewind != null) rewind.setOnClickListener(v -> seekBy(-SEEK_STEP_MS));
        ImageButton forward = findViewById(R.id.videoForward);
        if (forward != null) forward.setOnClickListener(v -> seekBy(SEEK_STEP_MS));
        if (playPauseButton != null) playPauseButton.setOnClickListener(v -> togglePlayback());
        if (seekBar != null) {
            seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                    if (!fromUser || !prepared || player == null) return;
                    int dur = player.getDuration();
                    if (dur > 0) positionLabel.setText(formatTime((int) ((long) dur * progress / SEEK_MAX)));
                }

                @Override public void onStartTrackingTouch(SeekBar sb) {
                    isSeeking = true;
                    showControls(0);
                }

                @Override public void onStopTrackingTouch(SeekBar sb) {
                    isSeeking = false;
                    if (prepared && player != null) {
                        int dur = player.getDuration();
                        if (dur > 0) {
                            int target = (int) ((long) dur * sb.getProgress() / SEEK_MAX);
                            player.seekTo(target);
                            positionLabel.setText(formatTime(target));
                        }
                    }
                    showControls(3_000L);
                }
            });
        }
    }

    /** Keep the controls clear of notches and navigation/status insets. */
    private void setupControlsInsets() {
        View chrome = findViewById(R.id.videoChrome);
        View bottomBar = findViewById(R.id.videoBottomBar);
        View close = findViewById(R.id.videoClose);
        if (chrome == null || bottomBar == null || close == null) return;
        final int baseStart = bottomBar.getPaddingStart();
        final int baseEnd = bottomBar.getPaddingEnd();
        final int baseTop = bottomBar.getPaddingTop();
        final int baseBottom = bottomBar.getPaddingBottom();
        final int closeBaseMargin = dp(12);
        ViewCompat.setOnApplyWindowInsetsListener(chrome, (v, insets) -> {
            Insets safe = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            bottomBar.setPadding(baseStart + safe.left, baseTop,
                    baseEnd + safe.right, baseBottom + safe.bottom);
            ViewGroup.LayoutParams raw = close.getLayoutParams();
            if (raw instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) raw;
                int left = closeBaseMargin + safe.left;
                int top = closeBaseMargin + safe.top;
                if (lp.leftMargin != left || lp.topMargin != top) {
                    lp.leftMargin = left;
                    lp.topMargin = top;
                    close.setLayoutParams(lp);
                }
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(chrome);
    }

    private void togglePlayback() {
        if (player == null || !prepared) return;
        if (player.isPlaying()) {
            player.pause();
            setPlayPauseIcon(false);
            showControls(0);
        } else {
            player.start();
            setPlayPauseIcon(true);
            showControls(HIDE_DELAY_MS);
        }
    }

    private void setPlayPauseIcon(boolean playing) {
        if (playPauseButton == null) return;
        playPauseButton.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
        playPauseButton.setContentDescription(getString(playing ? R.string.pause : R.string.play));
    }

    private void seekBy(int deltaMs) {
        if (player == null || !prepared) return;
        int dur = player.getDuration();
        if (dur <= 0) return;
        int target = Math.max(0, Math.min(dur, player.getCurrentPosition() + deltaMs));
        player.seekTo(target);
        if (positionLabel != null) positionLabel.setText(formatTime(target));
        if (seekBar != null) seekBar.setProgress((int) ((long) target * SEEK_MAX / dur));
        showControls(3_000L);
    }

    private void updateProgress() {
        if (player == null || !prepared) return;
        int dur = player.getDuration();
        if (dur <= 0) return;
        int pos = Math.max(0, Math.min(dur, player.getCurrentPosition()));
        if (durationLabel != null) durationLabel.setText(formatTime(dur));
        if (!isSeeking) {
            if (positionLabel != null) positionLabel.setText(formatTime(pos));
            if (seekBar != null) seekBar.setProgress((int) ((long) pos * SEEK_MAX / dur));
        }
    }

    private void showControls(long autoHideMs) {
        controlsVisible = true;
        handler.removeCallbacks(hideControlsRunnable);
        if (controls != null) {
            controls.animate().cancel();
            controls.setVisibility(View.VISIBLE);
            if (controls.getAlpha() < 1f) {
                controls.animate().alpha(1f).setDuration(160L).start();
            }
        }
        if (autoHideMs > 0 && player != null && player.isPlaying()) {
            handler.postDelayed(hideControlsRunnable, autoHideMs);
        }
    }

    private void hideControls() {
        if (!controlsVisible) return;
        controlsVisible = false;
        handler.removeCallbacks(hideControlsRunnable);
        if (controls == null) return;
        controls.animate().cancel();
        controls.animate().alpha(0f).setDuration(180L).withEndAction(() -> {
            if (!controlsVisible && controls != null) controls.setVisibility(View.INVISIBLE);
        }).start();
    }

    private static String formatTime(int ms) {
        int totalSeconds = Math.max(0, ms) / 1000;
        int hours = totalSeconds / 3600;
        int minutes = (totalSeconds % 3600) / 60;
        int seconds = totalSeconds % 60;
        if (hours > 0) return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void hideBars() {
        try {
            WindowInsetsControllerCompat controller =
                    WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
            controller.hide(WindowInsetsCompat.Type.systemBars());
            controller.setSystemBarsBehavior(
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        } catch (Throwable ignored) {}
    }

    private void toggleLike() {
        if (peer == null || msgId == null) return;
        final String current;
        try {
            Msg m = ChatStore.getMessage(peer, msgId);
            current = m != null && m.myReaction != null ? m.myReaction : "";
        } catch (Throwable ignored) {
            return;
        }
        final String quick = com.haligali.messenger.util.ReactionPrefs.getQuickReaction(this);
        final boolean liked = !quick.equals(current);
        final String neu = liked ? quick : "";
        new Thread(() -> {
            try { XmppManager.get(this).setMyReaction(peer, msgId, neu); }
            catch (Throwable ignored) {}
        }, "video-like").start();
        if (liked && ReactionManager.REACTION_HEART.equals(quick) && heartOverlay != null) {
            heartOverlay.animate().cancel();
            heartOverlay.setVisibility(View.VISIBLE);
            heartOverlay.setScaleX(0.5f);
            heartOverlay.setScaleY(0.5f);
            heartOverlay.setAlpha(1f);
            heartOverlay.animate()
                    .scaleX(1.15f).scaleY(1.15f).alpha(0f)
                    .setDuration(650)
                    .withEndAction(() -> heartOverlay.setVisibility(View.GONE))
                    .start();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        handler.removeCallbacks(hideControlsRunnable);
        try {
            if (player != null && player.isPlaying()) {
                player.pause();
                setPlayPauseIcon(false);
            }
        } catch (Throwable ignored) {}
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        try { if (player != null) player.stopPlayback(); } catch (Throwable ignored) {}
        super.onDestroy();
    }
}
