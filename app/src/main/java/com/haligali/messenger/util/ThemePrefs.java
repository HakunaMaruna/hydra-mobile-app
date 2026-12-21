package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.appcompat.app.AppCompatDelegate;

/** Persisted "Noir" dark-theme toggle. */
public final class ThemePrefs {
    private static final String PREFS = "haligali_theme";
    private static final String KEY_NOIR = "noir";

    private ThemePrefs() {}

    public static boolean isNoir(@NonNull Context ctx) {
        // Noir (dark) is the default product theme from first launch.
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_NOIR, true);
    }

    public static void setNoir(@NonNull Context ctx, boolean noir) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putBoolean(KEY_NOIR, noir);
        e.apply();
        apply(ctx);
    }


    private static final String KEY_FONT_SCALE = "font_scale";

    public static float getFontScale(@NonNull Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_FONT_SCALE, 1.15f);
    }

    public static void setFontScale(@NonNull Context ctx, float scale) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putFloat(KEY_FONT_SCALE, scale);
        e.apply();
    }

    public static void apply(@NonNull Context ctx) {
        AppCompatDelegate.setDefaultNightMode(isNoir(ctx)
                ? AppCompatDelegate.MODE_NIGHT_YES
                : AppCompatDelegate.MODE_NIGHT_NO);
    }
}
