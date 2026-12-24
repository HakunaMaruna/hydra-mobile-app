package com.haligali.messenger.util;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.res.ResourcesCompat;

import com.haligali.messenger.R;

/**
 * Выбранный пользователем шрифт интерфейса.
 *
 * Шрифты подключаются из res/font; по умолчанию используется Rubik.
 * Применение идёт двумя путями: фабрика LayoutInflater подменяет typeface всем
 * создаваемым TextView (включая элементы списков и диалогов), а хелперы
 * {@link #applyStyle(TextView, int)} и {@link #applyRecursive(View)} нужны там,
 * где TextView создаётся программно или код позже меняет начертание.
 */
public final class FontPrefs {
    private static final String PREFS = "haligali_font";
    private static final String KEY_FONT = "app_font";

    public static final String FONT_RUBIK = "rubik";
    public static final String FONT_BENBOW = "benbow";
    public static final String FONT_J_AUDIO = "j_audio";
    public static final String FONT_PALQA = "palqa";
    public static final String FONT_ONEST = "onest";
    public static final String FONT_GOLOS_TEXT = "golos_text";
    public static final String FONT_MANROPE = "manrope";
    public static final String FONT_UNBOUNDED = "unbounded";
    public static final String FONT_COMFORTAA = "comfortaa";
    public static final String FONT_MONTSERRAT_ALTERNATES = "montserrat_alternates";
    public static final String FONT_JETBRAINS_MONO = "jetbrains_mono";
    public static final String FONT_RUSSO_ONE = "russo_one";
    public static final String FONT_PHILOSOPHER = "philosopher";
    public static final String FONT_PLAYFAIR_DISPLAY = "playfair_display";
    public static final String FONT_CORMORANT = "cormorant";
    public static final String FONT_CAVEAT = "caveat";
    public static final String FONT_MARCK_SCRIPT = "marck_script";
    public static final String FONT_PACIFICO = "pacifico";
    public static final String DEFAULT_FONT = FONT_RUBIK;

    private static final String[] ORDER = {
            FONT_RUBIK, FONT_ONEST, FONT_GOLOS_TEXT, FONT_MANROPE, FONT_UNBOUNDED,
            FONT_COMFORTAA, FONT_MONTSERRAT_ALTERNATES, FONT_JETBRAINS_MONO,
            FONT_RUSSO_ONE, FONT_PHILOSOPHER, FONT_PLAYFAIR_DISPLAY, FONT_CORMORANT,
            FONT_CAVEAT, FONT_MARCK_SCRIPT, FONT_PACIFICO,
            FONT_BENBOW, FONT_J_AUDIO, FONT_PALQA
    };

    private static String cachedKey;
    private static Typeface cachedTypeface;

    private FontPrefs() {}

    @NonNull
    public static String[] keys() {
        return ORDER.clone();
    }

