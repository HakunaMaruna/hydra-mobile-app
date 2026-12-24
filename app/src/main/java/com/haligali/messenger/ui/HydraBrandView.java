package com.haligali.messenger.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import androidx.core.content.ContextCompat;

import com.haligali.messenger.R;

/**
 * Hydra brand banner with a slow neon light running around the emblem.
 *
 * <p>The supplied brand artwork is a wide sheet with the chat-bubble emblem on
 * top, the {@code hydra} wordmark in the middle and the tagline at the bottom.
 * We crop only the empty side margins (the artwork itself stays untouched) and
 * turn the result into a compact, nearly square hero card.
 *
 * <p>The animated rim follows the circular contour of the emblem, using the
 * same cyan/violet/teal palette as {@link NeonBorderDrawable} (the island
 * popups). It replaces the old falling-icon {@link EmitterView} on the welcome
 * screen. One custom view + one {@link ValueAnimator}; no GIFs or frame lists.
 */
public class HydraBrandView extends View {

    /** Full 1568x882 artwork; the banner keeps its original composition. */
    private static final Rect SRC = new Rect(0, 0, 1568, 882);
    private static final float SRC_W = SRC.width();
    private static final float SRC_H = SRC.height();
    private static final float ASPECT = SRC_H / SRC_W;

    /** Emblem geometry measured from the source artwork. */
    private static final float EMBLEM_CX = 783.5f / SRC_W;
    private static final float EMBLEM_CY = 316.5f / SRC_H;
    private static final float EMBLEM_R = 159f / SRC_H;

    private static final long ROTATION_MS = 4200L;

    private final Paint cardPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint imagePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint cardLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix sweepMatrix = new Matrix();
    private final RectF cardRect = new RectF();
    private final Path cardPath = new Path();
    private final int[] ringColors;
    private final float[] ringPositions;
    private final float cardRadius;

    private Bitmap brand;
    private SweepGradient shader;
    private boolean staticMode;
    private boolean embeddedMode;
    private ValueAnimator animator;
    private float phase;
    private float emblemCx;
    private float emblemCy;
    private float emblemR;

    public HydraBrandView(Context context) { this(context, null); }

    public HydraBrandView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setWillNotDraw(false);
        float d = getResources().getDisplayMetrics().density;
        cardRadius = 24f * d;

        cardPaint.setStyle(Paint.Style.FILL);
        cardPaint.setColor(ContextCompat.getColor(context, R.color.hydra_navy));

        cardLinePaint.setStyle(Paint.Style.STROKE);
        cardLinePaint.setStrokeWidth(Math.max(1f, d));
        cardLinePaint.setColor(0x26FFFFFF);

        int neonA = ContextCompat.getColor(context, R.color.hg_neon_a);
        int neonB = ContextCompat.getColor(context, R.color.hg_neon_b);
        int teal = ContextCompat.getColor(context, R.color.hg_accent);
        int green = ContextCompat.getColor(context, R.color.hg_success);
        int blue = ContextCompat.getColor(context, R.color.hg_primary);
        int transparent = Color.TRANSPARENT;

        ringColors = new int[]{transparent, neonA, teal, green, neonB, blue, transparent};
        ringPositions = new float[]{0f, 0.02f, 0.18f, 0.34f, 0.50f, 0.66f, 0.84f};

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeCap(Paint.Cap.ROUND);
        glowPaint.setAlpha(80);

