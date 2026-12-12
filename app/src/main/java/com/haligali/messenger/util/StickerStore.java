package com.haligali.messenger.util;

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
    private static final String PREFS = "sticker_packs";
    private StickerStore() {}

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

        public Sticker(String type, String value, String url, String key, String mime, String name) {
            this.type = type == null ? "emoji" : type;
            this.value = value;
            this.url = url;
            this.key = key;
            this.mime = mime;
            this.name = name;
        }

        public static Sticker emoji(String e) { return new Sticker("emoji", e, null, null, null, null); }
        public static Sticker drawable(String resName) { return new Sticker("image", resName, null, null, "image/jpeg", null); }
        public static Sticker remoteImage(String url, String key, String mime, String name) {
            return new Sticker("image", null, url, key, mime == null ? "image/jpeg" : mime, name);
        }
        public static Sticker remoteVideo(String url, String key, String mime, String name) {
            return new Sticker("video", null, url, key, mime == null ? "video/mp4" : mime, name);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("type", type);
                if (value != null) o.put("value", value);
                if (url != null) o.put("url", url);
                if (key != null) o.put("key", key);
                if (mime != null) o.put("mime", mime);
                if (name != null) o.put("name", name);
            } catch (Throwable ignored) {}
            return o;
        }

        public static Sticker fromJson(Object raw) {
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
                return new Sticker(type, value, url, key, mime, name);
            }
            return null;
        }
    }

    public static final class Pack {
        public final String name;
        public final List<Sticker> items;
        public final boolean builtIn;

        public Pack(String name, List<Sticker> items, boolean builtIn) {
            this.name = name;
            this.items = items == null ? new ArrayList<Sticker>() : items;
            this.builtIn = builtIn;
        }
    }

    /** Built-in pack first, then everything the user installed from links. */
    public static List<Pack> packs(Context ctx) {
        ArrayList<Pack> out = new ArrayList<>();
        // Built-in image stickers.
        ArrayList<Sticker> base = new ArrayList<>();
        for (String r : BUILTIN_IMAGE_STICKERS) base.add(Sticker.drawable(r));
        out.add(new Pack("Стикеры", base, true));

        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "Набор");
                JSONArray items = o.optJSONArray("items");
                if (items == null) continue;
                ArrayList<Sticker> list = new ArrayList<>();
                for (int j = 0; j < items.length(); j++) {
                    Sticker s = Sticker.fromJson(items.opt(j));
                    if (s != null) list.add(s);
                }
                if (!list.isEmpty()) out.add(new Pack(name, list, false));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static boolean addPack(Context ctx, String name, List<Sticker> items) {
        if (name == null || name.trim().isEmpty() || items == null || items.isEmpty()) return false;
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && name.equalsIgnoreCase(o.optString("name"))) return false;
            }
            JSONArray list = new JSONArray();
            for (Sticker s : items) if (s != null) list.put(s.toJson());
            if (list.length() == 0) return false;
            JSONObject o = new JSONObject();
            o.put("name", name.trim());
            o.put("items", list);
            arr.put(o);
            prefs(ctx).edit().putString("packs", arr.toString()).apply();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }


    public static void removePack(Context ctx, String name) {
        try {
            JSONArray arr = new JSONArray(prefs(ctx).getString("packs", "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !name.equalsIgnoreCase(o.optString("name"))) keep.put(o);
            }
            prefs(ctx).edit().putString("packs", keep.toString()).apply();
        } catch (Throwable ignored) {}
    }

    /** Serialize a pack into a JSON manifest. */
    public static JSONObject toJson(Pack pack) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", pack.name);
            o.put("v", 1);
            JSONArray items = new JSONArray();
            for (Sticker s : pack.items) items.put(s.toJson());
            o.put("items", items);
        } catch (Throwable ignored) {}
        return o;
    }

    /** Parse a pack from a JSON manifest. Returns null on failure. */
    public static Pack fromJsonManifest(JSONObject o) {
        if (o == null) return null;
        String name = o.optString("name", "Набор");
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
        return new Pack(name, list, false);
    }

    /** Build a deep link that installs this pack. */
    public static String deepLink(Pack pack) {
        try {
            String json = toJson(pack).toString();
            String b64 = Base64.encodeToString(json.getBytes("UTF-8"), Base64.NO_WRAP | Base64.URL_SAFE);
            return com.haligali.messenger.util.DeepLinks.STICKER_PACK + "?d=" + b64;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Decode a deep link (or raw base64/json) into a pack. */
    public static Pack fromDeepLink(String linkOrData) {
        if (linkOrData == null) return null;
        String data = linkOrData.trim();
        try {
            if (data.startsWith("hydra://stickerpack") || data.startsWith("haligali://stickerpack")) {
                android.net.Uri u = android.net.Uri.parse(data);
                String d = u.getQueryParameter("d");
                if (d != null) data = d;
                else {
                    String url = u.getQueryParameter("url");
                    if (url != null) return fromUrl(url);
                }
            }
            // Try base64.
            try {
                byte[] b = Base64.decode(data, Base64.NO_WRAP | Base64.URL_SAFE);
                String json = new String(b, "UTF-8");
                JSONObject o = new JSONObject(json);
                Pack p = fromJsonManifest(o);
                if (p != null) return p;
            } catch (Throwable ignored) {}
            // Try raw json.
            try {
                JSONObject o = new JSONObject(data);
                Pack p = fromJsonManifest(o);
                if (p != null) return p;
            } catch (Throwable ignored) {}
            // Try url.
            if (data.startsWith("http")) return fromUrl(data);
        } catch (Throwable ignored) {}
        return null;
    }

    /** Fetch a pack manifest from a URL. */
    public static Pack fromUrl(String url) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setInstanceFollowRedirects(true);
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0 && bos.size() < 512 * 1024) bos.write(buf, 0, n);
            in.close();
            String text = bos.toString("UTF-8");
            JSONObject o;
            try { o = new JSONObject(text); }
            catch (Throwable t) { return null; }
            return fromJsonManifest(o);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Install a pack from a link/manifest/data; returns pack name or null. */
    public static String installFromLink(Context ctx, String urlOrData) {
        Pack p = fromDeepLink(urlOrData);
        if (p == null) {
            // Fall back to legacy emoji loader.
            // Try URL as legacy.
            try {
                // reuse old logic by fetching text
            } catch (Throwable ignored) {}
        }
        if (p == null) return null;
        boolean ok = addPack(ctx, p.name, p.items);
        if (!ok) return null;
        return p.name;
    }

    /**
     * Build a pack from a ZIP archive: image/video entries (extracted and
     * uploaded to the encrypted media store so the pack stays shareable),
     * plus an optional manifest.json whose local file references resolve
     * against the archive contents. Remote items in a manifest are kept
     * as-is. Returns null when nothing usable was found.
     */
    public static Pack fromZip(Context ctx, java.io.InputStream in, String suggestedName) {
        if (ctx == null || in == null) return null;
        java.util.LinkedHashMap<String, java.io.File> files = new java.util.LinkedHashMap<>();
        byte[] manifestBytes = null;
        int entries = 0, accepted = 0, skipNonMedia = 0, skipLarge = 0, tgsCount = 0;
        String magic = "";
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
            com.haligali.messenger.util.DiagLog.i("STICKER", "zip magic=" + magic);
            java.util.zip.ZipInputStream zin =
                    new java.util.zip.ZipInputStream(bin, java.nio.charset.StandardCharsets.UTF_8);
            java.util.zip.ZipEntry entry;
            int count = 0;
            long total = 0;
            byte[] buf = new byte[8192];
            while ((entry = zin.getNextEntry()) != null) {
                entries++;
                String name = entry.getName();
                if (name == null) continue;
                name = name.replace('\\', '/'); // tolerate Windows-made zips
                if (name.endsWith("/") || name.contains("__MACOSX")) continue;
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (base.isEmpty() || base.endsWith(".DS_Store")) continue;
                if (entries <= 60) {
                    com.haligali.messenger.util.DiagLog.i("STICKER",
                            "zip entry #" + entries + " name=" + base + " size=" + entry.getSize()
                                    + " method=" + entry.getMethod());
                }
                if (base.equalsIgnoreCase("manifest.json") || base.equalsIgnoreCase("pack.json")
                        || base.equalsIgnoreCase("stickers.json") || base.equalsIgnoreCase("index.json")
                        || base.equalsIgnoreCase("meta.json")) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        if (bos.size() + n > 512 * 1024) break;
                        bos.write(buf, 0, n);
                    }
                    manifestBytes = bos.toByteArray();
                    continue;
                }
                String lc = base.toLowerCase(java.util.Locale.ROOT);
                if (lc.endsWith(".tgs")) tgsCount++;
                boolean media = lc.endsWith(".png") || lc.endsWith(".jpg") || lc.endsWith(".jpeg")
                        || lc.endsWith(".webp") || lc.endsWith(".gif") || lc.endsWith(".apng")
                        || lc.endsWith(".avif") || lc.endsWith(".bmp") || lc.endsWith(".heic")
                        || lc.endsWith(".heif")
                        || lc.endsWith(".mp4") || lc.endsWith(".webm");
                if (!media) { skipNonMedia++; continue; }
                if (++count > 100 || total > 200L * 1024 * 1024) { skipLarge++; continue; }
                String safe = base.replaceAll("[^A-Za-z0-9_.-]", "_");
                java.io.File out = new java.io.File(dir, safe);
                long written = 0;
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) {
                        written += n;
                        if (written > 25L * 1024 * 1024) break;
                        fos.write(buf, 0, n);
                    }
                }
                if (written > 0 && written <= 25L * 1024 * 1024) {
                    files.put(base, out);
                    total += written;
                    accepted++;
                } else {
                    skipLarge++;
                    com.haligali.messenger.util.DiagLog.w("STICKER",
                            "zip entry too large/empty: " + base + " bytes=" + written);
                    //noinspection ResultOfMethodCallIgnored
                    out.delete();
                }
            }
            zin.close();
        } catch (Throwable t) {
            com.haligali.messenger.util.DiagLog.w("STICKER", "zip extract failed: " + t);
        }
        com.haligali.messenger.util.DiagLog.i("STICKER",
                "zip summary magic=" + magic + " entries=" + entries + " accepted=" + accepted
                        + " skipNonMedia=" + skipNonMedia + " skipLarge=" + skipLarge
                        + " tgs=" + tgsCount + " files=" + files.size()
                        + " manifest=" + (manifestBytes != null));

        // Manifest present: honor its order/names, resolving local files.
        if (manifestBytes != null && manifestBytes.length > 0) {
            try {
                Pack mp = fromJsonManifest(new JSONObject(new String(manifestBytes, "UTF-8")));
                if (mp != null) {
                    java.util.ArrayList<Sticker> items = new ArrayList<>();
                    for (Sticker s : mp.items) {
                        if (s == null) continue;
                        if (s.url != null && !s.url.contains("://")) {
                            String base = s.url.substring(s.url.lastIndexOf('/') + 1);
                            java.io.File f = files.get(base);
                            if (f == null) continue;
                            Sticker uploaded = uploadLocalFile(ctx, f);
                            if (uploaded != null) items.add(uploaded);
                        } else {
                            items.add(s);
                        }
                    }
                    if (!items.isEmpty()) {
                        String nm = suggestedName != null && !suggestedName.trim().isEmpty()
                                ? suggestedName.trim() : mp.name;
                        return new Pack(nm, items, false);
                    }
                }
            } catch (Throwable ignored) {}
        }

        if (files.isEmpty()) return null;
        java.util.ArrayList<java.io.File> ordered = new java.util.ArrayList<>(files.values());
        java.util.Collections.sort(ordered, (a, b) -> a.getName().compareTo(b.getName()));
        java.util.ArrayList<Sticker> items = new ArrayList<>();
        for (java.io.File f : ordered) {
            Sticker uploaded = uploadLocalFile(ctx, f);
            if (uploaded != null) items.add(uploaded);
        }
        if (items.isEmpty()) return null;
        String nm = suggestedName != null && !suggestedName.trim().isEmpty()
                ? suggestedName.trim() : "Мой набор";
        return new Pack(nm, items, false);
    }

    private static Sticker uploadLocalFile(Context ctx, java.io.File file) {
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
            // Same upload path as chat media: direct HTTP first, XEP-0363 slot
            // fallback when the direct endpoint is unreachable (e.g. carrier
            // blocking the non-standard port). The direct-only call used
            // before made ZIP import fail outright on such networks.
            MediaStore.UploadResult up = com.haligali.messenger.XmppManager.get(ctx)
                    .uploadMediaEncrypted(android.net.Uri.fromFile(effective));
            if (up == null || up.url == null) return null;
            com.haligali.messenger.util.DiagLog.i("STICKER",
                    "zip upload ok " + effectiveName + " bytes=" + effective.length() + " mime=" + mime);
            return mime.startsWith("video")
                    ? Sticker.remoteVideo(up.url, up.keyB64, mime, effectiveName)
                    : Sticker.remoteImage(up.url, up.keyB64, mime, effectiveName);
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
    public static String findDeepLink(String text) {
        if (text == null) return null;
        // hydra://stickerpack... (legacy: haligali://stickerpack)
        int i = text.indexOf(com.haligali.messenger.util.DeepLinks.STICKER_PACK);
        if (i < 0) i = text.indexOf(com.haligali.messenger.util.DeepLinks.LEGACY_SCHEME + "://stickerpack");
        if (i >= 0) {
            int end = text.indexOf(' ', i);
            if (end < 0) end = text.length();
            return text.substring(i, end);
        }
        return null;
    }

    private static android.content.SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