    @NonNull
    public static String getFontKey(@NonNull Context ctx) {
        String key = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_FONT, DEFAULT_FONT);
        return normalize(key);
    }

    public static void setFontKey(@NonNull Context ctx, @NonNull String key) {
        String normalized = normalize(key);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_FONT, normalized).apply();
        synchronized (FontPrefs.class) {
            cachedKey = null;
            cachedTypeface = null;
        }
    }

    @NonNull
    private static String normalize(@Nullable String key) {
        if (key != null) {
            for (String k : ORDER) {
                if (k.equals(key)) return key;
            }
        }
        return DEFAULT_FONT;
    }

    public static int fontRes(@NonNull String key) {
        switch (normalize(key)) {
            case FONT_BENBOW: return R.font.benbow;
            case FONT_J_AUDIO: return R.font.j_audio_cassette;
            case FONT_PALQA: return R.font.palqa;
            case FONT_ONEST: return R.font.onest;
            case FONT_GOLOS_TEXT: return R.font.golos_text;
            case FONT_MANROPE: return R.font.manrope;
            case FONT_UNBOUNDED: return R.font.unbounded;
            case FONT_COMFORTAA: return R.font.comfortaa;
            case FONT_MONTSERRAT_ALTERNATES: return R.font.montserrat_alternates;
            case FONT_JETBRAINS_MONO: return R.font.jetbrains_mono;
            case FONT_RUSSO_ONE: return R.font.russo_one;
            case FONT_PHILOSOPHER: return R.font.philosopher;
            case FONT_PLAYFAIR_DISPLAY: return R.font.playfair_display;
            case FONT_CORMORANT: return R.font.cormorant;
            case FONT_CAVEAT: return R.font.caveat;
            case FONT_MARCK_SCRIPT: return R.font.marck_script;
            case FONT_PACIFICO: return R.font.pacifico;
            case FONT_RUBIK:
            default: return R.font.rubik;
        }
    }

    @NonNull
    public static String displayName(@NonNull Context ctx, @NonNull String key) {
        switch (normalize(key)) {
            case FONT_BENBOW: return ctx.getString(R.string.font_benbow);
            case FONT_J_AUDIO: return ctx.getString(R.string.font_j_audio);
            case FONT_PALQA: return ctx.getString(R.string.font_palqa);
            case FONT_ONEST: return ctx.getString(R.string.font_onest);
            case FONT_GOLOS_TEXT: return ctx.getString(R.string.font_golos_text);
            case FONT_MANROPE: return ctx.getString(R.string.font_manrope);
            case FONT_UNBOUNDED: return ctx.getString(R.string.font_unbounded);
            case FONT_COMFORTAA: return ctx.getString(R.string.font_comfortaa);
            case FONT_MONTSERRAT_ALTERNATES: return ctx.getString(R.string.font_montserrat_alternates);
            case FONT_JETBRAINS_MONO: return ctx.getString(R.string.font_jetbrains_mono);
            case FONT_RUSSO_ONE: return ctx.getString(R.string.font_russo_one);
            case FONT_PHILOSOPHER: return ctx.getString(R.string.font_philosopher);
            case FONT_PLAYFAIR_DISPLAY: return ctx.getString(R.string.font_playfair_display);
            case FONT_CORMORANT: return ctx.getString(R.string.font_cormorant);
            case FONT_CAVEAT: return ctx.getString(R.string.font_caveat);
            case FONT_MARCK_SCRIPT: return ctx.getString(R.string.font_marck_script);
            case FONT_PACIFICO: return ctx.getString(R.string.font_pacifico);
            case FONT_RUBIK:
            default: return ctx.getString(R.string.font_rubik);
        }
    }

    @NonNull
    public static Typeface typefaceFor(@NonNull Context ctx, @NonNull String key) {
        String normalized = normalize(key);
        synchronized (FontPrefs.class) {
            if (normalized.equals(cachedKey) && cachedTypeface != null) return cachedTypeface;
        }
        Typeface tf = null;
        try {
            tf = ResourcesCompat.getFont(ctx, fontRes(normalized));
        } catch (RuntimeException ignored) {
            // Битый или отсутствующий ресурс не должен ронять экран.
        }
        if (tf == null) tf = Typeface.DEFAULT;
        synchronized (FontPrefs.class) {
            cachedKey = normalized;
            cachedTypeface = tf;
        }
        return tf;
    }

    @NonNull
    public static Typeface currentTypeface(@NonNull Context ctx) {
        return typefaceFor(ctx, getFontKey(ctx));
    }

    /** Применяет выбранный шрифт к TextView, сохраняя его начертание (bold/italic). */
    public static void applyTo(@NonNull TextView tv) {
        Typeface cur = tv.getTypeface();
        int style = cur == null ? Typeface.NORMAL : cur.getStyle();
        applyStyle(tv, style);
    }

    /** Ставит выбранный шрифт с заданным начертанием (NORMAL/BOLD/ITALIC). */
    public static void applyStyle(@NonNull TextView tv, int style) {
        tv.setTypeface(currentTypeface(tv.getContext()), style);
    }

    /** Рекурсивно применяет шрифт ко всем TextView внутри root. */
    public static void applyRecursive(@Nullable View root) {
        if (root == null) return;
        if (root instanceof TextView) {
            Typeface cur = ((TextView) root).getTypeface();
            // Моноширинный шрифт (код, отпечатки ключей) оставляем системным.
            if (cur == null || cur != Typeface.MONOSPACE) applyTo((TextView) root);
        }
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                applyRecursive(group.getChildAt(i));
            }
        }
    }

    /**
     * Ставит фабрику на LayoutInflater активности. Вызывается из BaseActivity
     * после super.onCreate(), когда AppCompat уже установил свою фабрику:
     * наша оборачивает её и лишь дополняет созданный TextView шрифтом.
     */
    public static void install(@NonNull Activity activity) {
        try {
            LayoutInflater inflater = activity.getLayoutInflater();
            LayoutInflater.Factory2 existing = inflater.getFactory2();
            if (existing instanceof FontFactory) return;
            inflater.setFactory2(new FontFactory(existing));
        } catch (RuntimeException ignored) {
            // Если фабрику поставить не удалось, BaseActivity всё равно применит
            // шрифт обходом дерева после setContentView.
        }
    }

    private static final class FontFactory implements LayoutInflater.Factory2 {
        private final LayoutInflater.Factory2 delegate;

        FontFactory(@Nullable LayoutInflater.Factory2 delegate) {
            this.delegate = delegate;
        }

        @Nullable
        @Override
        public View onCreateView(@Nullable View parent, @NonNull String name,
                                 @NonNull Context context, @NonNull AttributeSet attrs) {
            View v = delegate == null ? null : delegate.onCreateView(parent, name, context, attrs);
            decorate(v, attrs);
            return v;
        }

        @Nullable
        @Override
        public View onCreateView(@NonNull String name, @NonNull Context context,
                                 @NonNull AttributeSet attrs) {
            View v = delegate == null ? null : delegate.onCreateView(name, context, attrs);
            decorate(v, attrs);
            return v;
        }

        private void decorate(@Nullable View v, @Nullable AttributeSet attrs) {
            if (!(v instanceof TextView)) return;
            if (attrs != null) {
                // Моноширинный шрифт явно выбран для кода/ключей — не ломаем его.
                String family = attrs.getAttributeValue(
                        "http://schemas.android.com/apk/res/android", "fontFamily");
                if (family != null && family.toLowerCase().contains("monospace")) return;
            }
            applyTo((TextView) v);
        }
    }
}
