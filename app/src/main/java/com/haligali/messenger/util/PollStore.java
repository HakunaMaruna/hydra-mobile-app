package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Votes per poll message. Stored on the device; voters are identified by the
 * same key reactions use (bare JID in 1-1 chats, occupant JID in rooms).
 */
public final class PollStore {

    private static final String PREF = "poll_votes";
    private static final String KEY = "votes_v1";
    private static Context appCtx;

    private PollStore() {}

    public static synchronized void init(@Nullable Context ctx) {
        if (ctx != null) appCtx = ctx.getApplicationContext();
    }

    private static SharedPreferences prefs() {
        return appCtx == null ? null : appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    private static JSONObject read() {
        try {
            SharedPreferences sp = prefs();
            if (sp == null) return new JSONObject();
            return new JSONObject(sp.getString(KEY, "{}"));
        } catch (Throwable ignored) {
            return new JSONObject();
        }
    }

    private static void write(JSONObject all) {
        try {
            SharedPreferences sp = prefs();
            if (sp != null) sp.edit().putString(KEY, all.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** Replace one voter's choice with the given option indexes (csv). */
    public static synchronized void applyVote(@Nullable String pollId, @Nullable String voterKey, @Nullable String csv) {
        if (pollId == null || pollId.isEmpty() || voterKey == null || voterKey.isEmpty()) return;
        try {
            JSONObject all = read();
            JSONObject poll = all.optJSONObject(pollId);
            if (poll == null) poll = new JSONObject();
            JSONObject voters = poll.optJSONObject("v");
            if (voters == null) voters = new JSONObject();
            JSONArray idx = new JSONArray();
            if (csv != null) {
                for (String part : csv.split(",")) {
                    String t = part.trim();
                    if (t.isEmpty()) continue;
                    try {
                        int v = Integer.parseInt(t);
                        if (v >= 0 && v < Poll.MAX_OPTIONS) idx.put(v);
                    } catch (Throwable ignored) {}
                }
            }
            if (idx.length() == 0) voters.remove(voterKey);
            else voters.put(voterKey, idx);
            poll.put("v", voters);
            all.put(pollId, poll);
            write(all);
        } catch (Throwable ignored) {}
    }

    /** Option indexes chosen by one voter. */
    @Nullable public static synchronized Set<Integer> votesOf(@Nullable String pollId, @Nullable String voterKey) {
        Set<Integer> out = new LinkedHashSet<>();
        if (pollId == null || voterKey == null) return out;
        try {
            JSONObject voters = read().optJSONObject(pollId);
            if (voters == null) return out;
            JSONArray idx = voters.optJSONObject("v") == null ? null
                    : voters.optJSONObject("v").optJSONArray(voterKey);
            if (idx == null) return out;
            for (int i = 0; i < idx.length(); i++) out.add(idx.optInt(i));
        } catch (Throwable ignored) {}
        return out;
    }

    /** Vote count per option index. */
    public static synchronized int[] counts(@Nullable String pollId, int options) {
        int[] out = new int[Math.max(0, options)];
        if (pollId == null) return out;
        try {
            JSONObject poll = read().optJSONObject(pollId);
            JSONObject voters = poll == null ? null : poll.optJSONObject("v");
            if (voters == null) return out;
            JSONArray names = voters.names();
            if (names == null) return out;
            for (int i = 0; i < names.length(); i++) {
                JSONArray idx = voters.optJSONArray(names.optString(i));
                if (idx == null) continue;
                for (int j = 0; j < idx.length(); j++) {
                    int v = idx.optInt(j);
                    if (v >= 0 && v < out.length) out[v]++;
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** Number of people who voted. */
    public static synchronized int voters(@Nullable String pollId) {
        if (pollId == null) return 0;
        try {
            JSONObject poll = read().optJSONObject(pollId);
            JSONObject voters = poll == null ? null : poll.optJSONObject("v");
            return voters == null ? 0 : voters.length();
        } catch (Throwable ignored) {
            return 0;
        }
    }
}
