package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import java.security.MessageDigest;
import java.util.Locale;

/**
 * Local profile fields that extend the XMPP account profile.
 *
 * <p>Privacy model:
 * <ul>
 *   <li><b>About</b> — user-authored bio. Published to own vCard NOTE (server-stored profile field)
 *       so contacts can see it; empty value clears it.</li>
 *   <li><b>Phone</b> — OPTIONAL, stored locally only. Never published to vCard/profile and never
 *       shown to other users. Used only for opt-in contact discovery.</li>
 *   <li><b>Phone discovery</b> — opt-in flag. When enabled, the client may sync hashed phone
 *       identifiers for mutual contact matching. Raw numbers are not uploaded.</li>
 * </ul>
 */
public final class ProfilePrefs {
    private static final String PREFS = "hg_profile";

    private ProfilePrefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** User bio / "about me" (may be empty). */
    @NonNull public static String about(@NonNull Context c) {
        return sp(c).getString("about", "");
    }

    /** Optional display name override; empty means fall back to the JID localpart. */
    @NonNull public static String displayName(@NonNull Context c) {
        return sp(c).getString("display_name", "");
    }

    public static void setDisplayName(@NonNull Context c, @Nullable String name) {
        String v = ProfileNameStore.clean(name);
        // commit() instead of apply(): the display name must survive an
        // immediate process kill / APK update right after the user saves it.
        boolean ok = v.isEmpty()
                ? sp(c).edit().remove("display_name").commit()
                : sp(c).edit().putString("display_name", v).commit();
        if (!ok) DiagLog.w("PROFILE", "failed to persist display_name");
        // Keep the static displayName() cache in sync immediately.
        ProfileNameStore.setSelfName(v);
    }

    public static void setAbout(@NonNull Context c, @Nullable String about) {
        String v = about == null ? "" : about.trim();
        // Keep bio short and safe for profile card rendering.
        if (v.length() > 280) v = v.substring(0, 280).trim();
        sp(c).edit().putString("about", v).apply();
    }

    /** Custom status shown under the name (e.g. «на связи»). Empty means none. */
    @NonNull public static String status(@NonNull Context c) {
        return sp(c).getString("custom_status", "");
    }

    public static void setStatus(@NonNull Context c, @Nullable String status) {
        String v = status == null ? "" : status.replace('\n', ' ').replace('\r', ' ').trim();
        if (v.length() > 40) v = v.substring(0, 40).trim();
        sp(c).edit().putString("custom_status", v).apply();
    }

    /** Local phone number in normalized form (+digits) or empty. Never shown publicly. */
    @NonNull public static String phone(@NonNull Context c) {
        return sp(c).getString("phone", "");
    }

    public static void setPhone(@NonNull Context c, @Nullable String phone) {
        String v = normalizePhone(phone);
        sp(c).edit().putString("phone", v).apply();
    }

    public static void clearPhone(@NonNull Context c) {
        sp(c).edit().remove("phone").putBoolean("phone_discovery", false).apply();
    }

    public static boolean isPhoneDiscoveryEnabled(@NonNull Context c) {
        return sp(c).getBoolean("phone_discovery", false) && !phone(c).isEmpty();
    }

    public static void setPhoneDiscoveryEnabled(@NonNull Context c, boolean enabled) {
        sp(c).edit().putBoolean("phone_discovery", enabled && !phone(c).isEmpty()).apply();
    }

    /** Normalize phone to a conservative E.164-like "+digits" form. Returns "" when unusable. */
    @NonNull public static String normalizePhone(@Nullable String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty()) return "";
        boolean plus = s.startsWith("+");
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '0' && ch <= '9') digits.append(ch);
        }
        if (digits.length() == 0) return "";
        String d = digits.toString();
        // Common local RU form: 8XXXXXXXXXX -> +7XXXXXXXXXX
        if (!plus && d.length() == 11 && d.startsWith("8")) {
            d = "7" + d.substring(1);
            plus = true;
        }
        // 10-digit local number is ambiguous without country; keep only explicit intl.
        if (!plus && d.length() == 10) return "";
        if (!plus) {
            // Treat plain international digits as E.164 if plausible length.
            if (d.length() >= 11 && d.length() <= 15) return "+" + d;
            return "";
        }
        if (d.length() < 8 || d.length() > 15) return "";
        return "+" + d;
    }

    /**
     * Hash a normalized phone for privacy-preserving contact matching.
     * The raw number is never sent; only this deterministic hash is used as a match key.
     * Namespace salt reduces accidental cross-system correlation.
     */
    @NonNull public static String phoneHash(@Nullable String normalizedPhone) {
        String p = normalizePhone(normalizedPhone);
        if (p.isEmpty()) return "";
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] dig = md.digest(("hydra.phone.v1:" + p).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(dig.length * 2);
            for (byte b : dig) sb.append(String.format(Locale.US, "%02x", b & 0xff));
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** Mask phone for local display (keeps last 2-4 digits). */
    @NonNull public static String maskedPhone(@Nullable String normalizedPhone) {
        String p = normalizePhone(normalizedPhone);
        if (p.isEmpty()) return "";
        if (p.length() <= 6) return p;
        int keepTail = 2;
        String tail = p.substring(p.length() - keepTail);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length() - keepTail; i++) {
            char ch = p.charAt(i);
            sb.append((i == 0 || i == 1 || (i > 1 && i % 3 == 0)) ? ch : '•');
        }
        sb.append(tail);
        return sb.toString();
    }
}
