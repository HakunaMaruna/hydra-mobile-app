package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

import java.io.File;

/** Tiny singleton voice/file audio player used by chat bubbles. */
public final class VoicePlayer {
    public interface Listener {
        void onProgress(String id, int ms, int durationMs, boolean playing);
        void onDone(String id);
        default void onError(String id, String message) {}
    }

    private static final VoicePlayer I = new VoicePlayer();
    @NonNull public static VoicePlayer get() { return I; }

    private MediaPlayer mp;
    private String currentId;
    private float speed = 1f;
    private boolean muted = false;
    private Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            MediaPlayer p = mp;
            if (p == null || currentId == null) return;
            try {
                if (p.isPlaying()) {
                    if (listener != null) listener.onProgress(currentId, p.getCurrentPosition(), p.getDuration(), true);
                    ui.postDelayed(this, 60);
                }
            } catch (Throwable ignored) {}
        }
    };

    private VoicePlayer() {}

    public synchronized void setListener(@NonNull Listener l) { this.listener = l; }
    @NonNull public synchronized String currentId() { return currentId; }
    public synchronized boolean isPlaying(@Nullable String id) { return id != null && id.equals(currentId) && mp != null && mp.isPlaying(); }
    public synchronized float speed() { return speed; }
    public synchronized void setMuted(boolean m) { muted = m; applyVolume(); }

    private void applyVolume() {
        try { if (mp != null) mp.setVolume(muted ? 0f : 1f, muted ? 0f : 1f); } catch (Throwable ignored) {}
    }

    public synchronized void toggle(@Nullable String id, @NonNull String path, @NonNull Listener l) {
        this.listener = l;
        if (id != null && id.equals(currentId) && mp != null) {
            try {
                if (mp.isPlaying()) { mp.pause(); if (listener != null) listener.onProgress(id, mp.getCurrentPosition(), mp.getDuration(), false); }
                else { applySpeed(); applyVolume(); mp.start(); ui.post(tick); }
            } catch (Throwable t) {
                stop();
                if (listener != null) listener.onError(id, String.valueOf(t.getMessage()));
            }
            return;
        }
        play(id, path, l);
    }

    public synchronized void play(@NonNull String id, @Nullable String path, @NonNull Listener l) {
        stop();
        this.listener = l;
        if (path == null) {
            if (listener != null) listener.onError(id, "no path");
            return;
        }
        try {
            File f = new File(path);
            if (!f.exists()) {
                if (listener != null) listener.onError(id, "file missing");
                return;
            }
            MediaPlayer p = new MediaPlayer();
            p.setDataSource(f.getAbsolutePath());
            p.prepare();
            p.setOnCompletionListener(mp1 -> {
                if (listener != null) listener.onDone(id);
                stop();
            });
            currentId = id;
            mp = p;
            applySpeed();
            applyVolume();
            p.start();
            ui.post(tick);
        } catch (Throwable t) {
            stop();
            if (listener != null) listener.onError(id, String.valueOf(t.getMessage()));
        }
    }

    public synchronized void seekTo(@Nullable String id, float fraction) {
        if (id == null || !id.equals(currentId) || mp == null) return;
        try {
            int dur = mp.getDuration();
            mp.seekTo((int) (Math.max(0f, Math.min(1f, fraction)) * dur));
            if (listener != null) listener.onProgress(id, mp.getCurrentPosition(), dur, mp.isPlaying());
        } catch (Throwable ignored) {}
    }

    public synchronized void cycleSpeed(@Nullable String id) {
        if (speed == 1f) speed = 1.5f; else if (speed == 1.5f) speed = 2f; else speed = 1f;
        if (id != null && id.equals(currentId)) applySpeed();
    }

    private void applySpeed() {
        try {
            if (mp != null && android.os.Build.VERSION.SDK_INT >= 23) {
                android.media.PlaybackParams pp = mp.getPlaybackParams();
                pp.setSpeed(speed);
                mp.setPlaybackParams(pp);
            }
        } catch (Throwable ignored) {}
    }

    public synchronized void stop() {
        ui.removeCallbacks(tick);
        if (mp != null) {
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
        mp = null;
        currentId = null;
    }
}
