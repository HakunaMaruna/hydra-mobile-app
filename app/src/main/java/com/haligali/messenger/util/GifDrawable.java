package com.haligali.messenger.util;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Movie;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.drawable.Animatable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Lightweight animated GIF drawable for avatars (Telegram-style animated profile
 * photos). Uses {@link Movie} so it works on every supported API level without
 * extra dependencies. Frames are center-cropped into the view bounds; callers
 * keep the existing circular clip/outline on the ImageView.
 */
public final class GifDrawable extends Drawable implements Animatable {
    private final Movie movie;
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running || !isVisible()) return;
            invalidateSelf();
            handler.postDelayed(this, 40L);
        }
    };
    private boolean running;
    private long startedAt;
    private int alpha = 255;
    @Nullable private ColorFilter colorFilter;

    public GifDrawable(@NonNull byte[] bytes) {
        this.movie = Movie.decodeByteArray(bytes, 0, bytes.length);
        if (movie == null) throw new IllegalArgumentException("not a gif");
    }

    @Override public int getIntrinsicWidth() { return movie.width(); }
    @Override public int getIntrinsicHeight() { return movie.height(); }

    @Override public void draw(@NonNull Canvas canvas) {
        if (movie == null) return;
        android.graphics.Rect b = getBounds();
        int mw = Math.max(1, movie.width());
        int mh = Math.max(1, movie.height());
        float scale = Math.max((float) b.width() / mw, (float) b.height() / mh);
        float w = mw * scale;
        float h = mh * scale;
        float dx = b.left + (b.width() - w) / 2f;
        float dy = b.top + (b.height() - h) / 2f;
        int duration = movie.duration();
        if (duration <= 0) duration = 1000;
        int t = running ? (int) ((SystemClock.uptimeMillis() - startedAt) % duration) : 0;
        movie.setTime(t);
        paint.setAlpha(alpha);
        paint.setColorFilter(colorFilter);
        int save = canvas.save();
        canvas.translate(dx, dy);
        canvas.scale(scale, scale);
        movie.draw(canvas, 0f, 0f, paint);
        canvas.restoreToCount(save);
    }

    @Override public void setAlpha(int a) {
        alpha = Math.max(0, Math.min(255, a));
        invalidateSelf();
    }
    @Override public void setColorFilter(@Nullable ColorFilter cf) {
        colorFilter = cf;
        invalidateSelf();
    }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }

    @Override public void start() {
        if (running) return;
        running = true;
        startedAt = SystemClock.uptimeMillis();
        handler.post(tick);
    }

    @Override public void stop() {
        running = false;
        handler.removeCallbacks(tick);
    }

    @Override public boolean isRunning() { return running; }

    @Override public boolean setVisible(boolean visible, boolean restart) {
        boolean changed = super.setVisible(visible, restart);
        if (visible) start(); else stop();
        return changed;
    }
}
