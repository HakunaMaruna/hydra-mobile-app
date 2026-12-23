package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;

import com.haligali.messenger.R;

/**
 * P2-4: per-chat outgoing bubble colour preset.
 *
 * <p>Preset 0 means "follow the theme" (the default green plate). Presets 1..5
 * paint outgoing bubbles with a vertical gradient and switch bubble text/meta
 * to white tones; incoming bubbles stay on the theme tokens so the
 * conversation keeps a clear "mine / theirs" split.</p>
 */
public final class ChatColorStore {
    public static final int PRESET_DEFAULT = 0;
    public static final int PRESET_BLUE = 1;
    public static final int PRESET_VIOLET = 2;
    public static final int PRESET_PINK = 3;
    public static final int PRESET_ORANGE = 4;
    public static final int PRESET_TEAL = 5;
    public static final int PRESET_COUNT = 6;

    /** Start/end colours for each preset (index 0 = default, unused). */
    private static final int[][] FILL = {
            {0, 0},
            {0xFF2B7FFF, 0xFF1B63D9}, // blue
            {0xFF8B5CF6, 0xFF6D3FE0}, // violet
            {0xFFE5488F, 0xFFC22E74}, // pink
            {0xFFE07A1F, 0xFFBC5A0B}, // orange
            {0xFF0FA39A, 0xFF0A7F78}, // teal
    };

    /** Text on a custom outgoing bubble: always white, meta slightly dimmed. */
    public static final int CUSTOM_TEXT_COLOR = Color.WHITE;
    public static final int CUSTOM_META_COLOR = 0xCCFFFFFF;

    private static final String PREFS = "hg_chat_colors";

    private ChatColorStore() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Normalised per-chat key (same shape as WallpaperStore's chat key). */
    private static String key(String peer) {
        if (peer == null || peer.trim().isEmpty()) return "";
        return "chat:" + peer.trim().toLowerCase().replaceAll("[^a-z0-9._-]", "_");
    }

    public static int getPreset(@Nullable Context ctx, @Nullable String peer) {
        if (ctx == null || peer == null || peer.trim().isEmpty()) return PRESET_DEFAULT;
        int p = sp(ctx).getInt(key(peer), PRESET_DEFAULT);
        return (p >= 0 && p < PRESET_COUNT) ? p : PRESET_DEFAULT;
    }

    public static void setPreset(@Nullable Context ctx, @Nullable String peer, int preset) {
        if (ctx == null || peer == null || peer.trim().isEmpty()) return;
        if (preset <= 0 || preset >= PRESET_COUNT) {
            sp(ctx).edit().remove(key(peer)).apply();
            return;
        }
        sp(ctx).edit().putInt(key(peer), preset).apply();
    }

    /** True when this chat has a non-default outgoing bubble colour. */
    public static boolean hasCustom(@Nullable Context ctx, @Nullable String peer) {
        return getPreset(ctx, peer) != PRESET_DEFAULT;
    }

    /**
     * Outgoing bubble fill colour for this chat, or {@code null} to use the
     * theme's {@code hg_bubble_out*} tokens.
     */
    @Nullable
    public static Integer fillColor(@Nullable Context ctx, @Nullable String peer, boolean end) {
        int p = getPreset(ctx, peer);
        if (p == PRESET_DEFAULT) return null;
        return FILL[p][end ? 1 : 0];
    }

    /** Outgoing bubble text colour, or {@code null} to use the theme token. */
    @Nullable
    public static Integer textColor(@Nullable Context ctx, @Nullable String peer) {
        return hasCustom(ctx, peer) ? CUSTOM_TEXT_COLOR : null;
    }

    /** Outgoing bubble meta/tick colour, or {@code null} to use the theme token. */
    @Nullable
    public static Integer metaColor(@Nullable Context ctx, @Nullable String peer) {
        return hasCustom(ctx, peer) ? CUSTOM_META_COLOR : null;
    }

    /** Gradient swatch for the settings grid (rounded corners). */
    @NonNull
    public static Drawable swatch(@NonNull Context ctx, int preset) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{FILL[clamp(preset)][0], FILL[clamp(preset)][1]});
        float d = ctx.getResources().getDisplayMetrics().density;
        g.setCornerRadius(10f * d);
        return g;
    }

    /** Localised preset label, used by the settings grid. */
    @NonNull
    public static String label(int preset) {
        switch (clamp(preset)) {
            case PRESET_BLUE: return Str.get(R.string.chat_color_blue);
            case PRESET_VIOLET: return Str.get(R.string.chat_color_violet);
            case PRESET_PINK: return Str.get(R.string.chat_color_pink);
            case PRESET_ORANGE: return Str.get(R.string.chat_color_orange);
            case PRESET_TEAL: return Str.get(R.string.chat_color_teal);
            default: return Str.get(R.string.chat_color_default);
        }
    }

    private static int clamp(int preset) {
        return (preset >= 0 && preset < PRESET_COUNT) ? preset : PRESET_DEFAULT;
    }
}
