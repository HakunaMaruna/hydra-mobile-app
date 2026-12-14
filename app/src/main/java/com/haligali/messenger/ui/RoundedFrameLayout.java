package com.haligali.messenger.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.widget.FrameLayout;

/**
 * FrameLayout that clips ALL of its children (poster image and the video
 * TextureView) to a rounded rect in {@link #dispatchDraw}, via a canvas
 * path. This is the bulletproof clipping model: {@code clipToOutline} is
 * ignored through software layers (message bubbles are software-layered
 * for their gradient), and a SurfaceView's content is never clipped by the
 * view hierarchy at all — but a canvas path clip in dispatchDraw works in
 * both hardware and software rendering, for every child kind. Radius 0
 * means passthrough (no clip), matching the layout default.
 */
public class RoundedFrameLayout extends FrameLayout {

    private final Path clipPath = new Path();
    private final RectF rect = new RectF();
    private float clipRadiusPx = 0f;

    public RoundedFrameLayout(Context context) {
        super(context);
    }

    public RoundedFrameLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public RoundedFrameLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setClipRadiusPx(float radiusPx) {
        if (clipRadiusPx == radiusPx) return;
        clipRadiusPx = radiusPx;
        invalidate();
    }

    public float getClipRadiusPx() {
        return clipRadiusPx;
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (clipRadiusPx <= 0.5f || w <= 0 || h <= 0) {
            super.dispatchDraw(canvas);
            return;
        }
        rect.set(0f, 0f, w, h);
        clipPath.reset();
        clipPath.addRoundRect(rect, clipRadiusPx, clipRadiusPx, Path.Direction.CW);
        int save = canvas.save();
        canvas.clipPath(clipPath);
        super.dispatchDraw(canvas);
        canvas.restoreToCount(save);
    }
}
