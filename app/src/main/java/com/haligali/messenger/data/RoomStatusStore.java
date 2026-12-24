package com.haligali.messenger.data;

import android.content.Context;
import android.content.SharedPreferences;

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

/** Хранилище статусов комнат: deleted / banned / метаданные (title, description, tags),
 *  число участников и своя роль.
 *  Вынесено из {@link ChatStore} для разделения ответственности (пункт 2.1.4.b плана ремедиации).
 *
 *  <p>Каждое серверное событие несёт {@code ts}. Событие применяется, только если оно
 *  новее последнего применённого для этой комнаты ({@link RoomEventRules#isNewer}).
 *  Состояние пишется в SharedPreferences, поэтому значение переживает смерть процесса:
 *  события, доставленные сервером после перезапуска, применяются к уже сохранённому
 *  состоянию (пункты 4.2.4 и 4.2.5).
 */
public final class RoomStatusStore {

    private static final String PREFS = "hg_room_status";
    private static final Map<String, Long> deletedUntil = new HashMap<>();
    private static final Map<String, Long> bannedUntil = new HashMap<>();
    private static final Map<String, Long> eventTs = new HashMap<>();
    private static final Map<String, Integer> memberCounts = new HashMap<>();
    private static final Map<String, String> ownRoles = new HashMap<>();
    private static Context appCtx = null;
    private static boolean loaded = false;

    private RoomStatusStore() {}

    /** Статусы deleted/banned относятся только к комнатам (MUC), не к личным чатам.
     *  Личный чат нельзя «удалить на сервере», а оставшийся флаг del|peer навсегда
     *  скрывал бы его из списка чатов (ConversationCache). */
    public static boolean isRoomPeer(@Nullable String peer) {
        return peer != null && peer.toLowerCase(java.util.Locale.ROOT).contains("conference");
    }

    public static synchronized void init(@Nullable Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
        load();
    }

    /** Called by XMPP room-event listener when the server destroys a room. */
    public static synchronized void markDeleted(@NonNull String peer, long ts) {
        if (peer == null || !isRoomPeer(peer)) return;
        if (!accept(peer, ts)) return;
        deletedUntil.put(peer, ts);
        bannedUntil.remove(peer);
        persistFlag("del", peer, true);
        notifyChanged();
    }

    /** Called by XMPP room-event listener when the server bans a room. */
    public static synchronized void markBanned(@NonNull String peer, long ts) {
        if (peer == null || !isRoomPeer(peer)) return;
        if (!accept(peer, ts)) return;
        bannedUntil.put(peer, ts);
        deletedUntil.remove(peer);
        persistFlag("ban", peer, true);
        notifyChanged();
    }

    public static synchronized boolean isDeleted(@Nullable String peer) {
        load();
        return isRoomPeer(peer) && deletedUntil.containsKey(peer);
    }

    public static synchronized void unmarkDeleted(@Nullable String peer) {
        if (peer == null) return;
        deletedUntil.remove(peer);
        persistFlag("del", peer, false);
        notifyChanged();
    }

    public static synchronized boolean isBanned(@Nullable String peer) {
        load();
        return isRoomPeer(peer) && bannedUntil.containsKey(peer);
    }

    /** Last applied event timestamp for a room (0 = none). */
    public static synchronized long lastEventTs(@Nullable String peer) {
        load();
        Long ts = peer == null ? null : eventTs.get(peer);
        return ts == null ? 0L : ts;
    }

    /** Participant count from live events; -1 when no event has been applied yet. */
    public static synchronized int memberCount(@Nullable String peer) {
        load();
        Integer n = peer == null ? null : memberCounts.get(peer);
        return n == null ? -1 : n;
    }

    /** Own role in the room as reported by a role event ("" when unknown). */
    @Nullable public static synchronized String ownRole(@Nullable String peer) {
        load();
        String role = peer == null ? null : ownRoles.get(peer);
        return role == null ? "" : role;
    }

    /** Apply a member_joined event. {@code serverCount} < 0 means "not sent". */
    public static synchronized void markMemberJoined(@Nullable String peer, long ts, int serverCount) {
        if (peer == null) return;
        if (!accept(peer, ts)) return;
        int next = RoomEventRules.countAfterJoin(memberCount(peer), serverCount);
        storeCount(peer, next);
    }

