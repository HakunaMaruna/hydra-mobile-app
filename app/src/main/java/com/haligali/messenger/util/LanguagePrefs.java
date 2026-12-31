package com.haligali.messenger.util;

import android.content.Context;
import android.content.res.Configuration;
import android.os.LocaleList;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.os.LocaleListCompat;

import com.haligali.messenger.R;

import java.util.Locale;

/**
 * App language (Russian / English). Delegates to AppCompat's per-app locales so
 * the switch persists across launches (via autoStoreLocales) and recreates all
 * running activities with the new resources.
 */
public final class LanguagePrefs {
    public static final String TAG_RU = "ru";
    public static final String TAG_EN = "en";

    private LanguagePrefs() {}

    /** Currently effective language tag: ru or en. */
    @NonNull
    public static String currentTag(Context ctx) {
        LocaleListCompat app = AppCompatDelegate.getApplicationLocales();
        if (!app.isEmpty()) {
            Locale l = app.get(0);
            if (l != null && l.getLanguage() != null && !l.getLanguage().isEmpty()) {
                return TAG_EN.equals(l.getLanguage()) ? TAG_EN : TAG_RU;
            }
        }
        // No explicit choice yet: resources follow the system locale. Default
        // resources are Russian, values-en covers English, so only "en" maps to EN.
        String lang = "";
        try {
            if (ctx != null) {
                Configuration cfg = ctx.getResources().getConfiguration();
                LocaleList locales = cfg.getLocales();
                if (locales != null && !locales.isEmpty()) {
                    Locale l = locales.get(0);
                    lang = l == null || l.getLanguage() == null ? "" : l.getLanguage();
                }
            }
        } catch (RuntimeException ignored) {}
        return TAG_EN.equals(lang) ? TAG_EN : TAG_RU;
    }

    public static void setLanguage(@NonNull String tag) {
        String normalized = TAG_EN.equals(tag) ? TAG_EN : TAG_RU;
        AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(normalized));
    }

    @NonNull
    public static String displayName(@NonNull Context ctx, @NonNull String tag) {
        int res = TAG_EN.equals(tag) ? R.string.language_english : R.string.language_russian;
        return ctx.getString(res);
    }
}
