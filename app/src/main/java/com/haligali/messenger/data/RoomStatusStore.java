package com.haligali.messenger.data;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.util.ChannelSettings;
import com.haligali.messenger.util.DiagLog;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Хранилище статусов комнат: deleted / banned / метаданные (title, description, tags).
 * Вынесено из {@link ChatStore} для разделения ответственности (пункт 2.1.4.b плана ремедиации). */
public final class RoomStatusStore {

    private static final Map<String, Long> deletedUntil = new HashMap<>();
    private static final Map<String, Long> bannedUntil = new HashMap<>();
    private static Context appCtx = null;

    private RoomStatusStore() {}

    public static synchronized void init(Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    /** Called by XMPP room-event listener when the server destroys a room. */
    public static synchronized void markDeleted(@NonNull String peer, long ts) {
        if (peer == null) return;
        deletedUntil.put(peer, ts);
        bannedUntil.remove(peer);
        notifyChanged();
    }

    /** Called by XMPP room-event listener when the server bans a room. */
    public static synchronized void markBanned(@NonNull String peer, long ts) {
        if (peer == null) return;
        bannedUntil.put(peer, ts);
        deletedUntil.remove(peer);
        notifyChanged();
    }

    public static synchronized boolean isDeleted(@Nullable String peer) {
        return peer != null && deletedUntil.containsKey(peer);
    }

    public static synchronized void unmarkDeleted(@Nullable String peer) {
        if (peer == null) return;
        deletedUntil.remove(peer);
        notifyChanged();
    }

    public static synchronized boolean isBanned(@Nullable String peer) {
        return peer != null && bannedUntil.containsKey(peer);
    }

    /** Apply server-sent room settings (title, description, tags, …) from a room event. */
    public static synchronized void updateRoomMeta(@Nullable String peer, @Nullable JSONObject fields) {
        if (peer == null || fields == null || appCtx == null) return;
        if (fields.has("title")) {
            try { setTitle(peer, fields.getString("title")); } catch (Throwable ignored) {}
        }
        if (fields.has("description")) {
            try {
                String desc = fields.getString("description");
                ChannelSettings.setDescription(appCtx, peer, desc);
            } catch (Throwable ignored) {}
        }
        if (fields.has("tags")) {
            try {
                JSONArray arr = fields.getJSONArray("tags");
                List<String> tags = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) tags.add(arr.getString(i));
                ChannelSettings.setTags(appCtx, peer, tags);
            } catch (Throwable ignored) {}
        }
        notifyChanged();
    }

    private static void setTitle(String peer, String title) {
        // タイトルはChatStore.titlesに保存されているため、ここではログのみ。
        // Фактическое хранение заголовка остаётся в ChatStore.
        DiagLog.i("ROOM_STATUS", "title update requested for " + peer + ": " + title);
    }

    private static void notifyChanged() {
        // ChatStore.notifyChanged() вызывается извне (в XmppManager после обработки события).
    }
}
