package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Message reminders ("in an hour", "tomorrow 9:00"). Stored on the device. */
public final class ReminderStore {

    public static final class Item {
        public String id;
        public String peer;
        public String msgId;
        public String title;
        public String preview;
        public long at;     // wall clock, ms
    }

    private static final String PREF = "message_reminders";
    private static final String KEY = "queue_v1";

    private ReminderStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static synchronized List<Item> read(Context c) {
        List<Item> out = new ArrayList<>();
        try {
            String raw = prefs(c).getString(KEY, "[]");
            JSONArray arr = new JSONArray(raw == null ? "[]" : raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Item it = new Item();
                it.id = o.optString("id", "");
                it.peer = o.optString("peer", "");
                it.msgId = o.optString("msgId", "");
                it.title = o.optString("title", "");
                it.preview = o.optString("preview", "");
                it.at = o.optLong("at", 0);
                if (!it.id.isEmpty() && !it.peer.isEmpty()) out.add(it);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static synchronized void write(Context c, List<Item> items) {
        JSONArray arr = new JSONArray();
        for (Item it : items) {
            JSONObject o = new JSONObject();
            try {
                o.put("id", it.id);
                o.put("peer", it.peer);
                o.put("msgId", it.msgId == null ? "" : it.msgId);
                o.put("title", it.title == null ? "" : it.title);
                o.put("preview", it.preview == null ? "" : it.preview);
                o.put("at", it.at);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        prefs(c).edit().putString(KEY, arr.toString()).apply();
    }

    @Nullable public static synchronized Item add(@NonNull Context c, @Nullable String peer, @Nullable String msgId,
                                        @Nullable String title, @Nullable String preview, long at) {
        if (peer == null || peer.isEmpty() || at <= 0) return null;
        Item it = new Item();
        it.id = "r" + System.nanoTime();
        it.peer = peer;
        it.msgId = msgId == null ? "" : msgId;
        it.title = title == null ? "" : title;
        String p = preview == null ? "" : preview;
        if (p.length() > 300) p = p.substring(0, 300) + "…";
        it.preview = p;
        it.at = at;
        List<Item> items = read(c);
        items.add(it);
        write(c, items);
        return it;
    }

    @NonNull public static synchronized List<Item> all(@NonNull Context c) {
        return read(c);
    }

    @Nullable public static synchronized Item get(@NonNull Context c, @Nullable String id) {
        if (id == null) return null;
        for (Item it : read(c)) {
            if (id.equals(it.id)) return it;
        }
        return null;
    }

    public static synchronized void remove(@NonNull Context c, @Nullable String id) {
        if (id == null) return;
        List<Item> items = read(c);
        List<Item> keep = new ArrayList<>();
        for (Item it : items) {
            if (!id.equals(it.id)) keep.add(it);
        }
        write(c, keep);
    }
}
