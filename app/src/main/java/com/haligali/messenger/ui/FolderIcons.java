package com.haligali.messenger.ui;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ImageSpan;

import androidx.annotation.ColorInt;
import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.R;

/**
 * Vector folder icons. A folder stores them as {@code "vec:<key>"} (max 16 chars,
 * so it passes the server-side name/label validation) and the app maps the key to
 * one of the existing monochrome drawables.
 */
public final class FolderIcons {
    public static final String VECTOR_PREFIX = "vec:";

    /** Keys in a stable order; index-aligned with {@link #VECTOR_RES}. */
    public static final String[] VECTOR_KEYS = {
            "work", "group", "channel", "bot", "star", "heart",
            "mail", "clock", "cart", "music", "camera", "link"
    };

    private static final int[] VECTOR_RES = {
            R.drawable.ic_folder_move, R.drawable.ic_group, R.drawable.ic_channel, R.drawable.ic_bot,
            R.drawable.ic_star, R.drawable.ic_heart, R.drawable.ic_mail, R.drawable.ic_clock,
            R.drawable.ic_cart, R.drawable.ic_mic, R.drawable.ic_camera, R.drawable.ic_link
    };

    /** Inline icon size for labels (dp). */
    private static final float LABEL_ICON_DP = 16f;

    private FolderIcons() {}

    public static boolean isVector(@Nullable String icon) {
        return keyOf(icon) != null;
    }

    /** {@code "vec:work"} -> {@code "work"}; null for non-vector or unknown keys. */
    @Nullable
    public static String keyOf(@Nullable String icon) {
        if (icon == null || !icon.startsWith(VECTOR_PREFIX)) return null;
        String key = icon.substring(VECTOR_PREFIX.length());
        return indexOfKey(key) >= 0 ? key : null;
    }

    @DrawableRes
    public static int resForKey(@NonNull String key) {
        int index = indexOfKey(key);
        return index < 0 ? R.drawable.ic_folder_move : VECTOR_RES[index];
    }

    /**
     * Tinted icon drawable sized to {@code sizePx}. Returns null when {@code icon}
     * is not a known vector icon (emoji and empty icons stay text).
     */
    @Nullable
    public static Drawable drawable(@NonNull Context ctx, @Nullable String icon,
                                    int sizePx, @ColorInt int tint) {
        String key = keyOf(icon);
        if (key == null) return null;
        Drawable base = ctx.getResources().getDrawable(resForKey(key), ctx.getTheme());
        Drawable tinted = base.mutate(); // mutate: never tint the shared constant state
        tinted.setTint(tint);
        tinted.setBounds(0, 0, sizePx, sizePx);
        return tinted;
    }

    /**
     * Label for pills and previews: vector icons render inline (16dp, tinted),
     * emoji/empty icons keep the previous plain-text format.
     */
    @NonNull
    public static CharSequence labelWithIcon(@NonNull Context ctx, @Nullable String icon,
                                             @NonNull String label, @ColorInt int tint) {
        int sizePx = Math.round(LABEL_ICON_DP * ctx.getResources().getDisplayMetrics().density);
        Drawable d = drawable(ctx, icon, sizePx, tint);
        if (d == null) {
            return icon == null || icon.isEmpty() ? label : icon + " " + label;
        }
        SpannableStringBuilder sb = new SpannableStringBuilder(" ");
        sb.setSpan(new ImageSpan(d, ImageSpan.ALIGN_BOTTOM), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sb.append("  ").append(label);
    }

    private static int indexOfKey(@NonNull String key) {
        for (int i = 0; i < VECTOR_KEYS.length; i++) {
            if (VECTOR_KEYS[i].equals(key)) return i;
        }
        return -1;
    }
}
