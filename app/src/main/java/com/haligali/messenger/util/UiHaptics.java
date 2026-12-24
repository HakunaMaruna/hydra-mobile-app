package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.view.HapticFeedbackConstants;
import android.view.View;

public final class UiHaptics {
    private UiHaptics() {}
    /** Короткий отклик на нажатие (вкладки, кнопки действий, чипсы). */
    public static void tap(@Nullable View v) {
        if (v == null) return;
        try {
            v.setHapticFeedbackEnabled(true);
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } catch (RuntimeException ignored) {}
    }

    /** Отклик на подтверждение действия (удаление, отправка). */
    public static void confirm(@Nullable View v) {
        if (v == null) return;
        try {
            v.setHapticFeedbackEnabled(true);
            int effect = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? HapticFeedbackConstants.CONFIRM
                    : HapticFeedbackConstants.LONG_PRESS;
            v.performHapticFeedback(effect);
        } catch (RuntimeException ignored) {}
    }

    public static void longPress(@Nullable View v) {
        if (v == null) return;
        try { v.setHapticFeedbackEnabled(true); v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS); } catch (Throwable ignored) {}
        try {
            Vibrator vib = (Vibrator) v.getContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (vib == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(35, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vib.vibrate(35);
            }
        } catch (Throwable ignored) {}
    }
}
