package com.haligali.messenger.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

/**
 * Three dots that rise in a smooth wave, like the typing indicator in
 * Telegram and Discord. No blinking: each dot lifts, grows and brightens
 * as it passes the wave, then settles back.
 */
public class TypingDotsView extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private ValueAnimator animator;
    private float phase = 0f;

    public TypingDotsView(Context c) { super(c); init(); }
    public TypingDotsView(Context c, AttributeSet a) { super(c, a); init(); }
    public TypingDotsView(Context c, AttributeSet a, int d) { super(c, a, d); init(); }

    private void init() {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFFFFFFF);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setDotColor(int color) {
        paint.setColor(color);
        invalidate();
    }

    public void start() {
        if (animator != null && animator.isRunning()) return;
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1050L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    public void stop() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        phase = 0f;
        invalidate();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility != VISIBLE) {
            if (animator != null) animator.pause();
        } else if (animator != null && animator.isPaused()) {
            animator.resume();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        stop();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float density = getResources().getDisplayMetrics().density;
        float radius = 2.1f * density;
        float travel = 2.6f * density;
        float gap = 5.6f * density;
        float cy = getHeight() * 0.62f;
        float total = gap * 2f;
        float startX = (getWidth() - total) * 0.5f;

        for (int i = 0; i < 3; i++) {
            // Stagger each dot by a third of the cycle so the wave rolls left to right.
            float t = (phase + i * 0.18f) % 1f;
            float bump = (float) Math.max(0d, Math.sin(Math.PI * 2d * t));
            float cx = startX + gap * i;
            float y = cy - travel * bump;
            float r = radius * (0.82f + 0.30f * bump);
            paint.setAlpha(Math.round(255 * (0.42f + 0.58f * bump)));
            canvas.drawCircle(cx, y, r, paint);
        }
    }
}
