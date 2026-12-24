package com.haligali.messenger.ui;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Build;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

/** A rounded chat bubble with a smooth tail on the sender side. */
public final class BubbleDrawable extends Drawable {
    private final boolean outgoing;
    private final int startColor;
    private final int endColor;
    private final int strokeColor;
    private final float radiusPx;
    private final float tailPx;
    private final float strokePx;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private Rect boundsPx = new Rect();

    public BubbleDrawable(android.content.Context ctx, boolean outgoing, int startColor, int endColor) {
        // Своя обводка для каждого типа пузыря: светлая у входящего и тёмно-зелёная
        // у исходящего, чтобы градиент не обрывался серой каймой.
        this(ctx, outgoing, startColor, endColor,
                ContextCompat.getColor(ctx, outgoing ? R.color.hg_bubble_out_stroke : R.color.hg_bubble_in_stroke));
    }

    public BubbleDrawable(android.content.Context ctx, boolean outgoing, int startColor, int endColor, int strokeColor) {
        this.outgoing = outgoing;
        this.startColor = startColor;
        this.endColor = endColor;
        this.strokeColor = strokeColor;
        float d = ctx.getResources().getDisplayMetrics().density;
        this.radiusPx = 14f * d;
        this.tailPx = 8f * d;
        this.strokePx = 1f * d;
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeWidth(strokePx);
        strokePaint.setColor(strokeColor);
        strokePaint.setAntiAlias(true);
    }

    @Override
    protected void onBoundsChange(Rect bounds) {
        super.onBoundsChange(bounds);
        boundsPx = new Rect(bounds);
        rebuild();
    }

    private void rebuild() {
        path.reset();
        float w = boundsPx.width();
        float h = boundsPx.height();
        if (w <= 0 || h <= 0) return;
        float r = Math.min(radiusPx, Math.min(w * 0.4f, h * 0.4f));
        float t = Math.min(tailPx, w * 0.2f);
        // Incoming tail on the left.
        path.moveTo(t + r, 0f);
        path.lineTo(w - r, 0f);
        path.quadTo(w, 0f, w, r);
        path.lineTo(w, h - r);
        path.quadTo(w, h, w - r, h);
        path.lineTo(t + r, h);
        path.cubicTo(t, h, 0f, h, 0f, h - t);
        path.cubicTo(0f, h - t, t, h - t, t, h - 2f * t);
        path.lineTo(t, r);
        path.quadTo(t, 0f, t + r, 0f);
        path.close();

        if (outgoing) {
            Matrix m = new Matrix();
            m.setScale(-1f, 1f);
            m.postTranslate(w, 0f);
            path.transform(m);
        }

        // Диагональный градиент из двух оттенков: переход виден даже на коротких
        // однострочных пузырях, а не только на высоких сообщениях.
        fillPaint.setShader(new LinearGradient(0f, 0f, w, h, startColor, endColor, Shader.TileMode.CLAMP));
    }

    @Override
    public void draw(Canvas canvas) {
        if (boundsPx.width() <= 0 || boundsPx.height() <= 0) return;
        canvas.drawPath(path, fillPaint);
        canvas.drawPath(path, strokePaint);
    }

    @Override
    public void setAlpha(int alpha) {
        fillPaint.setAlpha(alpha);
        strokePaint.setAlpha(alpha);
    }

    @Override
    public void setColorFilter(android.graphics.ColorFilter cf) {
        fillPaint.setColorFilter(cf);
        strokePaint.setColorFilter(cf);
    }

    @Override
    public int getOpacity() { return PixelFormat.TRANSLUCENT; }

    @Override
    public void getOutline(Outline outline) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try { outline.setConvexPath(path); } catch (Throwable ignored) {}
        }
    }
}
