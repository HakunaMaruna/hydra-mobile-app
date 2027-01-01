package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.List;

/**
 * "Frequently used" emoji and "Recent" stickers for the Telegram-style
 * picker panel. Keys are stored newest-first.
 *
 * <p>Emoji keys: {@code u\u0001<unicode>} for built-ins and
 * {@code e\u0001<packName>\u0001<index>} for custom-emoji pack items.
 * Sticker keys: {@code <packName>\u0001<index>}. Pack name + index stays
 * valid when a pack is reinstalled with new media ids; deleted packs are
 * skipped at resolve time by the picker.
 */
public final class PickerRecent {
    private static final String PREFS = "picker_recent";
    private static final String KEY_EMOJI = "emoji_keys";
    private static final String KEY_STICKERS = "sticker_keys";
    private static final String KEY_FAVORITES = "favorite_stickers";
    private static final int MAX_STORED = 48;
    private static final int MAX_FAVORITES = 10;
    public static final int MAX_FAVORITES_FREE = 5;
    public static final int MAX_FAVORITES_PREMIUM = 10;
    private static final String SEP = "\u0001";

    private PickerRecent() {}

    // ---------------- pure helpers (unit-tested) ----------------

    /** Move {@code key} to the front (dedupe), capped at {@code cap} entries. */
    @NonNull public static List<String> moveToFront(@Nullable List<String> in, @Nullable String key, int cap) {
        ArrayList<String> out = new ArrayList<>();
        if (key != null && !key.isEmpty()) out.add(key);
        if (in != null) {
            for (String k : in) {
                if (k == null || k.isEmpty()) continue;
                if (key != null && key.equals(k)) continue;
                out.add(k);
                if (out.size() >= cap) break;
            }
        }
        while (out.size() > cap) out.remove(out.size() - 1);
        return out;
    }

    /** Toggle {@code key} in a favorites list: present -> removed, absent -> front. */
    @NonNull public static List<String> toggleInList(@Nullable List<String> in, @Nullable String key, int cap) {
        if (key == null || key.isEmpty()) {
            return in == null ? new ArrayList<String>() : new ArrayList<>(in);
        }
        if (in != null && in.contains(key)) {
            ArrayList<String> out = new ArrayList<>();
            for (String k : in) {
                if (k != null && !k.isEmpty() && !key.equals(k)) out.add(k);
            }
            return out;
        }
        return moveToFront(in, key, cap);
    }

    @NonNull public static String emojiKey(@Nullable String unicode) {
        return "u" + SEP + (unicode == null ? "" : unicode);
    }

    @NonNull public static String customEmojiKey(@Nullable String packName, int index) {
        return "e" + SEP + (packName == null ? "" : packName) + SEP + index;
    }

    @NonNull public static String stickerKey(@Nullable String packName, int index) {
        return (packName == null ? "" : packName) + SEP + index;
    }

    // ---------------- storage ----------------

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static List<String> load(Context ctx, String prefKey) {
        ArrayList<String> out = new ArrayList<>();
        try {
            String raw = prefs(ctx).getString(prefKey, null);
            if (raw == null || raw.isEmpty()) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                String k = arr.optString(i, "");
                if (!k.isEmpty()) out.add(k);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void save(Context ctx, String prefKey, List<String> keys) {
        try {
            JSONArray arr = new JSONArray();
            for (String k : keys) arr.put(k);
            prefs(ctx).edit().putString(prefKey, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private static void record(Context ctx, String prefKey, String key) {
        if (ctx == null || key == null || key.isEmpty()) return;
        save(ctx, prefKey, moveToFront(load(ctx, prefKey), key, MAX_STORED));
    }

    public static void recordEmoji(@NonNull Context ctx, @Nullable String unicode) {
        if (unicode == null || unicode.isEmpty()) return;
        record(ctx, KEY_EMOJI, emojiKey(unicode));
    }

    public static void recordCustomEmoji(@NonNull Context ctx, @Nullable String packName, int index) {
        if (packName == null || packName.isEmpty() || index < 0) return;
        record(ctx, KEY_EMOJI, customEmojiKey(packName, index));
    }

    public static void recordSticker(@NonNull Context ctx, @Nullable String packName, int index) {
        if (packName == null || packName.isEmpty() || index < 0) return;
        record(ctx, KEY_STICKERS, stickerKey(packName, index));
    }

    /** Newest-first emoji keys (may be empty on first use). */
    @NonNull public static List<String> emojiKeys(@NonNull Context ctx) {
        return load(ctx, KEY_EMOJI);
    }

    /** Newest-first sticker keys (may be empty). */
    @NonNull public static List<String> stickerKeys(@NonNull Context ctx) {
        return load(ctx, KEY_STICKERS);
    }

    public static void clearEmojis(@NonNull Context ctx) {
        try { prefs(ctx).edit().remove(KEY_EMOJI).apply(); } catch (Throwable ignored) {}
    }

    public static void clearStickers(@NonNull Context ctx) {
        try { prefs(ctx).edit().remove(KEY_STICKERS).apply(); } catch (Throwable ignored) {}
    }

    // ---------------- favorites ("Избранные" section, star rail chip) ----------------

    /** Favorite sticker keys, newest-added first (may be empty). */
    @NonNull public static List<String> favoriteKeys(@NonNull Context ctx) {
        return load(ctx, KEY_FAVORITES);
    }

    public static boolean isFavoriteSticker(@NonNull Context ctx, @Nullable String packName, int index) {
        if (packName == null || packName.isEmpty() || index < 0) return false;
        return favoriteKeys(ctx).contains(stickerKey(packName, index));
    }

    /** Premium detection: reads SharedPreferences "hydra_prefs" key "is_premium" (default false). */
    public static boolean isPremium(@Nullable Context ctx) {
        if (ctx == null) return false;
        try {
            return ctx.getSharedPreferences("hydra_prefs", Context.MODE_PRIVATE)
                    .getBoolean("is_premium", false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Max favorites for this user based on premium status. */
    public static int maxFavorites(@Nullable Context ctx) {
        return isPremium(ctx) ? MAX_FAVORITES_PREMIUM : MAX_FAVORITES_FREE;
    }

    /** Toggle a sticker in favorites; returns the new state (true = now favorite). */
    public static boolean toggleFavoriteSticker(@Nullable Context ctx, @Nullable String packName, int index) {
        if (ctx == null || packName == null || packName.isEmpty() || index < 0) return false;
        String key = stickerKey(packName, index);
        List<String> next = toggleInList(load(ctx, KEY_FAVORITES), key, maxFavorites(ctx));
        save(ctx, KEY_FAVORITES, next);
        return next.contains(key);
    }
}
