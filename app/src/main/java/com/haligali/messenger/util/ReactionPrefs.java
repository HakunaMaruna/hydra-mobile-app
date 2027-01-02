package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persisted reaction and emoji preferences (Telegram-style Quick Reaction).
 * The quick reaction emoji is sent by a double-tap on a message and fills the
 * first slot of the reaction tray instead of the default heart.
 */
public final class ReactionPrefs {
    private static final String PREFS = "haligali_reactions";
    private static final String KEY_QUICK = "quick_reaction";
    private static final String KEY_LARGE_EMOJI = "large_emoji";

    public static final String DEFAULT_QUICK = "\u2764\uFE0F"; // ❤️

    private ReactionPrefs() {}

    @NonNull
    public static String getQuickReaction(@NonNull Context ctx) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String v = p.getString(KEY_QUICK, null);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_QUICK : v;
    }

    public static void setQuickReaction(@NonNull Context ctx, @NonNull String emoji) {
        String v = emoji.trim();
        if (v.isEmpty()) v = DEFAULT_QUICK;
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_QUICK, v).apply();
    }

    /** Show messages that consist only of emoji in a larger size. */
    public static boolean isLargeEmoji(@NonNull Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_LARGE_EMOJI, true);
    }

    public static void setLargeEmoji(@NonNull Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_LARGE_EMOJI, on).apply();
    }
}
