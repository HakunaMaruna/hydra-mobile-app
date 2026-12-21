package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Tracks files downloaded from chats. */
public final class DownloadStore {
    private static final String PREFS = "hg_downloads";
    private static final String KEY = "items";
    private static final int MAX = 30;

    public static final class Item {
        public final String name;
        public final String path;
        public final long time;
        public final String mime;
        public Item(String name, String path, long time, String mime) {
            this.name = name; this.path = path; this.time = time; this.mime = mime;
        }
    }

    private DownloadStore() {}

    @NonNull public static File dir(@NonNull Context ctx) {
        // On Android 10+ scoped storage makes public dirs unreliable; use app-specific external dir.
        // On older Android, prefer public Downloads/hydrachat.
        if (android.os.Build.VERSION.SDK_INT < 29) {
            try {
                File pub = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS);
                File d = new File(pub, "hydrachat");
                if (!d.exists()) //noinspection ResultOfMethodCallIgnored
                    d.mkdirs();
                if (d.exists() && d.canWrite()) return d;
            } catch (Throwable ignored) {}
        }
        File base = ctx.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS);
        if (base == null) base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        File d = new File(base, "hydrachat");
        if (!d.exists()) //noinspection ResultOfMethodCallIgnored
            d.mkdirs();
        return d;
    }

    public static synchronized void add(@NonNull Context ctx, @NonNull String name, @Nullable String path, @Nullable String mime) {
        try {
            List<Item> items = list(ctx);
            ArrayList<Item> out = new ArrayList<>();
            out.add(new Item(name, path, System.currentTimeMillis(), mime));
            for (Item it : items) {
                if (it.path != null && it.path.equals(path)) continue;
                out.add(it);
                if (out.size() >= MAX) break;
            }
            JSONArray arr = new JSONArray();
            for (Item it : out) {
                JSONObject o = new JSONObject();
                o.put("name", it.name);
                o.put("path", it.path);
                o.put("time", it.time);
                o.put("mime", it.mime == null ? "" : it.mime);
                arr.put(o);
            }
            prefs(ctx).edit().putString(KEY, arr.toString()).apply();
        } catch (Throwable ignored) {}
    }

    @NonNull public static synchronized List<Item> list(@NonNull Context ctx) {
        ArrayList<Item> out = new ArrayList<>();
        try {
            String raw = prefs(ctx).getString(KEY, "[]");
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String path = o.optString("path", "");
                String name = o.optString("name", "");
                if (path.isEmpty() || name.isEmpty()) continue;
                out.add(new Item(name, path, o.optLong("time", 0L), o.optString("mime", "")));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
