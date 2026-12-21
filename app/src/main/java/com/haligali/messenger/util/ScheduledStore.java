package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Messages the user asked to send later. Stored on the device, sent when due. */
public final class ScheduledStore {

    public static final class Item {
        public String id;
        public String peer;
        public String text; // HTML subset, same as a normal send
        public long at;     // wall clock, ms
    }

    private static final String PREF = "scheduled_msgs";
    private static final String KEY = "queue_v1";

    private ScheduledStore() {}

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
                it.text = o.optString("text", "");
                it.at = o.optLong("at", 0);
                if (!it.id.isEmpty() && !it.peer.isEmpty() && !it.text.isEmpty()) out.add(it);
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
                o.put("text", it.text);
                o.put("at", it.at);
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        prefs(c).edit().putString(KEY, arr.toString()).apply();
    }

    @NonNull public static synchronized String add(@NonNull Context c, @Nullable String peer, @Nullable String text, long at) {
        if (peer == null || text == null || text.isEmpty()) return "";
        List<Item> items = read(c);
        Item it = new Item();
        it.id = Long.toString(System.nanoTime());
        it.peer = peer;
        it.text = text;
        it.at = at;
        items.add(it);
        write(c, items);
        return it.id;
    }

    @NonNull public static synchronized List<Item> all(@NonNull Context c) {
        return read(c);
    }

    @NonNull public static synchronized List<Item> forPeer(@NonNull Context c, @Nullable String peer) {
        List<Item> out = new ArrayList<>();
        for (Item it : read(c)) {
            if (it.peer != null && it.peer.equals(peer)) out.add(it);
        }
        return out;
    }

    @NonNull public static synchronized List<Item> due(@NonNull Context c, long now) {
        List<Item> out = new ArrayList<>();
        for (Item it : read(c)) {
            if (it.at > 0 && it.at <= now) out.add(it);
        }
        return out;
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

    public static synchronized boolean hasForPeer(@NonNull Context c, @NonNull String peer) {
        return !forPeer(c, peer).isEmpty();
    }
}
