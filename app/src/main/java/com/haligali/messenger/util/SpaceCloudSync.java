package com.haligali.messenger.util;

import android.content.Context;

import com.haligali.messenger.XmppManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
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

    private static JSONObject request(Context ctx, String method, String path,
                                      JSONObject body, boolean auth) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(API + path).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Accept", "application/json");
            if (auth) {
                String[] creds = credentials(ctx);
                if (creds == null) return null;
                String basic = Base64.getEncoder().encodeToString(
                        (creds[0] + ":" + creds[1]).getBytes(StandardCharsets.UTF_8));
                conn.setRequestProperty("Authorization", "Basic " + basic);
            }
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                if (bytes.length > MAX_RESPONSE) return null;
                try (OutputStream out = conn.getOutputStream()) { out.write(bytes); }
            }
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return null;
            String text;
            try (InputStream source = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = source.read(buf)) >= 0) {
                    if (out.size() + n > MAX_RESPONSE) return null;
                    out.write(buf, 0, n);
                }
                text = out.toString("UTF-8");
            }
            if (code < 200 || code >= 300) {
                DiagLog.w("SPACE", "server request failed code=" + code + " route=" + logRoute(path));
                return null;
            }
            return new JSONObject(text);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server request failed route=" + logRoute(path) + ": " + t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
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

    public static List<CommunityStore.Community> fetchJoined(Context ctx) {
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
        return out;
    }

    public static JSONObject publish(Context ctx, CommunityStore.Community cm,
                                     String slug, String visibility) {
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
            return response;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "publish failed: " + t);
            return null;
        } finally {
            if (!saved) CommunityStore.restoreLocalContent(ctx, cm.id,
                    oldVisibility, oldPeers, oldLocalPeers);
        }
    }

    public static JSONObject preview(Context ctx, String slug, String token) {
        try {
            String route = "/public/spaces/" + URLEncoder.encode(slug, "UTF-8");
            if (token != null && !token.isEmpty()) route += "?t=" + URLEncoder.encode(token, "UTF-8");
            JSONObject response = request(ctx, "GET", route, null, false);
            return response == null ? null : response.optJSONObject("space");
        } catch (Throwable t) {
            DiagLog.w("SPACE", "preview failed: " + t);
            return null;
        }
    }

    public static JSONObject requestJoin(Context ctx, String slug, String token) {
        try {
            JSONObject body = new JSONObject().put("slug", slug).put("token", token == null ? "" : token);
            return request(ctx, "POST", "/me/spaces/join", body, true);
        } catch (Throwable t) {
            DiagLog.w("SPACE", "join failed: " + t);
            return null;
        }
    }

    public static CommunityStore.Community join(Context ctx, String slug, String token) {
        JSONObject response = requestJoin(ctx, slug, token);
        JSONObject remote = response == null ? null : response.optJSONObject("space");
        if (remote == null || response.optBoolean("pending", false)
                || remote.optBoolean("pending", false)) return null;
        return CommunityStore.mergeRemote(ctx, remote);
    }

    public static String createInvite(Context ctx, String slug, int expiresInHours, int maxUses) {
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

    public static CommunityStore.Community revokeInvite(Context ctx, String slug, String inviteId) {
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

    public static String rotateInvite(Context ctx, String slug) {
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

    public static boolean removeFromServer(Context ctx, String slug) {
        try {
            return request(ctx, "POST", "/me/spaces/delete",
                    new JSONObject().put("slug", slug), true) != null;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server delete failed: " + t);
            return false;
        }
    }

    public static CommunityStore.Community refreshSpace(Context ctx, String slug) {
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

    public static CommunityStore.Community setMemberRole(Context ctx, String slug,
                                                         String member, String role) {
        return memberAction(ctx, "/me/spaces/members/role", slug, member, role);
    }

    public static CommunityStore.Community removeMember(Context ctx, String slug, String member) {
        return memberAction(ctx, "/me/spaces/members/remove", slug, member, null);
    }

    public static CommunityStore.Community transferOwnership(Context ctx, String slug,
                                                             String member) {
        return memberAction(ctx, "/me/spaces/transfer", slug, member, null);
    }

    public static CommunityStore.Community approveRequest(Context ctx, String slug, String member) {
        return memberAction(ctx, "/me/spaces/requests/approve", slug, member, null);
    }

    public static CommunityStore.Community rejectRequest(Context ctx, String slug, String member) {
        return memberAction(ctx, "/me/spaces/requests/reject", slug, member, null);
    }

    public static boolean leave(Context ctx, String slug) {
        try {
            return request(ctx, "POST", "/me/spaces/leave",
                    new JSONObject().put("slug", slug), true) != null;
        } catch (Throwable t) {
            DiagLog.w("SPACE", "server leave failed: " + t);
            return false;
        }
    }

    public static String deeplink(String slug, String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return "";
        return "hydra://my_space/" + canonical
                + (token == null || token.isEmpty() ? "" : "?t=" + token);
    }

    public static String webLink(String slug, String token) {
        String canonical = Usernames.spaceSlug(slug);
        if (canonical.isEmpty()) return "";
        return "https://hydrachat.online/my_space/" + canonical
                + (token == null || token.isEmpty() ? "" : "?t=" + token);
    }
}
