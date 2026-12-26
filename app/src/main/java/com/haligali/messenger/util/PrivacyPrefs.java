package com.haligali.messenger.util;

import androidx.annotation.NonNull;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Profile privacy preferences (own-profile gear screen).
 *
 * <p>Two kinds of settings live here, and the UI must never blur them:
 * <ul>
 *   <li><b>Server-enforced</b> — photo audience and online visibility. The
 *       client applies them through XMPP (vCard publish/unpublish, presence);
 *       ejabberd/mod_blocking enforce the block list server-side.</li>
 *   <li><b>Device-local</b> — read receipts and typing indicators. These are
 *       simply stanzas this client chooses not to send; other Hydra clients
 *       of the same account are unaffected.</li>
 * </ul>
 * Contacts-only audiences are deliberately not offered yet: a vCard photo
 * has no per-contact ACL on ejabberd without a mod_privacy default-list
 * rollout, and offering a label we cannot enforce would be a lie.
 */
public final class PrivacyPrefs {
    private static final String PREFS = "hg_privacy";

    public static final int AUDIENCE_EVERYBODY = 0;
    public static final int AUDIENCE_NOBODY = 1;

    /** Who may start/publish direct messages to this account. */
    public static final int MESSAGE_EVERYBODY = 0;
    public static final int MESSAGE_FRIENDS = 1;
    /** Custom vCard-temp field shared by Hydra clients (default "all"). */
    public static final String VCARD_FIELD = "X-HYDRA-MSG-PRIVACY";

    private PrivacyPrefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Who may fetch the published profile photo from the server vCard. */
    public static int photoAudience(@NonNull Context c) {
        return sp(c).getInt("photo_audience", AUDIENCE_EVERYBODY);
    }

    public static void setPhotoAudience(@NonNull Context c, int audience) {
        sp(c).edit().putInt("photo_audience", audience).apply();
    }

    public static boolean isPhotoHidden(@NonNull Context c) {
        return photoAudience(c) == AUDIENCE_NOBODY;
    }

    /** Online visibility: EVERYBODY sends/remains presence, NOBODY is invisible. */
    public static int onlineAudience(@NonNull Context c) {
        return sp(c).getInt("online_audience", AUDIENCE_EVERYBODY);
    }

    public static void setOnlineAudience(@NonNull Context c, int audience) {
        sp(c).edit().putInt("online_audience", audience).apply();
    }

    public static boolean isOnlineHidden(@NonNull Context c) {
        return onlineAudience(c) == AUDIENCE_NOBODY;
    }

    /**
     * Who may message without a friendship: EVERYBODY (default) or FRIENDS.
     * Stored on the account vCard so all Hydra clients and the web version
     * see the same setting; the local pref mirrors it for fast checks.
     */
    public static int messageAudience(@NonNull Context c) {
        return sp(c).getInt("message_audience", MESSAGE_EVERYBODY);
    }

    public static void setMessageAudience(@NonNull Context c, int audience) {
        sp(c).edit().putInt("message_audience", audience).apply();
    }

    public static boolean isFriendsOnlyMessages(@NonNull Context c) {
        return messageAudience(c) == MESSAGE_FRIENDS;
    }

    /** vCard field value: "friends" or "all". */
    @NonNull public static String messagePrivacyValue(@NonNull Context c) {
        return isFriendsOnlyMessages(c) ? "friends" : "all";
    }

    /** Send XEP-0333 "displayed" chat markers (device-local). Default on. */
    public static boolean isReadReceiptsOn(@NonNull Context c) {
        return sp(c).getBoolean("send_displayed", true);
    }

    public static void setReadReceiptsOn(@NonNull Context c, boolean v) {
        sp(c).edit().putBoolean("send_displayed", v).apply();
    }

    /** Send chat-state "composing" typing indicators (device-local). Default on. */
    public static boolean isTypingOn(@NonNull Context c) {
        return sp(c).getBoolean("send_typing", true);
    }

    public static void setTypingOn(@NonNull Context c, boolean v) {
        sp(c).edit().putBoolean("send_typing", v).apply();
    }
}
