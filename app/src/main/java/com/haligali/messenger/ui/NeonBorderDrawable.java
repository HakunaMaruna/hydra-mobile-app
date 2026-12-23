package com.haligali.messenger.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.drawable.Drawable;
import android.view.animation.LinearInterpolator;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

/**
 * Rounded sheet background with a slow neon light running around its rim.
 * Used for the island-style popups/menus; the fill matches hg_surface so the
 * content stays readable in both light and dark themes.
 */
public class NeonBorderDrawable extends Drawable {
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix sweepMatrix = new Matrix();
    private final RectF rect = new RectF();
    private final float radius;
    private final float strokeWidth;
    private final int[] colors;
    private SweepGradient shader;
    private ValueAnimator animator;
    private float phase = 0f;

    public NeonBorderDrawable(Context ctx) {
        radius = ctx.getResources().getDimension(R.dimen.hg_radius_island);
        strokeWidth = dp(ctx, 1.5f);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(com.haligali.messenger.util.ThemeColors.surface(ctx));

        int a = ContextCompat.getColor(ctx, R.color.hg_neon_a);
        int b = ContextCompat.getColor(ctx, R.color.hg_neon_b);
        int c = ContextCompat.getColor(ctx, R.color.hg_primary);
        colors = new int[]{
                Color.TRANSPARENT,
                withAlpha(a, 70),
                a,
                b,
                c,
                withAlpha(a, 60),
                Color.TRANSPARENT
        };

        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(strokeWidth);

        glow.setStyle(Paint.Style.STROKE);
        glow.setStrokeWidth(dp(ctx, 7f));
        glow.setAlpha(70);
    }

    private static int withAlpha(int color, int alpha) {
        return Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color));
    }

    private static float dp(Context ctx, float v) {
        return v * ctx.getResources().getDisplayMetrics().density;
    }

    @Override protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        float inset = strokeWidth;
        rect.set(bounds.left + inset, bounds.top + inset,
                bounds.right - inset, bounds.bottom - inset);
        shader = new SweepGradient(rect.centerX(), rect.centerY(), colors, null);
        rim.setShader(shader);
        glow.setShader(shader);
    }

    @Override public void draw(Canvas canvas) {
        if (rect.isEmpty()) return;
        canvas.drawRoundRect(rect, radius, radius, fill);
        if (shader != null) {
            sweepMatrix.setRotate(phase, rect.centerX(), rect.centerY());
            shader.setLocalMatrix(sweepMatrix);
        }
        canvas.drawRoundRect(rect, radius, radius, glow);
        canvas.drawRoundRect(rect, radius, radius, rim);
    }

    private void start() {
        if (animator != null) return;
        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(4200L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidateSelf();
        });
        animator.start();
    }

    private void stop() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override public boolean setVisible(boolean visible, boolean restart) {
        boolean changed = super.setVisible(visible, restart);
        if (visible) start(); else stop();
        return changed;
    }

    @Override public void setAlpha(int alpha) { fill.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter colorFilter) { fill.setColorFilter(colorFilter); }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
}
