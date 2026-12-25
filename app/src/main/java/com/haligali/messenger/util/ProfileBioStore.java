package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

/** Cached "about/bio" text fetched from a contact's vCard NOTE. */
public final class ProfileBioStore {
    private static final String PREFS = "hg_profile_bio";

    private ProfileBioStore() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String jid) {
        if (jid == null) return "";
        int slash = jid.indexOf('/');
        String bare = slash >= 0 ? jid.substring(0, slash) : jid;
        return bare.trim().toLowerCase(java.util.Locale.ROOT);
    }

    @NonNull public static String get(@NonNull Context c, @Nullable String jid) {
        String k = key(jid);
        if (k.isEmpty()) return "";
        return sp(c).getString(k, "");
    }

    public static void put(@NonNull Context c, @Nullable String jid, @Nullable String bio) {
        String k = key(jid);
        if (k.isEmpty()) return;
        String v = bio == null ? "" : bio.trim();
        if (v.length() > 280) v = v.substring(0, 280).trim();
        if (v.isEmpty()) sp(c).edit().remove(k).apply();
        else sp(c).edit().putString(k, v).apply();
    }
}
