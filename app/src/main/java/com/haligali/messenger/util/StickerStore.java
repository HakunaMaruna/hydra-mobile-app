package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import com.haligali.messenger.R;
import androidx.annotation.Nullable;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Sticker packs.
 *
 * <p>A pack contains {@link Sticker} items of three kinds:
 * <ul>
 *   <li>{@code emoji} — a single emoji character (shown large),</li>
 *   <li>{@code image} — an image sticker (bundled drawable name or remote
 *       encrypted-media URL + key),</li>
 *   <li>{@code video} — a short video sticker.</li>
 * </ul>
 *
 * <p>Users can install packs from a link (JSON manifest) and share their own
 * packs as a {@code haligali://stickerpack?d=...} deep link.
 */
public final class StickerStore {
    /** Monotonic version bumped when installed sets change (for Compose re-read). */
    public static volatile int packsVersion = 0;
    private static final String PREFS = "sticker_packs";
    /** In-memory catalog cache (TTL 5 min). */
    private static final long CACHE_TTL_MS = 300000L;
    private static volatile List<String[]> cachedCatalog = null;
    private static volatile long cachedCatalogAt = 0L;
    private StickerStore() {}

    /** Returns cached catalog if fresh, otherwise null. */
    public static List<String[]> getCachedCatalog() {
        List<String[]> c = cachedCatalog;
        if (c == null) return null;
        if (System.currentTimeMillis() - cachedCatalogAt > CACHE_TTL_MS) return null;
        return new ArrayList<>(c);
    }

    /** Store catalog in cache. */
    public static void setCachedCatalog(List<String[]> v) {
        cachedCatalog = (v == null) ? null : new ArrayList<>(v);
        cachedCatalogAt = System.currentTimeMillis();
    }

    /** Built-in image stickers (bundled drawables).
     *  sticker_07..sticker_82 by PTKDev (Patryk Rzucidlo), CC BY-NC 4.0,
     *  https://github.com/ptkdev/ptkdev-stickers */
    public static final String[] BUILTIN_IMAGE_STICKERS = new String[]{
            "sticker_01", "sticker_02", "sticker_03", "sticker_04", "sticker_05", "sticker_06",
            "sticker_07", "sticker_08", "sticker_09", "sticker_10", "sticker_11", "sticker_12",
            "sticker_13", "sticker_14", "sticker_15", "sticker_16", "sticker_17", "sticker_18",
            "sticker_19", "sticker_20", "sticker_21", "sticker_22", "sticker_23", "sticker_24",
            "sticker_25", "sticker_26", "sticker_27", "sticker_28", "sticker_29", "sticker_30",
            "sticker_31", "sticker_32", "sticker_33", "sticker_34", "sticker_35", "sticker_36",
            "sticker_37", "sticker_38", "sticker_39", "sticker_40", "sticker_41", "sticker_42",
            "sticker_43", "sticker_44", "sticker_45", "sticker_46", "sticker_47", "sticker_48",
            "sticker_49", "sticker_50", "sticker_51", "sticker_52", "sticker_53", "sticker_54",
            "sticker_55", "sticker_56", "sticker_57", "sticker_58", "sticker_59", "sticker_60",
            "sticker_61", "sticker_62", "sticker_63", "sticker_64", "sticker_65", "sticker_66",
            "sticker_67", "sticker_68", "sticker_69", "sticker_70", "sticker_71", "sticker_72",
            "sticker_73", "sticker_74", "sticker_75", "sticker_76", "sticker_77", "sticker_78",
            "sticker_79", "sticker_80", "sticker_81", "sticker_82"
    };

    public static final class Sticker {
        public final String type;   // emoji | image | video
        public final String value;  // emoji char or drawable resource name
        public final String url;    // remote media url (encrypted store) or http url
        public final String key;    // base64 media key
        public final String mime;
        public final String name;
        /** Custom-emoji alt char this image replaces in text (emoji packs). */
        public final String alt;
        /** Search keywords, comma-separated. */
        public final String keywords;

        public Sticker(String type, String value, String url, String key, String mime, String name) {
            this(type, value, url, key, mime, name, null, null);
        }

        public Sticker(String type, String value, String url, String key, String mime, String name,
                       String alt, String keywords) {
            this.type = type == null ? "emoji" : type;
            this.value = value;
            this.url = url;
            this.key = key;
            this.mime = mime;
            this.name = name;
            this.alt = alt;
            this.keywords = keywords;
        }

        @NonNull public static Sticker emoji(@NonNull String e) { return new Sticker("emoji", e, null, null, null, null); }
        @NonNull public static Sticker drawable(@NonNull String resName) { return new Sticker("image", resName, null, null, "image/jpeg", null); }
        @NonNull public static Sticker remoteImage(@NonNull String url, @NonNull String key, @Nullable String mime, @NonNull String name) {
            return new Sticker("image", null, url, key, mime == null ? "image/jpeg" : mime, name);
        }
        @NonNull public static Sticker remoteVideo(@NonNull String url, @NonNull String key, @Nullable String mime, @NonNull String name) {
            return new Sticker("video", null, url, key, mime == null ? "video/mp4" : mime, name);
        }

        @NonNull public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("type", type);
                if (value != null) o.put("value", value);
                if (url != null) o.put("url", url);
                if (key != null) o.put("key", key);
                if (mime != null) o.put("mime", mime);
                if (name != null) o.put("name", name);
                if (alt != null && !alt.trim().isEmpty()) o.put("alt", alt.trim());
                if (keywords != null && !keywords.trim().isEmpty()) o.put("keywords", keywords.trim());
            } catch (Throwable ignored) {}
            return o;
        }

        @Nullable public static Sticker fromJson(@NonNull Object raw) {
            if (raw instanceof String) {
                String s = ((String) raw).trim();
                if (s.isEmpty()) return null;
                // Back-compat: plain emoji string.
                if (!s.startsWith("{")) return new Sticker("emoji", s, null, null, null, null);
                try { return fromJson(new JSONObject(s)); } catch (Throwable ignored) { return new Sticker("emoji", s, null, null, null, null); }
            }
            if (raw instanceof JSONObject) {
                JSONObject o = (JSONObject) raw;
                String type = o.optString("type", "");
                if (type.isEmpty()) {
                    // Infer from fields.
                    if (o.has("url")) {
                        String mime = o.optString("mime", "");
                        type = mime.startsWith("video") ? "video" : "image";
                    } else {
                        type = "emoji";
                    }
                }
                String value = o.optString("value", null);
                if (value != null && value.isEmpty()) value = null;
                String url = o.optString("url", null);
                if (url != null && url.isEmpty()) url = null;
                String key = o.optString("key", null);
                if (key != null && key.isEmpty()) key = null;
                String mime = o.optString("mime", null);
                if (mime != null && mime.isEmpty()) mime = null;
                String name = o.optString("name", null);
                if (name != null && name.isEmpty()) name = null;
                String alt = o.optString("alt", null);
                if (alt != null && alt.isEmpty()) alt = null;
                String keywords = o.optString("keywords", null);
                if (keywords != null && keywords.isEmpty()) keywords = null;
                return new Sticker(type, value, url, key, mime, name, alt, keywords);
            }
            return null;
        }
    }

    public static final class Pack {
        public final String name;
        public final List<Sticker> items;
        public final boolean builtIn;
        /** Server id of a published pack (null for local-only / inline links). */
        public String id;
        /** Short description shown in the preview card. */
        public String description;
        /** Install counter reported by the server. */
        public int installs;
        /** Pack kind: "regular" stickers or "emoji" custom-emoji set. */
        public String type = "regular";
        /** Author JID (bare) for user/bot-created packs, "" when unknown. */
        public String author = "";

        public Pack(String name, List<Sticker> items, boolean builtIn) {
            this(name, items, builtIn, null, null, 0);
        }

        public Pack(String name, List<Sticker> items, boolean builtIn,
                    String id, String description, int installs) {
            this.name = name;
            this.items = items == null ? new ArrayList<Sticker>() : items;
            this.builtIn = builtIn;
            this.id = id;
            this.description = description;
            this.installs = installs;
        }
    }

    /** Built-in pack first, then everything the user installed from links. */
    @NonNull public static List<Pack> packs(@NonNull Context ctx) {
        ArrayList<Pack> out = new ArrayList<>();
        // Built-in image stickers.
        ArrayList<Sticker> base = new ArrayList<>();
        for (String r : BUILTIN_IMAGE_STICKERS) base.add(Sticker.drawable(r));
        out.add(new Pack(Str.get(R.string.sticker_pack_default), base, true));

        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", Str.get(R.string.sticker_pack_untitled));
                JSONArray items = o.optJSONArray("items");
                if (items == null) continue;
                ArrayList<Sticker> list = new ArrayList<>();
                for (int j = 0; j < items.length(); j++) {
                    Sticker s = Sticker.fromJson(items.opt(j));
                    if (s != null) list.add(s);
                }
                if (!list.isEmpty()) {
                    Pack pk = new Pack(name, list, false,
                            emptyToNull(o.optString("id", null)),
                            emptyToNull(o.optString("description", null)),
                            o.optInt("installs", 0));
                    String t = o.optString("type", "");
                    pk.type = "emoji".equals(t) ? "emoji" : "regular";
                    String au = o.optString("author", "");
                    pk.author = au == null ? "" : au.trim();
                    out.add(pk);
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** Find a sticker pack by name (case-insensitive). Returns null if not found. */
    @Nullable public static Pack findPackByName(@NonNull Context ctx, @Nullable String name) {
        if (name == null || name.isEmpty()) return null;
        String target = name.trim().toLowerCase(java.util.Locale.ROOT);
        for (Pack pk : packs(ctx)) {
            if (pk.name != null && pk.name.toLowerCase(java.util.Locale.ROOT).equals(target)) {
                return pk;
            }
        }
        return null;
    }

    private static String emptyToNull(String s) {
        return s == null || s.trim().isEmpty() ? null : s.trim();
    }

    /**
     * Install (or update) a pack. Importing the same archive twice used to
     * fail with "не удалось загрузить набор" because a name match returned
     * false; now a same-id/same-name pack is replaced in place and the call
     * still reports success.
     */
    public static boolean addPack(@Nullable Context ctx, @Nullable Pack pack) {
        if (ctx == null || pack == null) return false;
        String name = pack.name == null ? "" : pack.name.trim();
        if (name.isEmpty() || pack.items == null || pack.items.isEmpty()) return false;
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            JSONArray list = new JSONArray();
            for (Sticker s : pack.items) if (s != null) list.put(s.toJson());
            if (list.length() == 0) return false;

            JSONObject entry = new JSONObject();
            entry.put("name", name);
            entry.put("items", list);
            if (pack.id != null && !pack.id.trim().isEmpty()) entry.put("id", pack.id.trim());
            if (pack.description != null && !pack.description.trim().isEmpty()) {
                entry.put("description", pack.description.trim());
            }
            if (pack.installs > 0) entry.put("installs", pack.installs);
            if ("emoji".equals(pack.type)) entry.put("type", "emoji");
            if (pack.author != null && !pack.author.trim().isEmpty()) {
                entry.put("author", pack.author.trim());
            }

            int replaceAt = -1;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                boolean sameId = pack.id != null && !pack.id.trim().isEmpty()
                        && pack.id.trim().equals(o.optString("id", ""));
                boolean sameName = name.equalsIgnoreCase(o.optString("name", ""));
                if (sameId || sameName) { replaceAt = i; break; }
            }
            JSONArray next = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                if (i == replaceAt) next.put(entry);
                else next.put(arr.opt(i));
            }
            if (replaceAt < 0) next.put(entry);
            prefs(ctx).edit().putString("packs", next.toString()).apply();
            packsVersion++;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean addPack(@NonNull Context ctx, @NonNull String name, @NonNull List<Sticker> items) {
        return addPack(ctx, new Pack(name, items, false));
    }

    /** Persist the server id / description / install counter for an installed pack. */
    public static void updatePackMeta(@Nullable Context ctx, @Nullable String name, @Nullable String id,
                                      @Nullable String description, int installs) {
        if (ctx == null || name == null) return;
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || !name.equalsIgnoreCase(o.optString("name", ""))) continue;
                if (id != null && !id.trim().isEmpty()) o.put("id", id.trim());
                if (description != null && !description.trim().isEmpty()) {
                    o.put("description", description.trim());
                }
                if (installs > 0) o.put("installs", installs);
                changed = true;
                break;
            }
            if (changed) prefs(ctx).edit().putString("packs", arr.toString()).apply();
        } catch (Throwable ignored) {}
    }


    public static void removePack(@NonNull Context ctx, @NonNull String name) {
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !name.equalsIgnoreCase(o.optString("name"))) keep.put(o);
            }
            prefs(ctx).edit().putString("packs", keep.toString()).apply();
            packsVersion++;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "removePack failed: " + t);
        }
    }

    /** Remove an installed pack by its server id (used after an uninstall). */
    public static void removePackById(@NonNull Context ctx, @Nullable String id) {
        if (id == null || id.trim().isEmpty()) return;
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                if (id.trim().equals(o.optString("id", ""))) continue;
                keep.put(o);
            }
            prefs(ctx).edit().putString("packs", keep.toString()).apply();
            packsVersion++;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "removePackById failed: " + t);
        }
    }

    /** Custom-emoji pack: explicit emoji type or every item is a plain glyph. */
    public static boolean isEmojiPack(@Nullable Pack p) {
        if (p == null) return false;
        if ("emoji".equals(p.type)) return true;
        if (p.items == null || p.items.isEmpty()) return false;
        for (Sticker s : p.items) {
            if (s != null && !isEmojiGlyphSticker(s)) return false;
        }
        return true;
    }

    /** A sticker that is just a unicode emoji glyph (no media). */
    public static boolean isEmojiGlyphSticker(@Nullable Sticker s) {
        return s != null && "emoji".equals(s.type) && s.url == null && s.value != null;
    }

    /**
     * Resolve a sticker's local file for the Compose panel: decrypts encrypted
     * media (url + key) with the shared MediaStore path, or caches a plain
     * http(s) URL. Returns null on failure. Call from a background thread.
     */
    @Nullable public static java.io.File cacheStickerFile(@Nullable Context ctx, @Nullable String url,
                                                           @Nullable String key, @Nullable String name) {
        if (ctx == null || url == null || url.trim().isEmpty()) return null;
        try {
            if (key != null && !key.trim().isEmpty()) {
                return com.haligali.messenger.util.MediaStore.downloadDecrypted(
                        ctx, url, key, (name == null || name.isEmpty()) ? "sticker" : name);
            }
            java.io.File dir = new java.io.File(ctx.getCacheDir(), "sticker-cache");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            String safe = (name == null || name.trim().isEmpty() ? "img" : name)
                    .replaceAll("[^A-Za-z0-9._-]", "_");
            java.io.File out = new java.io.File(dir,
                    Math.abs((url + "|" + safe).hashCode()) + "_" + safe);
            if (out.exists() && out.length() > 0) return out;
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                    com.haligali.messenger.util.MediaStore.normalizeDownloadUrl(url)).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            try (java.io.InputStream in = c.getInputStream();
                 java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
            }
            return out.length() > 0 ? out : null;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "cacheStickerFile failed: " + t);
            return null;
        }
    }

    /** Serialize a pack into a JSON manifest. */
    @NonNull public static JSONObject toJson(@NonNull Pack pack) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", pack.name);
            o.put("v", 2);
            if (pack.description != null && !pack.description.trim().isEmpty()) {
                o.put("description", pack.description.trim());
            }
            if (pack.id != null && !pack.id.trim().isEmpty()) o.put("id", pack.id.trim());
            if ("emoji".equals(pack.type)) o.put("type", "emoji");
            if (pack.author != null && !pack.author.trim().isEmpty()) {
                o.put("author", pack.author.trim());
            }
            JSONArray items = new JSONArray();
            for (Sticker s : pack.items) items.put(s.toJson());
            o.put("items", items);
        } catch (Throwable ignored) {}
        return o;
    }

    /** Parse a pack from a JSON manifest. Returns null on failure. */
    @Nullable public static Pack fromJsonManifest(@Nullable JSONObject o) {
        if (o == null) return null;
        String name = o.optString("name", Str.get(R.string.sticker_pack_untitled));
        JSONArray items = o.optJSONArray("items");
        if (items == null) items = o.optJSONArray("stickers");
        if (items == null) return null;
        ArrayList<Sticker> list = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            Object raw = items.opt(i);
            Sticker s = Sticker.fromJson(raw);
            if (s != null) list.add(s);
        }
        if (list.isEmpty()) return null;
        Pack pk = new Pack(name, list, false,
                emptyToNull(o.optString("id", null)),
                emptyToNull(o.optString("description", null)),
                o.optInt("installs", 0));
        pk.type = "emoji".equals(o.optString("type", "")) ? "emoji" : "regular";
        String au = o.optString("author", "");
        pk.author = au == null ? "" : au.trim();
        return pk;
    }

    /** Build a deep link that installs this pack. Published packs use the
     *  short server id; local ones embed the manifest so they work offline. */
    @Nullable public static String deepLink(@NonNull Pack pack) {
        try {
            if (pack.id != null && !pack.id.trim().isEmpty()) {
                return com.haligali.messenger.util.DeepLinks.STICKER_PACK
                        + "?id=" + android.net.Uri.encode(pack.id.trim());
            }
            String json = toJson(pack).toString();
            String b64 = Base64.encodeToString(json.getBytes("UTF-8"), Base64.NO_WRAP | Base64.URL_SAFE);
            return com.haligali.messenger.util.DeepLinks.STICKER_PACK + "?d=" + b64;
        } catch (Throwable t) {
            return null;
        }
    }

    /** True when a link carries its manifest inline (no network needed). */
    public static boolean hasInlineManifest(@Nullable String linkOrData) {
        if (linkOrData == null) return false;
        String s = linkOrData.trim();
        return s.contains("?d=") || s.startsWith("{") || (!s.contains("://") && s.length() > 24);
    }

    /** Decode only inline links (base64/json), never touches the network. */
    @Nullable public static Pack fromDeepLinkInline(@Nullable String linkOrData) {
        if (linkOrData == null) return null;
        String data = linkOrData.trim();
        try {
            if (data.startsWith("hydra://stickerpack") || data.startsWith("haligali://stickerpack")) {
                android.net.Uri u = android.net.Uri.parse(data);
                String d = u.getQueryParameter("d");
                if (d != null) data = d;
                else return null;
            }
            try {
                byte[] b = Base64.decode(data, Base64.NO_WRAP | Base64.URL_SAFE);
                JSONObject o = new JSONObject(new String(b, "UTF-8"));
                return fromJsonManifest(o);
            } catch (Throwable ignored) {}
            try {
                return fromJsonManifest(new JSONObject(data));
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
        return null;
    }

    /** Extract a server pack id from a deep link, or null. */
    @Nullable public static String idFromLink(@Nullable String link) {
        if (link == null) return null;
        try {
            if (link.startsWith("hydra://stickerpack") || link.startsWith("haligali://stickerpack")) {
                return android.net.Uri.parse(link).getQueryParameter("id");
            }
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("^(?:https?://[^/]+)?/s/([a-z0-9]{6,32})").matcher(link.trim());
            if (m.find()) return m.group(1);
        } catch (Throwable ignored) {}
        return null;
    }

    /** Decode a deep link (or raw base64/json) into a pack. Server `?id=`
     *  links are fetched; inline `?d=` links still work offline. */
    @Nullable public static Pack fromDeepLink(@Nullable String linkOrData) {
        if (linkOrData == null) return null;
        String data = linkOrData.trim();
        try {
            String id = idFromLink(data);
            if (id != null && !data.contains("?d=")) {
                Pack fetched = fetchPack(id);
                if (fetched != null) return fetched;
            }
            Pack inline = fromDeepLinkInline(data);
            if (inline != null) return inline;
            // Try url.
            if (data.startsWith("http")) return fromUrl(data);
        } catch (Throwable ignored) {}
        return null;
    }

    /** Fetch the public sticker pack catalog (id, name, description, installs). */
    @NonNull public static List<String[]> fetchPackCatalog() {
        List<String[]> cached = getCachedCatalog();
        if (cached != null) return cached;
        List<String[]> out = new ArrayList<>();
        try {
            String text = Http.get(API_BASE + "?limit=100");
            JSONObject o = new JSONObject(text);
            JSONArray arr = o.optJSONArray("stickers");
            if (arr == null) return out;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject pp = arr.optJSONObject(i);
                if (pp == null) continue;
                out.add(new String[] {
                    pp.optString("id", ""),
                    pp.optString("name", ""),
                    pp.optString("description", ""),
                    String.valueOf(pp.optInt("installs", 0))
                });
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "fetch catalog failed: " + t);
        }
        if (!out.isEmpty()) setCachedCatalog(out);
        return out;
    }

    /** Fetch a pack manifest from a URL. */
    @Nullable public static Pack fromUrl(@NonNull String url) {
        try {
            String text = Http.get(url);
            JSONObject o;
            try { o = new JSONObject(text); }
            catch (Throwable t) { return null; }
            return fromJsonManifest(o);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- Server registry: stable id, description, install counter ---------

    public static final String API_BASE = "https://panel.hydrachat.online/api/public/stickers";

    private static final class Http {
        static String get(String url) throws Exception {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Accept", "application/json");
            c.setInstanceFollowRedirects(true);
            int code = c.getResponseCode();
            java.io.InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + " " + text);
            return text;
        }

        static String post(String url, JSONObject body) throws Exception {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            byte[] bytes = body.toString().getBytes("UTF-8");
            c.setFixedLengthStreamingMode(bytes.length);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("Accept", "application/json");
            try (java.io.OutputStream os = c.getOutputStream()) {
                os.write(bytes);
            }
            int code = c.getResponseCode();
            java.io.InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String text = readAll(in);
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + " " + text);
            return text;
        }

        static String readAll(java.io.InputStream in) throws Exception {
            if (in == null) return "";
            try (java.io.InputStream src = in) {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = src.read(buf)) >= 0 && bos.size() < 1024 * 1024) {
                    bos.write(buf, 0, n);
                }
                return bos.toString("UTF-8");
            }
        }
    }

    /** GET a published pack (manifest + install counter). */
    @Nullable public static Pack fetchPack(@Nullable String id) {
        if (id == null || id.trim().isEmpty()) return null;
        try {
            String text = Http.get(API_BASE + "/" + android.net.Uri.encode(id.trim()));
            JSONObject o = new JSONObject(text);
            Pack p = fromJsonManifest(o);
            if (p == null) return null;
            p.id = emptyToNull(o.optString("id", id));
            p.description = emptyToNull(o.optString("description", null));
            p.installs = o.optInt("installs", 0);
            return p;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "fetch pack failed id=" + id + ": " + t);
            return null;
        }
    }

    /** Publish a pack; on success the pack gets a stable id and the short link. */
    @Nullable public static String publish(@Nullable Pack pack) {
        if (pack == null) return null;
        try {
            JSONObject o = new JSONObject();
            o.put("name", pack.name == null ? "" : pack.name);
            o.put("description", pack.description == null ? "" : pack.description);
            o.put("type", "emoji".equals(pack.type) ? "emoji" : "regular");
            o.put("author", pack.author == null ? "" : pack.author);
            JSONArray items = new JSONArray();
            for (Sticker s : pack.items) items.put(s.toJson());
            o.put("items", items);
            String text = Http.post(API_BASE, o);
            JSONObject r = new JSONObject(text);
            String id = emptyToNull(r.optString("id", null));
            if (id == null) return null;
            pack.id = id;
            pack.installs = r.optInt("installs", 0);
            if (pack.description == null) pack.description = emptyToNull(r.optString("description", null));
            com.haligali.messenger.util.DiagLog.i("STICKER",
                    "published pack name=" + pack.name + " id=" + id + " items=" + pack.items.size());
            return id;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "publish failed: " + t);
            return null;
        }
    }

    /** Register an install on the server; returns the new counter or -1. */
    public static int reportInstall(@Nullable String id) {
        if (id == null || id.trim().isEmpty()) return -1;
        try {
            String text = Http.post(API_BASE + "/" + android.net.Uri.encode(id.trim()) + "/install",
                    new JSONObject());
            JSONObject r = new JSONObject(text);
            int n = r.optInt("installs", -1);
            com.haligali.messenger.util.DiagLog.i("STICKER",
                    "install reported id=" + id + " installs=" + n);
            return n;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "install report failed id=" + id + ": " + t);
            return -1;
        }
    }

    /** Install a pack from a link/manifest/data; returns pack name or null. */
    @Nullable public static String installFromLink(@NonNull Context ctx, @NonNull String urlOrData) {
        Pack p = fromDeepLink(urlOrData);
        if (p == null) return null;
        boolean ok = addPack(ctx, p);
        if (!ok) return null;
        if (p.id != null && !p.id.trim().isEmpty()) {
            final String id = p.id;
            final String name = p.name;
            final String desc = p.description;
            new Thread(() -> {
                int installs = reportInstall(id);
                if (installs >= 0) updatePackMeta(ctx, name, id, desc, installs);
            }, "pack-install-count").start();
        }
        return p.name;
    }

    /** Install a server pack by id: fetch manifest, add locally, report install
     *  (global counter + per-user installed set). Returns pack name or null. */
    @Nullable public static String installPackById(@Nullable Context ctx, @Nullable String id, @Nullable String userId) {
        if (ctx == null || id == null || id.trim().isEmpty()) return null;
        Pack p = fetchPack(id.trim());
        if (p == null) return null;
        boolean ok = addPack(ctx, p);
        if (!ok) return null;
        final String pid = p.id == null ? id.trim() : p.id.trim();
        final String name = p.name;
        final String desc = p.description;
        if (userId != null && !userId.trim().isEmpty()) {
            reportUserInstall(ctx, userId.trim(), pid);
        }
        new Thread(() -> {
            int installs = reportInstall(pid);
            if (installs >= 0) updatePackMeta(ctx, name, pid, desc, installs);
        }, "pack-install-count").start();
        return p.name;
    }

    // ---- Multi-device sync: server as source of truth for installed sets ----

    private static final String PREF_INSTALLED_HASH = "installed_hash";
    private static final String PREF_USER_ID = "stored_user_id";
    private static final String USER_STICKERS_BASE = "https://panel.hydrachat.online/api/public/users";

    /** Read the last synced hash for this device. */
    @Nullable public static String getInstalledHash(@NonNull Context ctx) {
        try { return prefs(ctx).getString(PREF_INSTALLED_HASH, null); } catch (Throwable ignored) { return null; }
    }

    /** Persist the synced hash. */
    public static void setInstalledHash(@NonNull Context ctx, @Nullable String hash) {
        try { prefs(ctx).edit().putString(PREF_INSTALLED_HASH, hash == null ? "" : hash).apply(); } catch (Throwable ignored) {}
    }

    /** Read the stored user id (xmpp bare JID) for this device. */
    @Nullable public static String getStoredUserId(@NonNull Context ctx) {
        try {
            String v = prefs(ctx).getString(PREF_USER_ID, null);
            return (v == null || v.trim().isEmpty()) ? null : v.trim();
        } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STICKER", "getStoredUserId failed: " + t); return null; }
    }

    /** Persist the user id (xmpp bare JID) for this device. */
    public static void setStoredUserId(@NonNull Context ctx, @Nullable String uid) {
        if (uid == null || uid.trim().isEmpty()) return;
        try { prefs(ctx).edit().putString(PREF_USER_ID, uid.trim()).apply(); } catch (Throwable t) { com.haligali.messenger.util.DiagLog.w("STICKER", "setStoredUserId failed: " + t); }
    }

    /**
     * Sync installed sticker sets from the server for the given user.
     * Returns true if the local set changed. Call from a background thread.
     */
    public static boolean syncInstalledSets(@NonNull Context ctx, @Nullable String userId) {
        if (userId == null || userId.trim().isEmpty()) return false;
        com.haligali.messenger.util.DiagLog.i("STICKER", "sync start user=" + userId.trim());
        setStoredUserId(ctx, userId);
        String hash = getInstalledHash(ctx);
        if (hash != null && hash.trim().isEmpty()) hash = null;
        try {
            String url = USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/installed";
            if (hash != null) url += "?hash=" + android.net.Uri.encode(hash);
            String text = Http.get(url);
            JSONObject o = new JSONObject(text);
            if (o.optBoolean("not_modified", false)) {
                String h = o.optString("hash", null);
                if (h != null && !h.trim().isEmpty()) setInstalledHash(ctx, h);
                return false;
            }
            String newHash = o.optString("hash", null);
            JSONArray sets = o.optJSONArray("sets");
            if (sets == null) return false;
            boolean changed = false;
            java.util.Set<String> serverIds = new java.util.HashSet<>();
            for (int i = 0; i < sets.length(); i++) {
                JSONObject s = sets.optJSONObject(i);
                if (s == null) continue;
                String id = s.optString("id", null);
                if (id == null || id.trim().isEmpty()) continue;
                id = id.trim();
                serverIds.add(id);
                Pack p = fetchPack(id);
                if (p != null && addPack(ctx, p)) changed = true;
            }
            // Heal one-way state: a pack published earlier on this device may
            // have an id that is not yet in the user's server installed list.
            // Register it instead of dropping the user's own pack.
            java.util.List<Pack> localPacks = packs(ctx);
            for (Pack lp : localPacks) {
                if (lp == null || lp.builtIn) continue;
                if (lp.id == null || lp.id.trim().isEmpty()) continue;
                if (serverIds.contains(lp.id.trim())) continue;
                if (reportUserInstall(ctx, userId.trim(), lp.id.trim())) {
                    serverIds.add(lp.id.trim());
                    changed = true;
                }
            }
            if (newHash != null && !newHash.trim().isEmpty()) setInstalledHash(ctx, newHash);
            if (changed) { packsVersion++; setCachedCatalog(null); }
            com.haligali.messenger.util.DiagLog.i("STICKER", "sync done changed=" + changed);
            return changed;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "syncInstalledSets failed: " + t);
            com.haligali.messenger.util.DiagLog.i("STICKER", "sync done changed=false");
            return false;
        }
    }

    /**
     * Report an install to the server for a specific user (idempotent per user).
     * Returns true on success.
     */
    public static boolean reportUserInstall(@NonNull Context ctx, @Nullable String userId, @Nullable String packId) {
        if (userId == null || userId.trim().isEmpty() || packId == null || packId.trim().isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            String text = Http.post(USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/" + android.net.Uri.encode(packId.trim()) + "/install", body);
            JSONObject r = new JSONObject(text);
            return r.optBoolean("installed", false) || r.has("count");
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "reportUserInstall failed: " + t);
            return false;
        }
    }

    /**
     * Report an uninstall to the server for a specific user, so other devices
     * do not re-install the pack on the next sync.
     */
    public static boolean reportUserUninstall(@NonNull Context ctx, @Nullable String userId, @Nullable String packId) {
        if (userId == null || userId.trim().isEmpty() || packId == null || packId.trim().isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            String text = Http.post(USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/" + android.net.Uri.encode(packId.trim()) + "/uninstall", body);
            JSONObject r = new JSONObject(text);
            return r.optBoolean("uninstalled", false) || r.has("count");
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "reportUserUninstall failed: " + t);
            return false;
        }
    }

    /**
     * Fetch the user's recent sticker packs from the server.
     * Returns a list of pack ids (may be empty). Call from a background thread.
     */
    public static java.util.List<String> fetchRecentPackIds(@Nullable String userId) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (userId == null || userId.trim().isEmpty()) return out;
        try {
            String url = USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@") + "/stickers/recent";
            String text = Http.get(url);
            JSONObject o = new JSONObject(text);
            JSONArray sets = o.optJSONArray("sets");
            if (sets != null) {
                for (int i = 0; i < sets.length(); i++) {
                    JSONObject s = sets.optJSONObject(i);
                    if (s == null) continue;
                    String id = s.optString("id", null);
                    if (id != null && !id.trim().isEmpty()) out.add(id.trim());
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "fetchRecentPackIds failed: " + t);
        }
        return out;
    }

    /**
     * Report a sticker pack as recently used for the user.
     */
    public static boolean addRecentPack(@Nullable String userId, @Nullable String packId) {
        if (userId == null || userId.trim().isEmpty() || packId == null || packId.trim().isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            body.put("sticker_id", packId.trim());
            String text = Http.post(USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/recent", body);
            JSONObject r = new JSONObject(text);
            return r.optBoolean("ok", false) || r.has("count");
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "addRecentPack failed: " + t);
            return false;
        }
    }

    /**
     * Fetch the user's favorite sticker packs from the server.
     */
    public static java.util.List<String> fetchFavoritePackIds(@Nullable String userId) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (userId == null || userId.trim().isEmpty()) return out;
        try {
            String url = USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@") + "/stickers/favorites";
            String text = Http.get(url);
            JSONObject o = new JSONObject(text);
            JSONArray sets = o.optJSONArray("sets");
            if (sets != null) {
                for (int i = 0; i < sets.length(); i++) {
                    JSONObject s = sets.optJSONObject(i);
                    if (s == null) continue;
                    String id = s.optString("id", null);
                    if (id != null && !id.trim().isEmpty()) out.add(id.trim());
                }
            }
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "fetchFavoritePackIds failed: " + t);
        }
        return out;
    }

    /**
     * Toggle a sticker pack in the user's favorites. Returns the new favorited state.
     */
    public static boolean toggleFavoritePack(@Nullable String userId, @Nullable String packId) {
        if (userId == null || userId.trim().isEmpty() || packId == null || packId.trim().isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            body.put("sticker_id", packId.trim());
            String text = Http.post(USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/favorites/toggle", body);
            JSONObject r = new JSONObject(text);
            return r.optBoolean("favorited", false);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "toggleFavoritePack failed: " + t);
            return false;
        }
    }

    /**
     * Reorder the user's installed packs.
     */
    public static boolean reorderPacks(@Nullable String userId, @Nullable java.util.List<String> order) {
        if (userId == null || userId.trim().isEmpty() || order == null || order.isEmpty()) return false;
        try {
            JSONObject body = new JSONObject();
            JSONArray arr = new JSONArray();
            for (String id : order) arr.put(id);
            body.put("order", arr);
            String text = Http.post(USER_STICKERS_BASE + "/" + android.net.Uri.encode(userId.trim(), "@")
                    + "/stickers/reorder", body);
            JSONObject r = new JSONObject(text);
            return r.optBoolean("ok", false);
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "reorderPacks failed: " + t);
            return false;
        }
    }

    /** Progress sink for the ZIP importer (called from a worker thread). */
    public interface Progress {
        void onProgress(int percent, String stage);
    }

    /** Result of a ZIP import, including a human-readable failure reason. */
    public static final class ZipImport {
        public Pack pack;
        public String error;
        public int entries;
        public int accepted;
        public int uploaded;
        public int failed;
        public int ignored;
        public int tgs;
    }

    private static void notifyProgress(Progress p, int[] last, int percent, String stage) {
        if (p == null) return;
        if (percent < 0) percent = 0;
        if (percent > 100) percent = 100;
        if (percent == last[0]) return;
        last[0] = percent;
        try { p.onProgress(percent, stage); } catch (Throwable ignored) {}
    }

    /** Wraps the archive stream so extraction progress can be measured. */
    private static final class CountingInputStream extends java.io.FilterInputStream {
        long count;
        CountingInputStream(java.io.InputStream in) { super(in); }
        @Override public int read() throws java.io.IOException {
            int b = super.read();
            if (b >= 0) count++;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
            int n = super.read(b, off, len);
            if (n > 0) count += n;
            return n;
        }
        @Override public long skip(long n) throws java.io.IOException {
            long s = super.skip(n);
            if (s > 0) count += s;
            return s;
        }
    }

    /**
     * Identify an image/video entry by its leading bytes. Returns a canonical
     * extension ("png", "webp", "jpg", "gif", "mp4", "webm", "avif", "bmp",
     * "heic") or null when the signature is unknown. Many sticker packs ship
     * extension-less numeric/hash file names, so the extension alone cannot
     * be trusted to decide whether an entry is media.
     */
    private static String sniffMediaExt(byte[] h, int len) {
        if (h == null || len <= 0) return null;
        if (len >= 8 && (h[0] & 0xFF) == 0x89 && h[1] == 'P' && h[2] == 'N' && h[3] == 'G') return "png";
        if (len >= 3 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xFF) == 0xD8 && (h[2] & 0xFF) == 0xFF) return "jpg";
        if (len >= 6 && h[0] == 'G' && h[1] == 'I' && h[2] == 'F' && h[3] == '8') return "gif";
        if (len >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'E' && h[10] == 'B' && h[11] == 'P') return "webp";
        if (len >= 4 && h[0] == 'B' && h[1] == 'M') return "bmp";
        if (len >= 12 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            String brand = new String(h, 8, 4, java.nio.charset.StandardCharsets.US_ASCII)
                    .toLowerCase(java.util.Locale.ROOT);
            if (brand.startsWith("avif") || brand.startsWith("avis")) return "avif";
            if (brand.startsWith("heic") || brand.startsWith("heix") || brand.startsWith("hevc")
                    || brand.startsWith("mif1") || brand.startsWith("msf1")) return "heic";
            return "mp4";
        }
        if (len >= 4 && (h[0] & 0xFF) == 0x1A && (h[1] & 0xFF) == 0x45
                && (h[2] & 0xFF) == 0xDF && (h[3] & 0xFF) == 0xA3) return "webm";
        return null;
    }

    private static String hexHead(byte[] h, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(len, 8); i++) {
            sb.append(String.format(java.util.Locale.ROOT, "%02x", h[i] & 0xFF));
        }
        return sb.toString();
    }

    @NonNull public static Pack fromZip(@NonNull Context ctx, @NonNull java.io.InputStream in, @NonNull String suggestedName) {
        return importZip(ctx, in, suggestedName, 0L, null).pack;
    }

    /** Mutable counters/buffers shared by recursive zip extraction. */
    private static final class ZipExtractState {
        final java.io.File dir;
        final Progress progress;
        final int[] lastPct;
        final long totalBytes;
        final java.util.LinkedHashMap<String, java.io.File> files = new java.util.LinkedHashMap<>();
        byte[] manifest;
        int entries, accepted, skipNonMedia, skipLarge, tgs, count;
        long total;
        ZipExtractState(java.io.File dir, Progress progress, int[] lastPct, long totalBytes) {
            this.dir = dir; this.progress = progress; this.lastPct = lastPct; this.totalBytes = totalBytes;
        }
    }

    /**
     * Extract stickers from a ZIP via its central directory (ZipFile), not a
     * streaming ZipInputStream: stream-based reading loses entries on
     * data-descriptor archives under some Android libcore builds (the
     * "В архиве нет картинок или видео" failure on valid packs). Nested
     * .zip entries are unwrapped recursively (depth &lt; 2).
     */
    private static void extractFromZip(java.io.File zipFile, int depth, ZipExtractState st)
            throws java.io.IOException {
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(zipFile)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> en = zf.entries();
            byte[] buf = new byte[8192];
            while (en.hasMoreElements()) {
                java.util.zip.ZipEntry entry = en.nextElement();
                try {
                    st.entries++;
                    String name = entry.getName();
                    if (name == null) continue;
                    name = name.replace('\\', '/'); // tolerate Windows-made zips
                    if (entry.isDirectory() || name.endsWith("/") || name.contains("__MACOSX")) continue;
                    String base = name.substring(name.lastIndexOf('/') + 1);
                    if (base.isEmpty() || base.endsWith(".DS_Store")) continue;
                    if (st.entries <= 60) {
                        com.haligali.messenger.util.DiagLog.i("STICKER",
                                "zip entry #" + st.entries + " name=" + base + " size=" + entry.getSize()
                                        + " method=" + entry.getMethod());
                    }
                    java.io.InputStream ein = zf.getInputStream(entry);
                    if (ein == null) continue;
                    if (base.equalsIgnoreCase("manifest.json") || base.equalsIgnoreCase("pack.json")
                            || base.equalsIgnoreCase("stickers.json") || base.equalsIgnoreCase("index.json")
                            || base.equalsIgnoreCase("meta.json")) {
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        int n;
                        try (java.io.InputStream in2 = ein) {
                            while ((n = in2.read(buf)) > 0) {
                                if (bos.size() + n > 512 * 1024) break;
                                bos.write(buf, 0, n);
                            }
                        }
                        st.manifest = bos.toByteArray();
                        continue;
                    }
                    String lc = base.toLowerCase(java.util.Locale.ROOT);
                    if (lc.endsWith(".tgs")) st.tgs++;
                    boolean mediaExt = lc.endsWith(".png") || lc.endsWith(".jpg") || lc.endsWith(".jpeg")
                            || lc.endsWith(".webp") || lc.endsWith(".gif") || lc.endsWith(".apng")
                            || lc.endsWith(".avif") || lc.endsWith(".bmp") || lc.endsWith(".heic")
                            || lc.endsWith(".heif")
                            || lc.endsWith(".mp4") || lc.endsWith(".webm");
                    boolean knownOther = lc.endsWith(".json") || lc.endsWith(".txt") || lc.endsWith(".md")
                            || lc.endsWith(".xml") || lc.endsWith(".html") || lc.endsWith(".htm");
                    try { ein.close(); } catch (Throwable ignored) {}
                    if (knownOther) { st.skipNonMedia++; continue; }
                    if (++st.count > 300 || st.total > 200L * 1024 * 1024) { st.skipLarge++; continue; }
                    String safe = base.replaceAll("[^A-Za-z0-9_.-]", "_");
                    java.io.File out = new java.io.File(st.dir, safe);
                    int uniq = 1;
                    while (out.exists()) {
                        int dot = safe.lastIndexOf('.');
                        String stem = dot > 0 ? safe.substring(0, dot) : safe;
                        String ext = dot > 0 ? safe.substring(dot) : "";
                        out = new java.io.File(st.dir, stem + "_" + (uniq++) + ext);
                    }
                    long written = 0;
                    byte[] head = new byte[16];
                    int headLen = 0;
                    try (java.io.InputStream in2 = zf.getInputStream(entry);
                         java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                        int n;
                        while ((n = in2.read(buf)) > 0) {
                            if (headLen < head.length) {
                                int c = Math.min(n, head.length - headLen);
                                System.arraycopy(buf, 0, head, headLen, c);
                                headLen += c;
                            }
                            written += n;
                            if (written > 25L * 1024 * 1024) break;
                            fos.write(buf, 0, n);
                        }
                    }
                    if (written <= 0 || written > 25L * 1024 * 1024) {
                        st.skipLarge++;
                        com.haligali.messenger.util.DiagLog.w("STICKER",
                                "zip entry too large/empty: " + base + " bytes=" + written);
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                        continue;
                    }
                    String sniffed = sniffMediaExt(head, headLen);
                    boolean isZip = headLen >= 4 && head[0] == 'P' && head[1] == 'K'
                            && head[2] == 3 && head[3] == 4;
                    if (!mediaExt && sniffed == null) {
                        if (isZip && depth < 2) {
                            try { extractFromZip(out, depth + 1, st); } catch (Throwable ignored) {}
                        } else {
                            st.skipNonMedia++;
                            com.haligali.messenger.util.DiagLog.i("STICKER",
                                    "zip entry not media: " + base + " head=" + hexHead(head, headLen));
                        }
                        //noinspection ResultOfMethodCallIgnored
                        out.delete();
                        continue;
                    }
                    java.io.File acceptedFile = out;
                    if (!mediaExt && sniffed != null) {
                        java.io.File renamed = new java.io.File(st.dir, safe + "." + sniffed);
                        int suffix = 1;
                        while (renamed.exists()) {
                            renamed = new java.io.File(st.dir, safe + "_" + suffix + "." + sniffed);
                            suffix++;
                        }
                        if (out.renameTo(renamed)) acceptedFile = renamed;
                        com.haligali.messenger.util.DiagLog.i("STICKER",
                                "zip entry sniffed as " + sniffed + ": " + base);
                    }
                    String key = base;
                    int kUniq = 1;
                    while (st.files.containsKey(key)) key = base + "#" + (kUniq++);
                    st.files.put(key, acceptedFile);
                    st.total += written;
                    st.accepted++;
                    if (st.totalBytes > 0) {
                        int pct = 5 + (int) (30.0 * Math.min(1.0, (double) st.count / st.totalBytes));
                        notifyProgress(st.progress, st.lastPct, pct, Str.get(R.string.sticker_unpacking));
                    } else if (st.entries % 8 == 0) {
                        notifyProgress(st.progress, st.lastPct, Math.min(34, 5 + st.entries / 2), Str.get(R.string.sticker_unpacking));
                    }
                } catch (Throwable t) {
                    // One bad/encrypted entry must not sink the whole pack.
                    st.skipLarge++;
                    com.haligali.messenger.util.DiagLog.w("STICKER", "zip entry failed: " + t);
                }
            }
        }
    }

    /**
     * Build a pack from a ZIP archive: image/video entries (extracted and
     * uploaded to the encrypted media store so the pack stays shareable),
     * plus an optional manifest.json whose local file references resolve
     * against the archive contents. Remote items in a manifest are kept
     * as-is.
     *
     * <p>Reports progress in two phases: unpacking (0-35%) and uploading each
     * sticker (35-100%). The returned {@link ZipImport#error} explains a
     * failure instead of the old silent null.</p>
     */
    @NonNull public static ZipImport importZip(@NonNull Context ctx, @NonNull java.io.InputStream in, @NonNull String suggestedName,
                                      long totalBytes, @NonNull Progress progress) {
        return importZip(ctx, in, suggestedName, totalBytes, progress, false);
    }

    @NonNull public static ZipImport importZip(@Nullable Context ctx, @Nullable java.io.InputStream in, @Nullable String suggestedName,
                                      long totalBytes, @NonNull Progress progress, boolean emojiType) {
        ZipImport result = new ZipImport();
        if (ctx == null || in == null) {
            result.error = Str.get(R.string.sticker_zip_open_failed);
            return result;
        }
        int[] lastPct = {-1};
        java.util.LinkedHashMap<String, java.io.File> files = new java.util.LinkedHashMap<>();
        byte[] manifestBytes = null;
        int entries = 0, accepted = 0, skipNonMedia = 0, skipLarge = 0, tgsCount = 0;
        String magic = "";
        notifyProgress(progress, lastPct, 2, Str.get(R.string.sticker_reading_zip));
        try {
            java.io.File dir = new java.io.File(ctx.getCacheDir(),
                    "sticker-zip-" + System.currentTimeMillis());
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            java.io.BufferedInputStream bin = new java.io.BufferedInputStream(in, 8192);
            try {
                bin.mark(4);
                byte[] head = new byte[4];
                int hn = 0;
                while (hn < 4) { int r = bin.read(head, hn, 4 - hn); if (r < 0) break; hn += r; }
                for (int i = 0; i < hn; i++) magic += String.format(java.util.Locale.ROOT, "%02x", head[i]);
                bin.reset();
            } catch (Throwable ignored) {}
            boolean zipMagic = magic.startsWith("504b");
            com.haligali.messenger.util.DiagLog.i("STICKER",
                    "zip magic=" + magic + " total=" + totalBytes + " zip=" + zipMagic);
            if (!zipMagic) {
                result.error = Str.get(R.string.sticker_not_zip);
                return result;
            }
            // Copy the stream to a temp file and read the central directory:
            // streaming ZipInputStream loses data-descriptor entries on some
            // Android libcore builds. bin was reset after the magic peek above.
            java.io.File zipFile = new java.io.File(dir, "input.zip");
            long copied = 0;
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(zipFile)) {
                byte[] cbuf = new byte[8192];
                int cn;
                while ((cn = bin.read(cbuf)) > 0) {
                    fos.write(cbuf, 0, cn);
                    copied += cn;
                    if (copied > 250L * 1024 * 1024) break;
                }
            }
            ZipExtractState st = new ZipExtractState(dir, progress, lastPct, totalBytes);
            try {
                extractFromZip(zipFile, 0, st);
            } finally {
                //noinspection ResultOfMethodCallIgnored
                zipFile.delete();
            }
            entries = st.entries;
            accepted = st.accepted;
            skipNonMedia = st.skipNonMedia;
            skipLarge = st.skipLarge;
            tgsCount = st.tgs;
            files.putAll(st.files);
            manifestBytes = st.manifest;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "zip extract failed: " + t);
            result.error = Str.get(R.string.sticker_zip_corrupt);
            return result;
        }
        result.entries = entries;
        result.accepted = accepted;
        result.tgs = tgsCount;
        result.ignored = skipNonMedia + skipLarge;
        com.haligali.messenger.util.DiagLog.i("STICKER",
                "zip summary magic=" + magic + " entries=" + entries + " accepted=" + accepted
                        + " skipNonMedia=" + skipNonMedia + " skipLarge=" + skipLarge
                        + " tgs=" + tgsCount + " files=" + files.size()
                        + " manifest=" + (manifestBytes != null));

        if (files.isEmpty() && manifestBytes == null) {
            if (tgsCount > 0 && accepted == 0) {
                result.error = Str.get(R.string.sticker_zip_tgs_only);
            } else if (entries == 0) {
                result.error = Str.get(R.string.sticker_zip_empty);
            } else if (accepted == 0) {
                result.error = Str.get(R.string.sticker_zip_no_media);
            } else {
                result.error = Str.get(R.string.sticker_not_found_in_zip);
            }
            return result;
        }

        // Manifest present: honor its order/names, resolving local files.
        if (manifestBytes != null && manifestBytes.length > 0) {
            try {
                Pack mp = fromJsonManifest(new JSONObject(new String(manifestBytes, "UTF-8")));
                if (mp != null) {
                    java.util.ArrayList<Sticker> items = new ArrayList<>();
                    int idx = 0;
                    for (Sticker s : mp.items) {
                        if (s == null) continue;
                        if (s.url != null && !s.url.contains("://")) {
                            String base = s.url.substring(s.url.lastIndexOf('/') + 1);
                            java.io.File f = files.get(base);
                            if (f == null) continue;
                            notifyProgress(progress, lastPct,
                                    35 + (int) (60.0 * idx / Math.max(1, mp.items.size())),
                                    Str.get(R.string.sticker_uploading_progress, idx + 1, mp.items.size()));
                            Sticker uploaded = uploadLocalFile(ctx, f, emojiType);
                            if (uploaded != null) { items.add(uploaded); result.uploaded++; }
                            else result.failed++;
                            idx++;
                        } else {
                            items.add(s);
                        }
                    }
                    if (!items.isEmpty()) {
                        String nm = suggestedName != null && !suggestedName.trim().isEmpty()
                                ? suggestedName.trim() : mp.name;
                        Pack pack = new Pack(nm, items, false, mp.id, mp.description, mp.installs);
                        if (emojiType) pack.type = "emoji";
                        notifyProgress(progress, lastPct, 100, Str.get(R.string.sticker_done));
                        result.pack = pack;
                        return result;
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (files.isEmpty()) {
            result.error = Str.get(R.string.sticker_zip_no_files);
            return result;
        }
        java.util.ArrayList<java.io.File> ordered = new java.util.ArrayList<>(files.values());
        java.util.Collections.sort(ordered, (a, b) -> a.getName().compareTo(b.getName()));
        java.util.ArrayList<Sticker> items = new ArrayList<>();
        int totalFiles = ordered.size();
        for (int i = 0; i < totalFiles; i++) {
            java.io.File f = ordered.get(i);
            notifyProgress(progress, lastPct,
                    35 + (int) (60.0 * i / Math.max(1, totalFiles)),
                    Str.get(R.string.sticker_uploading_progress, i + 1, totalFiles));
            Sticker uploaded = uploadLocalFile(ctx, f, emojiType);
            if (uploaded != null) { items.add(uploaded); result.uploaded++; }
            else result.failed++;
        }
        result.accepted = totalFiles;
        if (items.isEmpty()) {
            result.error = Str.get(R.string.sticker_upload_failed);
            return result;
        }
        String nm = suggestedName != null && !suggestedName.trim().isEmpty()
                ? suggestedName.trim() : Str.get(R.string.sticker_pack_my);
        result.pack = new Pack(nm, items, false);
        if (emojiType) result.pack.type = "emoji";
        notifyProgress(progress, lastPct, 100, Str.get(R.string.sticker_done));
        return result;
    }

    /** First emoji-ish codepoint in a file name, else a default sparkle alt. */
    @NonNull public static String emojiAltFor(@Nullable String fileName) {
        if (fileName != null) {
            int i = 0;
            while (i < fileName.length()) {
                int cp = fileName.codePointAt(i);
                if ((cp >= 0x1F000 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF)
                        || (cp >= 0x2194 && cp <= 0x21AA) || cp == 0x2764 || cp == 0x2B50) {
                    return new String(Character.toChars(cp));
                }
                i += Character.charCount(cp);
            }
        }
        return "✨";
    }

    /** Slug for inline emoji tokens: pack name reduced to [a-z0-9_-]. */
    @NonNull public static String packSlug(@Nullable String name) {
        if (name == null) return "pack";
        String slug = name.toLowerCase(java.util.Locale.ROOT)
                .replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-+|-+$", "");
        return slug.isEmpty() ? "pack" : slug;
    }

    /** Inline custom-emoji token embedded in message text: HGEMO1:<ref>:<idx>:<alt>. */
    @NonNull public static String emojiToken(@NonNull Pack pack, int idx, @NonNull Sticker st) {
        String ref = pack.id != null && !pack.id.trim().isEmpty()
                ? pack.id.trim() : packSlug(pack.name);
        String alt = st.alt != null && !st.alt.trim().isEmpty()
                ? st.alt.trim() : emojiAltFor(st.name);
        alt = alt.replace(":", "").replaceAll("\s+", "");
        if (alt.isEmpty()) alt = "✨";
        return "HGEMO1:" + ref + ":" + idx + ":" + alt;
    }

    /** Resolve a custom-emoji token ref+index against locally installed packs. */
    @Nullable public static Sticker resolveEmojiItem(@Nullable Context ctx, @Nullable String ref, int idx) {
        if (ctx == null || ref == null || idx < 0) return null;
        try {
            for (Pack pk : packs(ctx)) {
                if (pk == null) continue;
                boolean match = ref.equals(pk.id) || packSlug(pk.name).equals(ref)
                        || pk.name.equalsIgnoreCase(ref);
                if (!match) continue;
                if (idx < pk.items.size()) {
                    Sticker st = pk.items.get(idx);
                    if (st != null && st.url != null) return st;
                }
                return null;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Center-crop + scale an image file to a 100x100 PNG (custom emoji). */
    private static java.io.File normalizeEmoji100(Context ctx, java.io.File src) {
        try {
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2;
            opts.inSampleSize = sample;
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
            if (bmp == null) return null;
            int side = Math.min(bmp.getWidth(), bmp.getHeight());
            int x0 = (bmp.getWidth() - side) / 2;
            int y0 = (bmp.getHeight() - side) / 2;
            android.graphics.Bitmap crop = android.graphics.Bitmap.createBitmap(bmp, x0, y0, side, side);
            android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(crop, 100, 100, true);
            if (crop != bmp) crop.recycle();
            bmp.recycle();
            java.io.File out = new java.io.File(ctx.getCacheDir(),
                    "emoji100-" + System.currentTimeMillis() + ".png");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                if (!scaled.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos)) {
                    scaled.recycle();
                    return null;
                }
            }
            scaled.recycle();
            return out;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "emoji100 transcode failed: " + t);
            return null;
        }
    }

    private static Sticker uploadLocalFile(Context ctx, java.io.File file) {
        return uploadLocalFile(ctx, file, false);
    }

    private static Sticker uploadLocalFile(Context ctx, java.io.File file, boolean emojiNormalize) {
        try {
            String lc = file.getName().toLowerCase(java.util.Locale.ROOT);
            String mime;
            if (lc.endsWith(".png") || lc.endsWith(".apng")) mime = "image/png";
            else if (lc.endsWith(".webp")) mime = "image/webp";
            else if (lc.endsWith(".gif")) mime = "image/gif";
            else if (lc.endsWith(".mp4")) mime = "video/mp4";
            else if (lc.endsWith(".webm")) mime = "video/webm";
            else mime = "image/jpeg";
            java.io.File effective = file;
            String effectiveName = file.getName();
            if (lc.endsWith(".heic") || lc.endsWith(".heif") || lc.endsWith(".avif") || lc.endsWith(".bmp")) {
                java.io.File transcoded = transcodeToPng(ctx, file);
                if (transcoded != null) {
                    effective = transcoded;
                    effectiveName = file.getName().replaceAll("(?i)\\.(heic|heif|avif|bmp)$", ".png");
                    mime = "image/png";
                } else if (lc.endsWith(".avif")) mime = "image/avif";
                else if (lc.endsWith(".bmp")) mime = "image/bmp";
                else mime = "image/heic";
            }
            if (emojiNormalize) {
                java.io.File normalized = normalizeEmoji100(ctx, file);
                if (normalized != null) {
                    effective = normalized;
                    effectiveName = file.getName().replaceAll("(?i)\\.(heic|heif|avif|bmp|jpg|jpeg|gif|webp)$", ".png");
                    if (!effectiveName.toLowerCase(java.util.Locale.ROOT).endsWith(".png")) {
                        effectiveName = effectiveName + ".png";
                    }
                    mime = "image/png";
                }
            }
            // Same upload path as chat media: direct HTTP first, XEP-0363 slot
            // fallback when the direct endpoint is unreachable (e.g. carrier
            // blocking the non-standard port). The direct-only call used
            // before made ZIP import fail outright on such networks.
            MediaStore.UploadResult up = com.haligali.messenger.XmppManager.get(ctx)
                    .uploadMediaEncrypted(android.net.Uri.fromFile(effective));
            if (up == null || up.url == null) return null;
            com.haligali.messenger.util.DiagLog.i("STICKER",
                    "zip upload ok " + effectiveName + " bytes=" + effective.length() + " mime=" + mime);
            Sticker uploadedSticker = mime.startsWith("video")
                    ? Sticker.remoteVideo(up.url, up.keyB64, mime, effectiveName)
                    : Sticker.remoteImage(up.url, up.keyB64, mime, effectiveName);
            if (emojiNormalize) {
                uploadedSticker = new Sticker(uploadedSticker.type, uploadedSticker.value,
                        uploadedSticker.url, uploadedSticker.key, uploadedSticker.mime,
                        uploadedSticker.name, emojiAltFor(file.getName()), null);
            }
            return uploadedSticker;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER",
                    "zip upload failed " + file.getName() + ": " + t);
            return null;
        }
    }

    /** Decode HEIC/HEIF/AVIF/BMP stills to a PNG file (renders everywhere);
     *  returns null when the platform cannot decode the source. */
    private static java.io.File transcodeToPng(Context ctx, java.io.File src) {
        try {
            android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / sample > 1024 || bounds.outHeight / sample > 1024) sample *= 2;
            opts.inSampleSize = sample;
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeFile(src.getAbsolutePath(), opts);
            if (bmp == null) return null;
            java.io.File out = new java.io.File(ctx.getCacheDir(),
                    "sticker-xcode-" + System.currentTimeMillis() + ".png");
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                if (!bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos)) {
                    bmp.recycle();
                    return null;
                }
            }
            bmp.recycle();
            return out;
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "transcode failed " + src.getName() + ": " + t);
            return null;
        }
    }

    /** Detect whether a text contains a sticker-pack deep link. */
    @Nullable public static String findDeepLink(@Nullable String text) {
        if (text == null) return null;
        // hydra://stickerpack... (legacy: haligali://stickerpack)
        int i = text.indexOf(com.haligali.messenger.util.DeepLinks.STICKER_PACK);
        if (i < 0) i = text.indexOf(com.haligali.messenger.util.DeepLinks.LEGACY_SCHEME + "://stickerpack");
        if (i >= 0) {
            int end = text.indexOf(' ', i);
            if (end < 0) end = text.length();
            return text.substring(i, end);
        }
        // Published short links: https://hydrachat.online/s/<id> (old h2onetwork.pro links still recognised)
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("https?://(?:hydrachat\\.online|panel\\.hydrachat\\.online|(?:hydra|xmpp)\\.h2onetwork\\.pro)/s/[a-z0-9]{6,32}")
                .matcher(text);
        if (m.find()) return m.group();
        return null;
    }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
