package com.haligali.messenger.util;

import androidx.annotation.ColorInt;
import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import android.content.Context;
import android.util.TypedValue;

/**
 * P2-4: resolves theme-level surface colour attributes ({@code ?attr/hgColor*}).
 *
 * <p>Programmatic views and custom drawables cannot use XML attribute
 * references, so they go through this helper: it reads the activity theme
 * (which includes {@code ThemeOverlay.HG.Amoled} in AMOLED mode) and falls
 * back to the plain colour resource when the attribute is missing (e.g. a
 * context with a non-HG theme).</p>
 */
public final class ThemeColors {
    private ThemeColors() {}

    @ColorInt
    public static int get(@NonNull Context ctx, int attrRes, int fallbackColorRes) {
        try {
            TypedValue tv = new TypedValue();
            if (ctx.getTheme().resolveAttribute(attrRes, tv, true)) {
                if (tv.type >= TypedValue.TYPE_FIRST_COLOR_INT
                        && tv.type <= TypedValue.TYPE_LAST_COLOR_INT) {
                    return tv.data;
                }
                if (tv.resourceId != 0) {
                    return ContextCompat.getColor(ctx, tv.resourceId);
                }
            }
        } catch (RuntimeException ignored) {
            // Fall through to the token colour below.
        }
        return ContextCompat.getColor(ctx, fallbackColorRes);
    }

    /** Background colour ({@code hgColorBg}: screen background, AMOLED black). */
    @ColorInt
    public static int bg(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorBg, com.haligali.messenger.R.color.hg_bg);
    }

    /** Surface colour ({@code hgColorSurface}: cards, sheets). */
    @ColorInt
    public static int surface(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorSurface, com.haligali.messenger.R.color.hg_surface);
    }

    /** Surface 2 ({@code hgColorSurface2}: inputs, chips, bubbles on dark). */
    @ColorInt
    public static int surface2(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorSurface2, com.haligali.messenger.R.color.hg_surface_2);
    }

    /** Surface 3 ({@code hgColorSurface3}: dividers, progress tracks). */
    @ColorInt
    public static int surface3(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorSurface3, com.haligali.messenger.R.color.hg_surface_3);
    }

    /** Outline/stroke colour ({@code hgColorOutline}). */
    @ColorInt
    public static int outline(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorOutline, com.haligali.messenger.R.color.hg_outline);
    }

    /** Chat list background ({@code hgColorChatsBg}). */
    @ColorInt
    public static int chatsBg(@NonNull Context ctx) {
        return get(ctx, com.haligali.messenger.R.attr.hgColorChatsBg, com.haligali.messenger.R.color.chats_bg);
    }
}
