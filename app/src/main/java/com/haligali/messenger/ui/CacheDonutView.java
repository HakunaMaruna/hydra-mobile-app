package com.haligali.messenger.ui;

import androidx.annotation.Nullable;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import com.haligali.messenger.util.HgCache;

/** HG-style animated circular donut chart of cache usage. */
public class CacheDonutView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();
    private final int[] colors = {0xFF6C8CFF, 0xFFFF7AB6, 0xFF4FD1C5, 0xFFFFB454, 0xFFB083FF, 0xFF7C9C8C};
    private float progress = 0f;
    private float[] segments = new float[0];
    private int[] segColors = new int[0];
    private String centerText = "";
    private ValueAnimator anim;

    public CacheDonutView(Context ctx) { super(ctx); init(); }
    public CacheDonutView(Context ctx, AttributeSet a) { super(ctx, a); init(); }
    public CacheDonutView(Context ctx, AttributeSet a, int d) { super(ctx, a, d); init(); }

    private void init() {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        bg.setStyle(Paint.Style.STROKE);
        bg.setColor(0x22000000);
        text.setColor(Color.WHITE);
        text.setTextAlign(Paint.Align.CENTER);
    }

    /** segments in bytes; draws proportion. */
    public void setData(long[] values, int[] colors, @Nullable String centerText, long total) {
        this.segColors = colors != null ? colors : this.colors;
        this.centerText = centerText != null ? centerText : "";
        long sum = 0; for (long v : values) sum += Math.max(0, v);
        long denom = total > 0 ? total : sum;
        if (denom <= 0) denom = 1;
        float[] segs = new float[values.length];
        for (int i = 0; i < values.length; i++) segs[i] = Math.max(0, values[i]) / (float) denom;
        this.segments = segs;
        if (anim != null) anim.cancel();
        anim = ValueAnimator.ofFloat(0f, 1f);
        anim.setDuration(650);
        anim.addUpdateListener(a -> { progress = (float) a.getAnimatedValue(); invalidate(); });
        anim.start();
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        int w = getWidth(), h = getHeight();
        float size = Math.min(w, h);
        float stroke = size * 0.14f;
        float r = (size - stroke) / 2f;
        oval.set(w / 2f - r, h / 2f - r, w / 2f + r, h / 2f + r);
        paint.setStrokeWidth(stroke);
        bg.setStrokeWidth(stroke);
        c.drawArc(oval, 0, 360, false, bg);
        float start = -90f;
        for (int i = 0; i < segments.length; i++) {
            float sweep = segments[i] * 360f * progress;
            if (sweep <= 0f) continue;
            paint.setColor(segColors.length > 0 ? segColors[i % segColors.length] : colors[i % colors.length]);
            c.drawArc(oval, start, sweep, false, paint);
            start += segments[i] * 360f * progress;
        }
        text.setTextSize(size * 0.11f);
        text.setColor(Color.WHITE);
        c.drawText(centerText, w / 2f, h / 2f + text.getTextSize() / 3f, text);
    }
}
