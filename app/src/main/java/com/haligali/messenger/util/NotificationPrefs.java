package com.haligali.messenger.util;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

/**
 * User preferences for notification display (preview, LED).
 * Settings here are app-level; per-chat muting is in MuteStore.
 */
public final class NotificationPrefs {
    private static final String PREF = "hg_notify";
    private static final String KEY_PREVIEW = "preview";
    private static final String KEY_LED = "led";

    private NotificationPrefs() {}

    private static SharedPreferences sp(@NonNull Context ctx) {
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    /** Whether to show message text in notifications. Default true. */
    public static boolean isPreviewEnabled(@NonNull Context ctx) {
        return sp(ctx).getBoolean(KEY_PREVIEW, true);
    }

    public static void setPreviewEnabled(@NonNull Context ctx, boolean enabled) {
        sp(ctx).edit().putBoolean(KEY_PREVIEW, enabled).apply();
    }

    /** Whether LED indicator is enabled. Default true. Only used pre-Oreo. */
    public static boolean isLedEnabled(@NonNull Context ctx) {
        return sp(ctx).getBoolean(KEY_LED, true);
    }

    public static void setLedEnabled(@NonNull Context ctx, boolean enabled) {
        sp(ctx).edit().putBoolean(KEY_LED, enabled).apply();
    }
}