    /** Apply a member_left event. {@code serverCount} < 0 means "not sent". */
    public static synchronized void markMemberLeft(@Nullable String peer, long ts, int serverCount) {
        if (peer == null) return;
        if (!accept(peer, ts)) return;
        int next = RoomEventRules.countAfterLeave(memberCount(peer), serverCount);
        storeCount(peer, next);
    }

    /** Apply a role_changed event. An empty role is ignored. */
    public static synchronized void setOwnRole(@Nullable String peer, @Nullable String role, long ts) {
        if (peer == null || role == null || role.isEmpty()) return;
        if (!accept(peer, ts)) return;
        ownRoles.put(peer, role.trim().toUpperCase(java.util.Locale.ROOT));
        if (appCtx != null) prefs().edit().putString(key("role", peer), ownRoles.get(peer)).apply();
        notifyChanged();
    }

    /** Apply server-sent room settings (title, description, tags, …) from a room event. */
    public static synchronized void updateRoomMeta(@Nullable String peer, @Nullable JSONObject fields) {
        updateRoomMeta(peer, fields, 0L);
    }

    /** Apply room settings, ignoring events older than the last applied one. */
    public static synchronized void updateRoomMeta(@Nullable String peer, @Nullable JSONObject fields, long ts) {
        if (peer == null || fields == null || appCtx == null) return;
        load();
        if (!accept(peer, ts)) return;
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

    // ---- internals ----

    /** Remember the event timestamp. False means the event is a replay. */
    private static boolean accept(String peer, long ts) {
        load();
        long prev = lastEventTs(peer);
        if (!RoomEventRules.isNewer(ts, prev)) return false;
        long next = Math.max(prev, ts);
        if (next > 0L) {
            eventTs.put(peer, next);
            if (appCtx != null) prefs().edit().putLong(key("ts", peer), next).apply();
        }
        return true;
    }

    private static void storeCount(String peer, int count) {
        if (count < 0) return;
        memberCounts.put(peer, count);
        if (appCtx != null) prefs().edit().putInt(key("mc", peer), count).apply();
        notifyChanged();
    }

    private static void setTitle(String peer, String title) {
        // Заголовок хранится в ChatStore; здесь только запись через него.
        try {
            ChatStore.setTitle(peer, title);
        } catch (Throwable t) {
            DiagLog.w("ROOM_STATUS", "title update failed for " + peer + ": " + t);
        }
    }

    private static void notifyChanged() {
        try { ChatStore.notifyListeners(); } catch (Throwable ignored) {}
    }

    private static SharedPreferences prefs() {
        return appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String key(String kind, String peer) {
        return kind + "|" + (peer == null ? "" : peer);
    }

    private static void persistFlag(String kind, String peer, boolean on) {
        if (appCtx == null) return;
        prefs().edit().putBoolean(key(kind, peer), on).apply();
    }

    /** Load saved state once: events applied before a restart stay applied. */
    private static void load() {
        if (loaded || appCtx == null) return;
        loaded = true;
        try {
            SharedPreferences p = prefs();
            for (Map.Entry<String, ?> e : p.getAll().entrySet()) {
                String k = e.getKey();
                int bar = k.indexOf('|');
                if (bar <= 0) continue;
                String kind = k.substring(0, bar);
                String peer = k.substring(bar + 1);
                if (peer.isEmpty()) continue;
                Object v = e.getValue();
                if ("ts".equals(kind) && v instanceof Long) {
                    eventTs.put(peer, (Long) v);
                } else if ("mc".equals(kind) && v instanceof Integer) {
                    memberCounts.put(peer, (Integer) v);
                } else if ("role".equals(kind) && v instanceof String) {
                    ownRoles.put(peer, (String) v);
                } else if ("del".equals(kind) && Boolean.TRUE.equals(v)) {
                    deletedUntil.put(peer, eventTs.containsKey(peer) ? eventTs.get(peer) : 0L);
                } else if ("ban".equals(kind) && Boolean.TRUE.equals(v)) {
                    bannedUntil.put(peer, eventTs.containsKey(peer) ? eventTs.get(peer) : 0L);
                }
            }
        } catch (Throwable t) {
            DiagLog.w("ROOM_STATUS", "state load failed: " + t);
        }
    }
}
