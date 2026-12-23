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
        // Дефолт 1.0 — «как было»: глобальный fontScale 1.15 раздувал весь интерфейс.
        // Пользователь может увеличить размер в настройках; чат-лист настраивается точечно.
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_FONT_SCALE, 1.0f);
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
