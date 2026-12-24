package com.haligali.messenger.util;

import android.view.MotionEvent;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import androidx.annotation.Nullable;

/**
 * Мягкое сжатие кнопки при касании (120 мс вниз, 180 мс возврат).
 *
 * Возвращает false из onTouch, чтобы клик, ripple и long-press продолжили
 * работать штатно; анимация только визуальная и не блокирует события.
 */
public final class PressScale {
    private static final float PRESSED_SCALE = 0.94f;
    private static final long DOWN_MS = 120L;
    private static final long UP_MS = 180L;

    private PressScale() {}

    public static void attach(@Nullable View v) {
        if (v == null) return;
        v.setOnTouchListener((view, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    animate(view, PRESSED_SCALE, DOWN_MS);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    animate(view, 1f, UP_MS);
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    private static void animate(View view, float scale, long duration) {
        view.animate().cancel();
        view.animate()
                .scaleX(scale)
                .scaleY(scale)
                .setDuration(duration)
                .setInterpolator(new DecelerateInterpolator())
                .start();
    }
}
