package com.haligali.messenger.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;

import androidx.appcompat.widget.AppCompatImageView;

/**
 * ImageView that rounds its own corners in {@link #onDraw(Canvas)}.
 *
 * <p>{@code clipToOutline} is ignored when the view is rendered through a
 * software layer, and message bubbles are software-layered for their gradient
 * and tail. A photo inside such a bubble therefore stayed square no matter
 * what outline was attached to it. Clipping the canvas here works in both
 * hardware and software rendering, so the corners are round everywhere.</p>
 */
public class RoundImageView extends AppCompatImageView {

    private final Path clipPath = new Path();
    private final RectF rect = new RectF();
    private float cornerRadiusPx = 0f;

    public RoundImageView(Context context) {
        this(context, null);
    }

    public RoundImageView(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public RoundImageView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setCornerRadiusPx(float radiusPx) {
        if (cornerRadiusPx == this.cornerRadiusPx) return;
        this.cornerRadiusPx = radiusPx;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (cornerRadiusPx <= 0.5f || w <= 0 || h <= 0) {
            super.onDraw(canvas);
            return;
        }
        rect.set(0f, 0f, w, h);
        clipPath.reset();
        clipPath.addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW);
        int save = canvas.save();
        canvas.clipPath(clipPath);
        super.onDraw(canvas);
        canvas.restoreToCount(save);
    }
}
