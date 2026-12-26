package com.haligali.messenger.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * Square avatar crop canvas with drag + pinch zoom. The visible square is the
 * result (Telegram-style "choose the area of the photo"), dimmed outside.
 */
public final class AvatarCropView extends View {
    private Bitmap bitmap;
    private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint dimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path dimPath = new Path();
    private final RectF cropRect = new RectF();

    private float baseScale = 1f;
    private float zoom = 1f;
    private float tx, ty;
    private float lastX, lastY;
    private float downX, downY;
    private float startDist;
    private float startZoom;
    private boolean initialized;

    public AvatarCropView(Context context) {
        super(context);
        dimPaint.setColor(0xB3000000);
        borderPaint.setColor(Color.WHITE);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(dp(2));
        gridPaint.setColor(0x66FFFFFF);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(dp(1));
        circlePaint.setColor(0xCCFFFFFF);
        circlePaint.setStyle(Paint.Style.STROKE);
        circlePaint.setStrokeWidth(dp(2));
        setBackgroundColor(Color.BLACK);
    }

    private float dp(float v) { return v * getResources().getDisplayMetrics().density; }

    public void setBitmap(@Nullable Bitmap b) {
        bitmap = b;
        initialized = false;
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        initialized = false;
    }

    private void ensureInit() {
        if (initialized || bitmap == null || getWidth() == 0 || getHeight() == 0) return;
        float side = Math.min(getWidth(), getHeight()) - dp(32);
        cropRect.set((getWidth() - side) / 2f, (getHeight() - side) / 2f,
                (getWidth() + side) / 2f, (getHeight() + side) / 2f);
        baseScale = Math.max(cropRect.width() / bitmap.getWidth(), cropRect.height() / bitmap.getHeight());
        zoom = 1f;
        tx = cropRect.centerX() - bitmap.getWidth() * baseScale / 2f;
        ty = cropRect.centerY() - bitmap.getHeight() * baseScale / 2f;
        clamp();
        initialized = true;
    }

    private float scale() { return baseScale * zoom; }

    private void clamp() {
        if (bitmap == null || cropRect.isEmpty()) return;
        float s = scale();
        float w = bitmap.getWidth() * s;
        float h = bitmap.getHeight() * s;
        // Keep the crop square fully covered by the bitmap.
        if (tx > cropRect.left) tx = cropRect.left;
        if (tx + w < cropRect.right) tx = cropRect.right - w;
        if (ty > cropRect.top) ty = cropRect.top;
        if (ty + h < cropRect.bottom) ty = cropRect.bottom - h;
    }

    @Override protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        ensureInit();
        if (bitmap == null) return;
        canvas.save();
        canvas.translate(tx, ty);
        canvas.scale(scale(), scale());
        canvas.drawBitmap(bitmap, 0, 0, bmpPaint);
        canvas.restore();

        // Dim everything outside the crop square using an even-odd path.
        dimPath.reset();
        dimPath.setFillType(Path.FillType.EVEN_ODD);
        dimPath.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
        dimPath.addRect(cropRect, Path.Direction.CCW);
        canvas.drawPath(dimPath, dimPaint);

        canvas.drawRect(cropRect, borderPaint);
        // Круглая рамка — превью того, как аватар будет выглядеть в чате/профиле (как в Telegram).
        canvas.drawCircle(cropRect.centerX(), cropRect.centerY(), cropRect.width() / 2f, circlePaint);
        // Subtle rule-of-thirds grid for framing.
        for (int i = 1; i <= 2; i++) {
            float x = cropRect.left + cropRect.width() * i / 3f;
            float y = cropRect.top + cropRect.height() * i / 3f;
            canvas.drawLine(x, cropRect.top, x, cropRect.bottom, gridPaint);
            canvas.drawLine(cropRect.left, y, cropRect.right, y, gridPaint);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        ensureInit();
        if (bitmap == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                lastX = e.getX();
                lastY = e.getY();
                downX = lastX;
                downY = lastY;
                startDist = 0f;
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() >= 2) {
                    startDist = dist(e, 0, 1);
                    startZoom = zoom;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (e.getPointerCount() >= 2 && startDist > 0f) {
                    float d = dist(e, 0, 1);
                    float newZoom = startZoom * (d / startDist);
                    float minZoom = 1f;
                    float maxZoom = 6f;
                    newZoom = Math.max(minZoom, Math.min(maxZoom, newZoom));
                    float cx = (e.getX(0) + e.getX(1)) / 2f;
                    float cy = (e.getY(0) + e.getY(1)) / 2f;
                    // Zoom around the pinch center so the image does not jump.
                    float bx = (cx - tx) / scale();
                    float by = (cy - ty) / scale();
                    zoom = newZoom;
                    tx = cx - bx * scale();
                    ty = cy - by * scale();
                    clamp();
                    invalidate();
                } else {
                    float x = e.getX();
                    float y = e.getY();
                    tx += x - lastX;
                    ty += y - lastY;
                    lastX = x;
                    lastY = y;
                    clamp();
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                startDist = 0f;
                lastX = e.getX(0);
                lastY = e.getY(0);
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                startDist = 0f;
                return true;
        }
        return super.onTouchEvent(e);
    }

    private static float dist(MotionEvent e, int a, int b) {
        float dx = e.getX(a) - e.getX(b);
        float dy = e.getY(a) - e.getY(b);
        return (float) Math.hypot(dx, dy);
    }

    /** Renders the visible crop square to a square bitmap of {@code size} px. */
    @Nullable public Bitmap crop(int size) {
        ensureInit();
        if (bitmap == null || cropRect.isEmpty()) return null;
        try {
            float s = scale();
            RectF src = new RectF(
                    (cropRect.left - tx) / s,
                    (cropRect.top - ty) / s,
                    (cropRect.right - tx) / s,
                    (cropRect.bottom - ty) / s);
            // Clamp source to bitmap bounds (safety for rounding at edges).
            src.left = Math.max(0f, src.left);
            src.top = Math.max(0f, src.top);
            src.right = Math.min(bitmap.getWidth(), src.right);
            src.bottom = Math.min(bitmap.getHeight(), src.bottom);
            if (src.width() <= 1f || src.height() <= 1f) return null;
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Matrix m = new Matrix();
            RectF dst = new RectF(0, 0, size, size);
            m.setRectToRect(src, dst, Matrix.ScaleToFit.FILL);
            c.drawBitmap(bitmap, m, bmpPaint);
            return out;
        } catch (Throwable t) {
            return null;
        }
    }
}