        try {
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inScaled = false;
            brand = BitmapFactory.decodeResource(getResources(), R.drawable.hydra_brand, options);
        } catch (Throwable ignored) {
            brand = null;
        }
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED) {
            width = Math.round(320f * getResources().getDisplayMetrics().density);
        }
        int height = Math.round(width * ASPECT);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        cardRect.set(0f, 0f, w, h);
        cardPath.reset();
        cardPath.addRoundRect(cardRect, cardRadius, cardRadius, Path.Direction.CW);

        emblemCx = w * EMBLEM_CX;
        emblemCy = h * EMBLEM_CY;
        emblemR = h * EMBLEM_R;

        if (staticMode) {
            int c = ContextCompat.getColor(getContext(), R.color.hg_primary);
            ringPaint.setShader(null); ringPaint.setColor(c);
            glowPaint.setShader(null); glowPaint.setColor(c); glowPaint.setAlpha(36);
        } else {
            shader = new SweepGradient(emblemCx, emblemCy, ringColors, ringPositions);
            ringPaint.setShader(shader);
            glowPaint.setShader(shader);
        }
    }

    /**
     * Embedded screens (login/home) draw a transparent vector logo —
     * "hy messenger" wordmark with the v2 brand tagline below — so the
     * emblem sits on the parent card background with no bitmap rectangle
     * behind it.
     */
    private void drawVectorLogo(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;

        // Wordmark: "hy messenger" in the v2 green gradient. Auto-fit to 88%
        // of the view width so long localized line never clips on narrow
        // screens (previously a fixed size tuned for the short "hydra").
        android.graphics.Paint namePaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        namePaint.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.SANS_SERIF, android.graphics.Typeface.BOLD));
        namePaint.setTextAlign(android.graphics.Paint.Align.CENTER);
        String name = "hy messenger";
        float nameSize = h * 0.34f;
        namePaint.setTextSize(nameSize);
        float maxNameWidth = w * 0.88f;
        float nameWidth = namePaint.measureText(name);
        if (nameWidth > maxNameWidth) {
            nameSize *= maxNameWidth / nameWidth;
            namePaint.setTextSize(nameSize);
        }
        namePaint.setShader(new android.graphics.LinearGradient(
                cx - nameSize * 3.0f, 0, cx + nameSize * 3.0f, 0,
                new int[]{0xFF9BF2CB, 0xFF22C58B, 0xFF0EB07F}, null,
                android.graphics.Shader.TileMode.CLAMP));
        float nameBaseline = h * 0.52f;
        canvas.drawText(name, cx, nameBaseline, namePaint);
        namePaint.setShader(null);

        // Tagline: same three words as the v2 brand sheet; auto-fit because
        // the bullet-separated line is much longer than the old one.
        android.graphics.Paint tagPaint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        tagPaint.setColor(0xFF8A94A6);
        tagPaint.setTextAlign(android.graphics.Paint.Align.CENTER);
        tagPaint.setLetterSpacing(0.12f);
        String tagline = "SECURE • ANONYMOUS • ENCRYPTED";
        float tagSize = h * 0.075f;
        tagPaint.setTextSize(tagSize);
        float maxTagWidth = w * 0.90f;
        float tagWidth = tagPaint.measureText(tagline);
        if (tagWidth > maxTagWidth) {
            tagSize *= maxTagWidth / tagWidth;
            tagPaint.setTextSize(tagSize);
        }
        canvas.drawText(tagline, cx, nameBaseline + h * 0.18f, tagPaint);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (cardRect.isEmpty()) return;
        if (embeddedMode) {
            drawVectorLogo(canvas);
            return;
        }

        canvas.save();
        canvas.clipPath(cardPath);
        if (!embeddedMode) canvas.drawRect(cardRect, cardPaint);
        if (brand != null && !brand.isRecycled()) {
            canvas.drawBitmap(brand, SRC, cardRect, imagePaint);
        }
        canvas.restore();

        if (!embeddedMode) canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardLinePaint);

        if (shader != null) {
            sweepMatrix.setRotate(phase, emblemCx, emblemCy);
            shader.setLocalMatrix(sweepMatrix);

            float gap = Math.max(dp(2f), emblemR * 0.10f);
            float ringRadius = emblemR + gap;
            float stroke = Math.max(dp(1.6f), emblemR * 0.055f);

            glowPaint.setStrokeWidth(stroke * 3.4f);
            ringPaint.setStrokeWidth(stroke);
            canvas.drawCircle(emblemCx, emblemCy, ringRadius, glowPaint);
            canvas.drawCircle(emblemCx, emblemCy, ringRadius, ringPaint);
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startRotation();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRotation();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && isAttachedToWindow()) startRotation();
        else stopRotation();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE && isAttachedToWindow()) startRotation();
        else stopRotation();
    }

    /**
     * Embedded in a shared card container (welcome/login/register screens):
     * skip drawing our own подложка fill/stroke — the parent card provides it,
     * controls sit below the artwork inside the same rounded board.
     */
    public void setEmbeddedMode(boolean on) {
        embeddedMode = on;
        invalidate();
    }

    /** Single-color static ring: no rotation, no glow gradient (login/register screens). */
    public void setStaticMode(boolean on) {
        staticMode = on;
        if (on) {
            stopRotation();
            phase = 0f;
            int c = ContextCompat.getColor(getContext(), R.color.hg_primary);
            ringPaint.setShader(null); ringPaint.setColor(c);
            glowPaint.setShader(null); glowPaint.setColor(c); glowPaint.setAlpha(36);
        }
        invalidate();
    }

    private void startRotation() {
        if (staticMode || isInEditMode() || animator != null) return;
        animator = ValueAnimator.ofFloat(0f, 360f);
        animator.setDuration(ROTATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    private void stopRotation() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }
}
