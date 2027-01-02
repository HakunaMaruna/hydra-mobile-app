package com.haligali.messenger.data;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.NonNull;

import com.haligali.messenger.db.AppDatabase;
import com.haligali.messenger.util.AvatarStore;
import com.haligali.messenger.util.BotPreviewLoader;
import com.haligali.messenger.util.DiagLog;
import com.haligali.messenger.util.ProfileNameStore;
import com.haligali.messenger.util.RoleStore;

import java.io.File;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Wipes every piece of local account state when the user logs out or switches
 * to another account on the same device.
 *
 * <p>Deleting the Room files and some preferences is not enough: ChatStore and
 * a few other stores keep static in-memory caches for the whole process, and
 * Room keeps the SQLite connection open even after its files are unlinked.
 * Without this reset a newly registered account on the same device opened the
 * previous user's chats/profile until the app process was killed.</p>
 */
public final class AccountDataReset {

    /**
     * Device-wide preferences that are not tied to an account. Everything
     * else (including dynamically named miniapp prefs) is cleared.
     */
    private static final Set<String> KEEP_PREFS = new HashSet<>(Arrays.asList(
            "haligali_theme", // theme + font scale
            "haligali_font",  // legacy font preference
            "hg_updates",     // update checker state
            "ui_prefs",       // icon pack / UI scale
            "hg_media",       // autoplay / sounds
            "hg_cache",       // cache size limit
            "hg_metrics"      // install id / diagnostics consent
    ));

    /** Fallback list used if the shared_prefs directory cannot be listed. */
    private static final String[] KNOWN_ACCOUNT_PREFS = new String[]{
            "haligali_prefs", "haligali_keys", "hg_pending_controls", "omemo_device",
            "omemo_trust", "tombstones", "chat_store", "deleted_msgs", "deleted_chats",
            "cleared_chats", "chat_folders", "chat_pins", "chat_mute", "chat_drafts",
            "message_reminders", "scheduled_msgs", "poll_votes", "pinned_msgs",
            "communities", "friends", "hg_blocked", "hg_profile", "hg_profile_bio",
            "hg_profile_names", "profile", "hg_privacy", "hg_roles", "hg_last_seen",
            "hg_room_status", "hg_channels", "hg_channel_links", "channel_invites",
            "hg_chat_wallpapers", "hg_wallpaper", "wall_prefs", "space_personal",
            "sticker_packs", "post_views", "picker_recent", "bot_favorites",
            "hg_downloads", "hydra_up", "hydra_fcm", "widget_catalog",
            "miniapp_widgets", "miniapp_installed", "miniapp_ratings", "miniapp_catalog"
    };

    private AccountDataReset() {}

    static boolean keepPref(@NonNull String name) {
        return KEEP_PREFS.contains(name);
    }

    /** Reset all static stores, close Room, clear account prefs and delete account files. */
    public static void reset(@NonNull Context ctx) {
        reset(ctx, "unspecified");
    }

    /**
     * Same as {@link #reset(Context)}, with a reason recorded in diagnostics
     * so a lost display name/profile can be traced to the exact reset path.
     */
    public static void reset(@NonNull Context ctx, @NonNull String reason) {
        Context app = ctx.getApplicationContext();
        DiagLog.i("ACCOUNT", "resetting local account data reason=" + reason);
        // Clear in-memory stores first so nothing can repopulate Room from old
        // threads while the database is being closed.
        ChatStore.reset();
        RoomStatusStore.reset();
        ProfileNameStore.reset();
        AvatarStore.clearMemoryCache();
        BotPreviewLoader.clearAll();
        RoleStore.reset();

        // Close the open SQLite connection before deleting its files. An open
        // Room singleton would otherwise keep serving old rows or fail on
        // deleted file descriptors after the next login.
        AppDatabase.reset();

        clearAccountPrefs(app, reason);
        try {
            File dbDir = app.getDatabasePath("haligali.db").getParentFile();
            if (dbDir != null && dbDir.isDirectory()) {
                File[] fs = dbDir.listFiles();
                if (fs != null) for (File f : fs) deleteRecursively(f);
            }
        } catch (Exception ignored) {}
        try { deleteRecursively(new File(app.getFilesDir(), "outgoing")); } catch (Exception ignored) {}
        try { deleteRecursively(app.getCacheDir()); } catch (Exception ignored) {}
        try { deleteRecursively(app.getFilesDir()); } catch (Exception ignored) {}
    }

    private static void clearAccountPrefs(@NonNull Context app, @NonNull String reason) {
        Set<String> names = new HashSet<>(Arrays.asList(KNOWN_ACCOUNT_PREFS));
        try {
            File dir = new File(app.getApplicationInfo().dataDir, "shared_prefs");
            String[] files = dir.list();
            if (files != null) {
                for (String f : files) {
                    if (f.endsWith(".xml")) names.add(f.substring(0, f.length() - 4));
                }
            }
        } catch (Exception ignored) {}
        int cleared = 0;
        boolean displayNameCleared = false;
        for (String name : names) {
            if (name == null || name.isEmpty() || keepPref(name)) continue;
            try {
                SharedPreferences sp = app.getSharedPreferences(name, Context.MODE_PRIVATE);
                if ("hg_profile".equals(name) && sp.contains("display_name")) {
                    displayNameCleared = true;
                }
                // commit() so an old in-flight write cannot land after the clear.
                sp.edit().clear().commit();
                cleared++;
            } catch (Exception e) {
                DiagLog.w("ACCOUNT", "failed to clear prefs " + name + ": " + e);
            }
        }
        if (displayNameCleared) {
            DiagLog.w("ACCOUNT", "cleared saved display_name reason=" + reason);
        }
        DiagLog.i("ACCOUNT", "cleared account prefs count=" + cleared + " reason=" + reason);
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) for (File c : children) deleteRecursively(c);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
