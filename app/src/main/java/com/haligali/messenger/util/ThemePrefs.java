package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;
import androidx.appcompat.app.AppCompatDelegate;

/**
 * Persisted app theme mode (P2-3): Dark / Light / System.
 * Migrates legacy boolean "noir" key (default dark) for existing users.
 */
public final class ThemePrefs {
    private static final String PREFS = "haligali_theme";
    private static final String KEY_NOIR = "noir"; // legacy
    private static final String KEY_THEME_MODE = "theme_mode";

    public static final String MODE_DARK = "dark";
    public static final String MODE_AMOLED = "amoled";
    public static final String MODE_LIGHT = "light";
    public static final String MODE_SYSTEM = "system";

    private ThemePrefs() {}

    @NonNull
    public static String getMode(@NonNull Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String mode = p.getString(KEY_THEME_MODE, null);
        if (MODE_DARK.equals(mode) || MODE_AMOLED.equals(mode) || MODE_LIGHT.equals(mode) || MODE_SYSTEM.equals(mode)) return mode;
        // Migration: legacy noir boolean (default dark = product default).
        boolean noir = p.getBoolean(KEY_NOIR, true);
        return noir ? MODE_DARK : MODE_LIGHT;
    }

    public static boolean isDark(@NonNull Context ctx) {
        String mode = getMode(ctx);
        if (MODE_LIGHT.equals(mode)) return false;
        if (MODE_DARK.equals(mode) || MODE_AMOLED.equals(mode)) return true;
        // system
        int night = ctx.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
        return night == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    public static boolean isAmoled(@NonNull Context ctx) {
        return MODE_AMOLED.equals(getMode(ctx));
    }

    /** Legacy compat: "noir" means dark mode is active/selected as dark. */
    public static boolean isNoir(@NonNull Context ctx) {
        return MODE_DARK.equals(getMode(ctx));
    }

    public static void setMode(@NonNull Context ctx, @NonNull String mode) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString(KEY_THEME_MODE, mode);
        // keep legacy key in sync for any old code path/read
        e.putBoolean(KEY_NOIR, MODE_DARK.equals(mode) || MODE_AMOLED.equals(mode));
        e.apply();
        apply(ctx);
    }

    /** Legacy compat. */
    public static void setNoir(@NonNull Context ctx, boolean noir) {
        setMode(ctx, noir ? MODE_DARK : MODE_LIGHT);
    }

    private static final String KEY_FONT_SCALE = "font_scale";

    public static float getFontScale(@NonNull Context ctx) {
        // По умолчанию 90% — чтобы интерфейс влезал на экраны с маленьким разрешением.
        // Пользователь может увеличить размер в настройках; чат-лист настраивается точечно.
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_FONT_SCALE, 0.9f);
    }

    public static void setFontScale(@NonNull Context ctx, float scale) {
        SharedPreferences.Editor e = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putFloat(KEY_FONT_SCALE, scale);
        e.apply();
    }

    public static void apply(@NonNull Context ctx) {
        String mode = getMode(ctx);
        int nightMode;
        if (MODE_LIGHT.equals(mode)) {
            nightMode = AppCompatDelegate.MODE_NIGHT_NO;
        } else if (MODE_SYSTEM.equals(mode)) {
            nightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
        } else {
            nightMode = AppCompatDelegate.MODE_NIGHT_YES; // dark (default)
        }
        AppCompatDelegate.setDefaultNightMode(nightMode);
        // Night mode rewrites the configuration, so re-assert the font scale after it.
        applyFontScale(ctx);
    }

    /**
     * Returns a context whose resources carry the user font scale, so every {@code sp}
     * inside it (titles, list rows, settings labels) is scaled — not only message text.
     *
     * <p>Activities must call this from {@code attachBaseContext}: AppCompat rebuilds the
     * activity configuration from the system config (which keeps its own {@code fontScale}),
     * so mutating the {@link android.app.Application} resources alone is ignored for UI.</p>
     */
    @NonNull
    public static Context wrapForFontScale(@NonNull Context base) {
        try {
            float scale = getFontScale(base);
            android.content.res.Configuration cur = base.getResources().getConfiguration();
            if (Math.abs(cur.fontScale - scale) < 0.001f) return base;
            android.content.res.Configuration cfg = new android.content.res.Configuration(cur);
            cfg.fontScale = scale;
            return base.createConfigurationContext(cfg);
        } catch (RuntimeException e) {
            // A broken scale application must never crash an activity's startup.
            return base;
        }
    }

    /**
     * Applies the persisted font scale to the whole app, not just the message text.
     * Writing {@code Configuration.fontScale} on the app resources scales every sp
     * value for contexts derived from the application (widgets, notifications); UI
     * activities are scaled via {@link #wrapForFontScale(Context)}.
     */
    public static void applyFontScale(@NonNull Context ctx) {
        try {
            float scale = getFontScale(ctx);
            android.content.res.Configuration cfg =
                    new android.content.res.Configuration(ctx.getResources().getConfiguration());
            if (Math.abs(cfg.fontScale - scale) < 0.001f) return;
            cfg.fontScale = scale;
            ctx.getResources().updateConfiguration(cfg, ctx.getResources().getDisplayMetrics());
        } catch (RuntimeException ignored) {
            // A failed scale application must never crash the app (e.g. a frozen
            // Resources object on newer Android releases).
        }
    }
}
