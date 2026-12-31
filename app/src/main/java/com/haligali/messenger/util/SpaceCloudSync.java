package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import com.haligali.messenger.XmppManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** HTTPS sync and share links for server-backed spaces. Call network methods off the UI thread. */
public final class SpaceCloudSync {
    private static final String API = "https://panel.hydrachat.online/api";
    private static final int MAX_RESPONSE = 512 * 1024;

    private SpaceCloudSync() {}

    private static String[] credentials(Context ctx) {
        try {
            XmppManager xm = XmppManager.get(ctx);
            String user = xm.ownLocalpart();
            String password = xm.savedPassword();
            if (user != null && !user.isEmpty() && password != null && !password.isEmpty()) {
                return new String[]{user, password};
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String logRoute(String path) {
        if (path == null) return "";
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query) + "?…";
    }

    /**
     * Result-typed API call (remediation 2.3.1): failures carry a categorized
     * {@link AppException} (AUTH/NETWORK/TIMEOUT/SERVER/PARSE/NOT_FOUND/FORBIDDEN).
     */
    @NonNull public static Result<JSONObject> requestResult(@NonNull Context ctx, @NonNull String method, @NonNull String path,
                                                   @Nullable JSONObject body, boolean auth) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(API + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept", "application/json");
            if (auth) {
                String[] creds = credentials(ctx);
                if (creds == null) {
                    return Result.failure(new AppException(AppException.Code.AUTH, "no credentials"));
                }
                String basic = Base64.getEncoder().encodeToString(
                        (creds[0] + ":" + creds[1]).getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Authorization", "Basic " + basic);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_RESPONSE) {
                    return Result.failure(new AppException(AppException.Code.SERVER, "request too large"));
                }
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                DiagLog.w("SPACE", "server request failed code=" + code + " route=" + logRoute(path));
                return Result.failure(httpFailure(code));
            }
            InputStream in = conn.getInputStream();
            if (in == null) {
                return Result.failure(new AppException(AppException.Code.SERVER, "empty response"));
            }
            String text;
            try (InputStream source = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = source.read(buf)) >= 0) {
                    if (out.size() + n > MAX_RESPONSE) {
                        return Result.failure(new AppException(AppException.Code.PARSE, "response too large"));
                    }
                    out.write(buf, 0, n);
                }
                text = out.toString("UTF-8");
            }
            com.google.gson.JsonObject parsed = ApiJson.parseObjectStrict(text, "space api");
            return Result.success(new JSONObject(parsed.toString()));
        } catch (AppException e) {
            DiagLog.w("SPACE", "server response validation failed route=" + logRoute(path) + ": " + e);
            return Result.failure(e);
        } catch (java.net.SocketTimeoutException e) {
            DiagLog.w("SPACE", "server request timeout route=" + logRoute(path) + ": " + e);
            return Result.failure(new AppException(AppException.Code.TIMEOUT, "request timeout", e));
        } catch (org.json.JSONException e) {
            DiagLog.w("SPACE", "server response parse failed route=" + logRoute(path) + ": " + e);
            return Result.failure(new AppException(AppException.Code.PARSE, "bad json", e));
        } catch (java.io.IOException e) {
            DiagLog.w("SPACE", "server request network error route=" + logRoute(path) + ": " + e);
            return Result.failure(new AppException(AppException.Code.NETWORK, "network error", e));
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server request failed route=" + logRoute(path) + ": " + t);
            return Result.failure(new AppException(AppException.Code.UNKNOWN, "request failed", t));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Map a non-2xx HTTP status to a categorized error. */
    static AppException httpFailure(int code) {
        if (code == 401) return new AppException(AppException.Code.AUTH, "unauthorized");
        if (code == 403) return new AppException(AppException.Code.FORBIDDEN, "forbidden");
        if (code == 404) return new AppException(AppException.Code.NOT_FOUND, "not found");
        return new AppException(AppException.Code.SERVER, "HTTP " + code);
    }

    private static JSONObject request(Context ctx, String method, String path,
                                      JSONObject body, boolean auth) {
        return requestResult(ctx, method, path, body, auth).getData();
    }

    private static List<String> members(JSONObject obj) {
        return stringList(obj == null ? null : obj.optJSONArray("members"));
    }

    private static List<String> admins(JSONObject obj) {
        return stringList(obj == null ? null : obj.optJSONArray("admins"));
    }

    private static List<String> stringList(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr != null) for (int i = 0; i < arr.length(); i++) {
            String value = arr.optString(i, "");
            if (!value.isEmpty()) out.add(value);
        }
        return out;
    }

