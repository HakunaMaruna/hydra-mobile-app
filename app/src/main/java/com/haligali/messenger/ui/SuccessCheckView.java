package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.animation.ValueAnimator;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import com.haligali.messenger.R;

/**
 * Centered confirmation shown after an invitation is accepted: a green ring and a
 * check mark that draw themselves stroke by stroke.
 *
 * Deliberately cheap: one full-screen but mostly transparent view, one
 * ValueAnimator, plain Canvas drawing and no bitmaps or blur, then it removes
 * itself. Nothing stays allocated after the animation.
 */
public class SuccessCheckView extends View {
    private static final long RING_MS = 260;
    private static final long CHECK_MS = 320;
    private static final long HOLD_MS = 700;
    private static final long TOTAL_MS = RING_MS + CHECK_MS;

    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint checkPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path ringPath = new Path();
    private final Path checkPath = new Path();
    private final Path segment = new Path();
    private final PathMeasure measure = new PathMeasure();
    private final RectF ringBounds = new RectF();

    private float ringProgress;
    private float checkProgress;
    private float checkLength;

    public SuccessCheckView(Context context) {
        super(context);
        int green = context.getResources().getColor(R.color.hg_success);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setColor(green);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        checkPaint.setStyle(Paint.Style.STROKE);
        checkPaint.setColor(green);
        checkPaint.setStrokeCap(Paint.Cap.ROUND);
        checkPaint.setStrokeJoin(Paint.Join.ROUND);
        haloPaint.setStyle(Paint.Style.FILL);
        haloPaint.setColor((green & 0x00FFFFFF) | 0x1F000000);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float cx = w / 2f;
        float cy = h / 2f;
        float radius = Math.min(w, h) * 0.36f;

        ringPaint.setStrokeWidth(radius * 0.13f);
        checkPaint.setStrokeWidth(radius * 0.16f);

        ringBounds.set(cx - radius, cy - radius, cx + radius, cy + radius);
        ringPath.reset();
        ringPath.addArc(ringBounds, -90f, 360f);

        checkPath.reset();
        checkPath.moveTo(cx - radius * 0.44f, cy + radius * 0.03f);
        checkPath.lineTo(cx - radius * 0.10f, cy + radius * 0.34f);
        checkPath.lineTo(cx + radius * 0.46f, cy - radius * 0.36f);
        measure.setPath(checkPath, false);
        checkLength = measure.getLength();
        measure.setPath(ringPath, false);
    }

    @Override protected void onDraw(Canvas canvas) {
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        float radius = Math.min(getWidth(), getHeight()) * 0.36f;
        canvas.drawCircle(cx, cy, radius * 1.2f, haloPaint);

        if (ringProgress > 0f) {
            measure.setPath(ringPath, false);
            segment.reset();
            measure.getSegment(0f, measure.getLength() * ringProgress, segment, true);
            canvas.drawPath(segment, ringPaint);
        }
        if (checkProgress > 0f) {
            measure.setPath(checkPath, false);
            segment.reset();
            measure.getSegment(0f, checkLength * checkProgress, segment, true);
            canvas.drawPath(segment, checkPaint);
        }
    }

    private void setProgress(float ring, float check) {
        ringProgress = ring;
        checkProgress = check;
        invalidate();
    }

    /** Shows the confirmation over the whole activity and removes itself when done. */
    public static void show(@Nullable Activity activity) {
        if (activity == null || activity.isFinishing()) return;
        final ViewGroup root = activity.findViewById(android.R.id.content);
        if (root == null) return;

        final FrameLayout layer = new FrameLayout(activity);
        layer.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        layer.setClickable(true); // swallow taps while it is on screen

        final SuccessCheckView view = new SuccessCheckView(activity);
        int size = (int) (activity.getResources().getDisplayMetrics().density * 190);
        layer.addView(view, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        layer.setAlpha(0f);
        root.addView(layer);

        ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(TOTAL_MS);
        animator.setInterpolator(new DecelerateInterpolator(1.4f));
        animator.addUpdateListener(a -> {
            float t = a.getAnimatedFraction();
            view.setProgress(Math.min(1f, t / 0.5f), Math.max(0f, (t - 0.32f) / 0.68f));
        });
        animator.start();
        layer.animate().alpha(1f).setDuration(120).start();

        view.postDelayed(() -> layer.animate().alpha(0f).setDuration(200)
                .withEndAction(() -> {
                    try { root.removeView(layer); } catch (Throwable ignored) {}
                })
                .start(), TOTAL_MS + HOLD_MS);
    }
}
