package com.haligali.messenger.util;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Local communities: a named group of channels and chats. */
public final class CommunityStore {

    public static final class Community {
        public String id;
        public String name;
        /** Local file path of the space photo, or null. */
        public String photo;
        public final List<String> peers = new ArrayList<>();
    }

    private static final String PREF = "communities";
    private static final String KEY = "list_v1";

    private CommunityStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static synchronized List<Community> list(Context c) {
        List<Community> out = new ArrayList<>();
        if (c == null) return out;
        try {
            JSONArray arr = new JSONArray(prefs(c).getString(KEY, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Community cm = new Community();
                cm.id = o.optString("id", "");
                cm.name = o.optString("name", "");
                String ph = o.optString("photo", "");
                cm.photo = ph.isEmpty() ? null : ph;
                JSONArray peers = o.optJSONArray("peers");
                if (peers != null) {
                    for (int j = 0; j < peers.length(); j++) {
                        String p = peers.optString(j, "");
                        if (!p.isEmpty()) cm.peers.add(p);
                    }
                }
                if (!cm.id.isEmpty()) out.add(cm);
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static void save(Context c, List<Community> items) {
        JSONArray arr = new JSONArray();
        for (Community cm : items) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", cm.id);
                o.put("name", cm.name);
                o.put("photo", cm.photo == null ? "" : cm.photo);
                o.put("peers", new JSONArray(cm.peers));
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        prefs(c).edit().putString(KEY, arr.toString()).apply();
    }

    public static synchronized Community get(Context c, String id) {
        if (id == null) return null;
        for (Community cm : list(c)) if (id.equals(cm.id)) return cm;
        return null;
    }

    public static synchronized Community create(Context c, String name) {
        if (c == null) return null;
        Community cm = new Community();
        cm.id = UUID.randomUUID().toString();
        cm.name = name == null ? "" : name.trim();
        if (cm.name.isEmpty()) cm.name = c.getString(com.haligali.messenger.R.string.community_default_name);
        List<Community> items = list(c);
        items.add(cm);
        save(c, items);
        return cm;
    }

    public static synchronized void delete(Context c, String id) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        List<Community> keep = new ArrayList<>();
        for (Community cm : items) if (!id.equals(cm.id)) keep.add(cm);
        save(c, keep);
    }

    public static synchronized void addPeer(Context c, String id, String peer) {
        if (c == null || id == null || peer == null || peer.isEmpty()) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            if (!cm.peers.contains(peer)) cm.peers.add(peer);
        }
        save(c, items);
    }

    public static synchronized void removePeer(Context c, String id, String peer) {
        if (c == null || id == null || peer == null) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            cm.peers.remove(peer);
        }
        save(c, items);
    }

    public static synchronized void setPhoto(Context c, String id, String path) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.photo = path;
        save(c, items);
    }

    public static synchronized void rename(Context c, String id, String name) {
        if (c == null || id == null || name == null || name.trim().isEmpty()) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.name = name.trim();
        save(c, items);
    }
}
