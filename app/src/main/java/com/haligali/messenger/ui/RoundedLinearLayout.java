package com.haligali.messenger.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.widget.LinearLayout;

/**
 * Vertical/horizontal LinearLayout that clips all children to one rounded rect.
 * Used for photo albums: inner photo edges stay square and seamless, while only
 * the four outer corners of the whole mosaic are rounded. A canvas clip in
 * dispatchDraw works even inside software-layered message bubbles, where
 * clipToOutline is ignored.
 */
public class RoundedLinearLayout extends LinearLayout {

    private final Path clipPath = new Path();
    private final RectF rect = new RectF();
    private float clipRadiusPx = 0f;

    public RoundedLinearLayout(Context context) {
        super(context);
    }

    public RoundedLinearLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public RoundedLinearLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setClipRadiusPx(float radiusPx) {
        if (clipRadiusPx == radiusPx) return;
        clipRadiusPx = radiusPx;
        invalidate();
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
