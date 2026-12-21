package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;

/** User switches for media playback: video autoplay and sound. */
public final class MediaPrefs {
    private static final String PREFS = "hg_media";

    private MediaPrefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isAutoplay(@NonNull Context c) { return sp(c).getBoolean("autoplay_video", true); }
    public static void setAutoplay(@NonNull Context c, boolean v) { sp(c).edit().putBoolean("autoplay_video", v).apply(); }

    public static boolean isSoundOn(@NonNull Context c) { return sp(c).getBoolean("sound_on", true); }
    public static void setSoundOn(@NonNull Context c, boolean v) { sp(c).edit().putBoolean("sound_on", v).apply(); }
}