    @Nullable public static List<CommunityStore.Community> fetchJoined(@NonNull Context ctx) {
        JSONObject response = request(ctx, "GET", "/me/spaces", null, true);
        JSONArray arr = response == null ? null : response.optJSONArray("spaces");
        if (arr == null) return null;
        List<CommunityStore.Community> out = new ArrayList<>();
        java.util.Set<String> slugs = new java.util.HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject row = arr.optJSONObject(i);
            CommunityStore.Community cm = CommunityStore.mergeRemote(ctx, row);
            if (cm != null) {
                out.add(cm);
                if (cm.slug != null) slugs.add(cm.slug);
            }
        }
        CommunityStore.reconcileRemote(ctx, slugs);
        for (CommunityStore.Community cm : out) {
            try { syncPhoto(ctx, cm); } catch (Throwable ignored) {}
        }
        return out;
    }

    @Nullable public static JSONObject publish(@NonNull Context ctx, @Nullable CommunityStore.Community cm,
                                     @NonNull String slug, @NonNull String visibility) {
        if (cm == null) return null;
        List<String> oldPeers = new ArrayList<>(cm.peers);
        List<String> oldLocalPeers = new ArrayList<>(cm.localPeers);
        String oldVisibility = cm.visibility;
        boolean saved = false;
        try {
            CommunityStore.Community prepared = CommunityStore.prepareForShare(ctx, cm.id, visibility);
            if (prepared == null || prepared.peers.size() > 500) return null;
            JSONArray peers = new JSONArray();
            for (String peer : prepared.peers) peers.put(peer);
            JSONObject body = new JSONObject()
                    .put("slug", slug)
                    .put("name", prepared.name)
                    .put("description", prepared.description == null ? "" : prepared.description)
                    .put("joinMode", prepared.joinMode == null ? "open" : prepared.joinMode)
                    .put("listed", prepared.listed)
                    .put("visibility", visibility)
                    .put("peers", peers);
            JSONObject response = request(ctx, "POST", "/me/spaces", body, true);
            if (response == null) return null;
            JSONObject remote = response.optJSONObject("space");
            if (remote == null) return null;
            String token = response.optString("inviteToken", "");
            CommunityStore.applyPublishedPeers(ctx, cm.id, stringList(remote.optJSONArray("peers")));
            String tokenUpdate = "public".equals(visibility) ? "" : (token.isEmpty() ? null : token);
            String canonicalSlug = remote.optString("slug", slug);
            String description = remote.has("description")
                    ? remote.optString("description", "") : prepared.description;
            CommunityStore.setSharing(ctx, cm.id, canonicalSlug, visibility,
                    remote.optString("owner", ""), tokenUpdate, members(remote),
                    admins(remote), description);
            CommunityStore.mergeRemote(ctx, remote);
            saved = true;
            if (remote.has("photoUpdatedAt") && remote.optLong("photoUpdatedAt", 0L) == 0L) {
                CommunityStore.Community after = CommunityStore.bySlug(ctx, canonicalSlug);
                if (after != null && after.photo != null) {
                    uploadPhoto(ctx, canonicalSlug, after.photo);
                }
            }
            return response;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "publish failed: " + t);
            return null;
        } finally {
            if (!saved) CommunityStore.restoreLocalContent(ctx, cm.id,
                    oldVisibility, oldPeers, oldLocalPeers);
        }
    }

    /** Search public spaces listed by their owners. Returns null on network failure. */
    @Nullable public static List<JSONObject> fetchCatalog(@NonNull Context ctx, @Nullable String query) {
        List<JSONObject> out = new ArrayList<>();
        try {
            String route = "/public/spaces";
            if (query != null && !query.trim().isEmpty()) {
                route += "?q=" + URLEncoder.encode(query.trim(), "UTF-8");
            }
            JSONObject response = request(ctx, "GET", route, null, false);
            JSONArray arr = response == null ? null : response.optJSONArray("spaces");
            if (response == null) return null;
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject row = arr.optJSONObject(i);
                    if (row != null) out.add(row);
                }
            }
            return out;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "catalog failed: " + t);
            return null;
        }
    }

    /** Small in-memory cache of public space avatars, keyed by slug and photo version. */
    private static final java.util.Map<String, Bitmap> PUBLIC_PHOTOS = new java.util.HashMap<>();

    /** Returns an already loaded public space avatar, or null when it must be fetched. */
    @Nullable public static Bitmap cachedPublicPhoto(@NonNull String slug, long version) {
        synchronized (PUBLIC_PHOTOS) { return PUBLIC_PHOTOS.get(slug + "|" + version); }
    }

    /**
     * Fetches the avatar of a public space for a catalog card. Blocking call:
     * run it off the UI thread. Returns null when the space has no photo.
     */
    @Nullable public static Bitmap fetchPublicPhoto(@NonNull String slug, long version) {
        Bitmap cached = cachedPublicPhoto(slug, version);
        if (cached != null) return cached;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(API + "/public/spaces/"
                    + URLEncoder.encode(slug, "UTF-8") + "/photo").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(10000);
            conn.setRequestProperty("Accept", "image/*");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            byte[] bytes;
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                if (in == null) return null;
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > 3 * 1024 * 1024) return null;
                    out.write(buf, 0, n);
                }
                bytes = out.toByteArray();
            }
            if (bytes.length == 0) return null;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = 2;
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (bmp == null) return null;
            synchronized (PUBLIC_PHOTOS) {
                if (PUBLIC_PHOTOS.size() > 24) PUBLIC_PHOTOS.clear();
                PUBLIC_PHOTOS.put(slug + "|" + version, bmp);
            }
            return bmp;
        } catch (java.io.IOException e) {
            DiagLog.w("SPACE", "catalog photo failed: " + e);
            return null;
        } catch (RuntimeException e) {
            DiagLog.w("SPACE", "catalog photo failed: " + e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @NonNull public static Result<JSONObject> previewResult(@NonNull Context ctx, @NonNull String slug, @Nullable String token) {
        try {
            String route = "/public/spaces/" + URLEncoder.encode(slug, "UTF-8");
            if (token != null && !token.isEmpty()) route += "?t=" + URLEncoder.encode(token, "UTF-8");
            Result<JSONObject> response = requestResult(ctx, "GET", route, null, false);
            if (response.isFailure()) return response;
            JSONObject space = response.getData().optJSONObject("space");
            if (space == null) {
                return Result.failure(new AppException(AppException.Code.PARSE, "missing space"));
            }
            ApiJson.validateSpace(ApiJson.parseObjectStrict(space.toString(), "space"));
            return Result.success(space);
        } catch (AppException e) {
            return Result.failure(e);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "preview failed: " + t);
            return Result.failure(new AppException(AppException.Code.PARSE, "preview failed", t));
        }
    }

    @NonNull public static JSONObject preview(@NonNull Context ctx, @NonNull String slug, @NonNull String token) {
        return previewResult(ctx, slug, token).getData();
    }

    @Nullable public static JSONObject requestJoin(@NonNull Context ctx, @NonNull String slug, @Nullable String token) {
        try {
            JSONObject body = new JSONObject().put("slug", slug).put("token", token == null ? "" : token);
            return request(ctx, "POST", "/me/spaces/join", body, true);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "join failed: " + t);
            return null;
        }
    }

    @Nullable public static CommunityStore.Community join(@NonNull Context ctx, @NonNull String slug, @NonNull String token) {
        JSONObject response = requestJoin(ctx, slug, token);
        JSONObject remote = response == null ? null : response.optJSONObject("space");
        if (remote == null || response.optBoolean("pending", false)
                || remote.optBoolean("pending", false)) return null;
        return CommunityStore.mergeRemote(ctx, remote);
    }

    @Nullable public static String createInvite(@NonNull Context ctx, @NonNull String slug, int expiresInHours, int maxUses) {
        try {
            JSONObject body = new JSONObject().put("slug", slug)
                    .put("expiresInHours", Math.max(0, expiresInHours))
                    .put("maxUses", Math.max(0, maxUses));
            JSONObject response = request(ctx, "POST", "/me/spaces/invites/create", body, true);
            if (response == null) return null;
            String token = response.optString("inviteToken", "");
            JSONObject remote = response.optJSONObject("space");
            if (token.isEmpty() || remote == null) return null;
            CommunityStore.Community cm = CommunityStore.mergeRemote(ctx, remote);
            if (cm == null) return null;
            CommunityStore.setSharing(ctx, cm.id, cm.slug, "private", cm.owner, token,
                    cm.members, cm.admins, cm.description);
            CommunityStore.mergeRemote(ctx, remote);
            return token;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "create invite failed: " + t);
            return null;
        }
    }

    @Nullable public static CommunityStore.Community revokeInvite(@NonNull Context ctx, @NonNull String slug, @NonNull String inviteId) {
        try {
            JSONObject body = new JSONObject().put("slug", slug).put("invite", inviteId);
            JSONObject response = request(ctx, "POST", "/me/spaces/invites/revoke", body, true);
            JSONObject remote = response == null ? null : response.optJSONObject("space");
            return remote == null ? null : CommunityStore.mergeRemote(ctx, remote);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "revoke invite failed: " + t);
            return null;
        }
    }

    @Nullable public static String rotateInvite(@NonNull Context ctx, @NonNull String slug) {
        try {
            JSONObject response = request(ctx, "POST", "/me/spaces/rotate-token",
                    new JSONObject().put("slug", slug), true);
            if (response == null) return null;
            String token = response.optString("inviteToken", "");
            JSONObject remote = response.optJSONObject("space");
            if (token.isEmpty() || remote == null) return null;
            CommunityStore.Community cm = CommunityStore.mergeRemote(ctx, remote);
            if (cm == null) return null;
            CommunityStore.setSharing(ctx, cm.id, slug, "private", cm.owner, token,
                    cm.members, cm.admins, cm.description);
            CommunityStore.mergeRemote(ctx, remote);
            return token;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "invite rotation failed: " + t);
            return null;
        }
    }

    public static boolean removeFromServer(@NonNull Context ctx, @NonNull String slug) {
        try {
            return request(ctx, "POST", "/me/spaces/delete",
                    new JSONObject().put("slug", slug), true) != null;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server delete failed: " + t);
            return false;
        }
    }

    @Nullable public static CommunityStore.Community refreshSpace(@NonNull Context ctx, @NonNull String slug) {
        JSONObject response = request(ctx, "GET", "/me/spaces", null, true);
        JSONArray arr = response == null ? null : response.optJSONArray("spaces");
        if (arr == null) return null;
        String wanted = Usernames.spaceSlug(slug);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject row = arr.optJSONObject(i);
            if (row == null) continue;
            if (Usernames.spaceSlug(row.optString("slug", "")).equals(wanted)) {
                return CommunityStore.mergeRemote(ctx, row);
            }
        }
        return null;
    }

    private static CommunityStore.Community memberAction(Context ctx, String route,
                                                         String slug, String member,
                                                         String role) {
        try {
            JSONObject body = new JSONObject().put("slug", slug).put("member", member);
            if (role != null) body.put("role", role);
            JSONObject response = request(ctx, "POST", route, body, true);
            JSONObject remote = response == null ? null : response.optJSONObject("space");
            return remote == null ? null : CommunityStore.mergeRemote(ctx, remote);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "member action failed: " + t);
            return null;
        }
    }

    @NonNull public static CommunityStore.Community setMemberRole(@NonNull Context ctx, @NonNull String slug,
                                                         @NonNull String member, @NonNull String role) {
        return memberAction(ctx, "/me/spaces/members/role", slug, member, role);
    }

    @NonNull public static CommunityStore.Community removeMember(@NonNull Context ctx, @NonNull String slug, @NonNull String member) {
        return memberAction(ctx, "/me/spaces/members/remove", slug, member, null);
    }

    @NonNull public static CommunityStore.Community transferOwnership(@NonNull Context ctx, @NonNull String slug,
                                                             @NonNull String member) {
        return memberAction(ctx, "/me/spaces/transfer", slug, member, null);
    }

    @NonNull public static CommunityStore.Community approveRequest(@NonNull Context ctx, @NonNull String slug, @NonNull String member) {
        return memberAction(ctx, "/me/spaces/requests/approve", slug, member, null);
    }

    @NonNull public static CommunityStore.Community rejectRequest(@NonNull Context ctx, @NonNull String slug, @NonNull String member) {
        return memberAction(ctx, "/me/spaces/requests/reject", slug, member, null);
    }

    @NonNull public static CommunityStore.Community banMember(@NonNull Context ctx, @NonNull String slug, @NonNull String member) {
        return memberAction(ctx, "/me/spaces/members/ban", slug, member, null);
    }

    @NonNull public static CommunityStore.Community unbanMember(@NonNull Context ctx, @NonNull String slug, @NonNull String member) {
        return memberAction(ctx, "/me/spaces/members/unban", slug, member, null);
    }

    private static byte[] encodeSpacePhoto(String path) {
        try {
            Bitmap src = BitmapFactory.decodeFile(path);
            if (src == null) return null;
            int w = src.getWidth();
            int h = src.getHeight();
            if (w <= 0 || h <= 0) return null;
            int max = 512;
            float scale = Math.min(1f, max / (float) Math.max(w, h));
            Bitmap scaled = scale < 1f
                    ? Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * scale)),
                            Math.max(1, Math.round(h * scale)), true)
                    : src;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int quality = 82;
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
            while (out.size() > 180 * 1024 && quality > 30) {
                out.reset();
                quality -= 10;
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, out);
            }
            if (out.size() > 200 * 1024) return null;
            return out.toByteArray();
        } catch (Throwable t) {
            DiagLog.w("SPACE", "photo encode failed: " + t);
            return null;
        }
    }

    /** Upload the local space photo; server keeps a compact 512px JPEG. */
    public static boolean uploadPhoto(@Nullable Context ctx, @Nullable String slug, @Nullable String path) {
        if (ctx == null || slug == null || slug.isEmpty() || path == null || path.isEmpty()) return false;
        try {
            byte[] raw = encodeSpacePhoto(path);
            if (raw == null || raw.length == 0) return false;
            JSONObject body = new JSONObject()
                    .put("slug", Usernames.spaceSlug(slug))
                    .put("mime", "image/jpeg")
                    .put("data", android.util.Base64.encodeToString(raw, android.util.Base64.NO_WRAP));
            JSONObject response = request(ctx, "POST", "/me/spaces/photo", body, true);
            JSONObject remote = response == null ? null : response.optJSONObject("space");
            if (remote == null) return false;
            CommunityStore.Community cm = CommunityStore.mergeRemote(ctx, remote);
            if (cm == null) return false;
            CommunityStore.setPhoto(ctx, cm.id, path);
            CommunityStore.setPhotoSyncedAt(ctx, cm.id, cm.photoUpdatedAt);
            return true;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "photo upload failed: " + t);
            return false;
        }
    }

    /** Download a newer server photo when the local copy is missing or stale. */
    public static boolean syncPhoto(@Nullable Context ctx, @Nullable CommunityStore.Community cm) {
        if (ctx == null || cm == null || cm.slug == null || cm.slug.isEmpty()) return false;
        if (cm.photoUpdatedAt <= 0 || cm.photoSyncedAt == cm.photoUpdatedAt) return false;
        HttpURLConnection conn = null;
        try {
            String route = "/me/spaces/photo?slug=" + URLEncoder.encode(cm.slug, "UTF-8");
            conn = (HttpURLConnection) new URL(API + route).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            String[] creds = credentials(ctx);
            if (creds == null) return false;
            String basic = java.util.Base64.getEncoder().encodeToString(
                    (creds[0] + ":" + creds[1]).getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + basic);
            int code = conn.getResponseCode();
            if (code != 200) return false;
            byte[] data;
            try (InputStream in = conn.getInputStream();
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    if (out.size() + n > MAX_RESPONSE) return false;
                    out.write(buf, 0, n);
                }
                data = out.toByteArray();
            }
            if (data.length == 0) return false;
            File target = com.haligali.messenger.ui.CommunityUi.photoFile(ctx, cm.id);
            File tmp = new File(target.getAbsolutePath() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) { fos.write(data); }
            if (target.exists() && !target.delete()) {
                // Best-effort replace; writing directly still updates content on Linux/Android.
                try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
            } else if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) { fos.write(data); }
            }
            try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) {}
            CommunityStore.setPhoto(ctx, cm.id, target.getAbsolutePath());
            CommunityStore.setPhotoSyncedAt(ctx, cm.id, cm.photoUpdatedAt);
            return true;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "photo sync failed: " + t);
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public static boolean leave(@NonNull Context ctx, @NonNull String slug) {
        try {
            return request(ctx, "POST", "/me/spaces/leave",
                    new JSONObject().put("slug", slug), true) != null;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server leave failed: " + t);
            return false;
        }
    }

    @NonNull public static String deeplink(@NonNull String slug, @Nullable String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return "";
        return "hydra://my_space/" + canonical
                + (token == null || token.isEmpty() ? "" : "?t=" + token);
    }

    @NonNull public static String webLink(@NonNull String slug, @Nullable String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return "";
        return "https://hydrachat.online/my_space/" + canonical
                + (token == null || token.isEmpty() ? "" : "?t=" + token);
    }
}
