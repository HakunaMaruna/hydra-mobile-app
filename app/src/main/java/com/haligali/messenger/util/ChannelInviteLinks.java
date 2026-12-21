package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Invite links of a channel: token, expiry, usage limit and revocation.
 *
 * The server is the source of truth (see XmppManager's server-invite IQ
 * methods): tokens are minted there and only their hashes exist server-side.
 * The plaintexts of links created on this device are cached in this build's
 * own preferences (one JSON list per room) so the settings screen can show
 * and copy them; links of another device or admin are therefore not visible
 * here, but use counts and revocations made elsewhere are merged back via
 * {@link #refreshFromServer}.
 */
public final class ChannelInviteLinks {
    private static final String PREFS = "hg_channel_links";

    /** One invite link of a channel. */
    public static final class Link {
        public final String token;
        public final long createdAt;
        public final long expiresAt;   // 0 = never
        public final int maxUses;      // 0 = unlimited
        public final int uses;
        public final boolean revoked;
        /** True when joining needs an admin-confirmed request, not just the link. */
        public final boolean requestNeeded;

        Link(String token, long createdAt, long expiresAt, int maxUses, int uses,
             boolean revoked, boolean requestNeeded) {
            this.token = token;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.maxUses = maxUses;
            this.uses = uses;
            this.revoked = revoked;
            this.requestNeeded = requestNeeded;
        }

        public boolean expired() { return expiresAt > 0L && System.currentTimeMillis() >= expiresAt; }

        public boolean usable() {
            return !revoked && !expired() && (maxUses <= 0 || uses < maxUses);
        }

        @NonNull public String url(@NonNull String roomJid) { return ChannelAddress.inviteLink(roomJid, token); }
    }

    private ChannelInviteLinks() {}

    private static SharedPreferences sp(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static String k(String roomJid) {
        return ChannelAddress.username(roomJid) + "|links";
    }

    @NonNull public static List<Link> list(@NonNull Context ctx, @NonNull String roomJid) {
        ArrayList<Link> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(sp(ctx).getString(k(roomJid), "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                String token = o.optString("t", "");
                if (token.isEmpty()) continue;
                out.add(new Link(token, o.optLong("c", 0L), o.optLong("e", 0L),
                        o.optInt("m", 0), o.optInt("u", 0), o.optBoolean("r", false),
                        o.optBoolean("q", false)));
            }
        } catch (Throwable ignored) {}
        return out;
    }

    /** Newest first, so the fresh link is at the top of the settings list.
     *  Local-only mint kept for offline fallback; new links should come from
     *  the server via {@link #saveServerLink} so limits actually enforce. */
    @NonNull public static Link create(@NonNull Context ctx, @NonNull String roomJid, int days, int maxUses) {
        List<Link> all = list(ctx, roomJid);
        String token = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        long now = System.currentTimeMillis();
        long expires = days > 0 ? now + days * 24L * 60L * 60L * 1000L : 0L;
        Link link = new Link(token, now, expires, maxUses, 0, false, false);
        all.add(0, link);
        save(ctx, roomJid, all);
        return link;
    }

    /** Cache a plaintext token the server just minted (shown once, there). */
    @NonNull public static Link saveServerLink(@NonNull Context ctx, @NonNull String roomJid, @NonNull String token,
                                      int days, int maxUses, boolean requestNeeded) {
        List<Link> all = list(ctx, roomJid);
        long now = System.currentTimeMillis();
        long expires = days > 0 ? now + days * 24L * 60L * 60L * 1000L : 0L;
        Link link = new Link(token, now, expires, maxUses, 0, false, requestNeeded);
        all.add(0, link);
        save(ctx, roomJid, all);
        return link;
    }

    /**
     * Merge server-reported counters/revocation into the locally cached
     * plaintexts, matched by SHA-256(token) — the only form the server knows.
     * Server timestamps are seconds; local ones are milliseconds.
     * Returns true when anything changed (the caller should re-render).
     */
    public static boolean refreshFromServer(@NonNull Context ctx, @NonNull String roomJid,
                                            @Nullable java.util.List<com.haligali.messenger.XmppManager.ServerInvite> server) {
        if (server == null || server.isEmpty()) return false;
        java.util.Map<String, com.haligali.messenger.XmppManager.ServerInvite> byHash =
                new java.util.HashMap<>();
        for (com.haligali.messenger.XmppManager.ServerInvite s : server) {
            if (s.hash != null && !s.hash.isEmpty()) {
                byHash.put(s.hash.toLowerCase(java.util.Locale.ROOT), s);
            }
        }
        List<Link> all = list(ctx, roomJid);
        boolean changed = false;
        for (int i = 0; i < all.size(); i++) {
            Link l = all.get(i);
            com.haligali.messenger.XmppManager.ServerInvite s = byHash.get(sha256Hex(l.token));
            if (s == null) continue;
            Link nl = new Link(l.token,
                    s.created > 0L ? s.created * 1000L : l.createdAt,
                    s.expires > 0L ? s.expires * 1000L : 0L,
                    s.maxUses, s.uses, s.revoked, s.requestNeeded);
            if (nl.createdAt != l.createdAt || nl.expiresAt != l.expiresAt
                    || nl.maxUses != l.maxUses || nl.uses != l.uses
                    || nl.revoked != l.revoked || nl.requestNeeded != l.requestNeeded) {
                all.set(i, nl);
                changed = true;
            }
        }
        if (changed) save(ctx, roomJid, all);
        return changed;
    }

    static String sha256Hex(String value) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static boolean revoke(@NonNull Context ctx, @NonNull String roomJid, @Nullable String token) {
        if (token == null) return false;
        List<Link> all = list(ctx, roomJid);
        boolean found = false;
        for (int i = 0; i < all.size(); i++) {
            Link l = all.get(i);
            if (!l.token.equals(token)) continue;
            all.set(i, new Link(l.token, l.createdAt, l.expiresAt, l.maxUses, l.uses, true, l.requestNeeded));
            found = true;
        }
        if (found) save(ctx, roomJid, all);
        return found;
    }

    /**
     * Spend one use of a link. Returns true and bumps the counter when the link
     * is still valid, false when it is expired, revoked or used up.
     */
    public static boolean redeem(@NonNull Context ctx, @NonNull String roomJid, @Nullable String token) {
        if (token == null) return false;
        List<Link> all = list(ctx, roomJid);
        for (int i = 0; i < all.size(); i++) {
            Link l = all.get(i);
            if (!l.token.equals(token)) continue;
            if (!l.usable()) return false;
            all.set(i, new Link(l.token, l.createdAt, l.expiresAt, l.maxUses, l.uses + 1, l.revoked, l.requestNeeded));
            save(ctx, roomJid, all);
            return true;
        }
        return false;
    }

    private static void save(Context ctx, String roomJid, List<Link> links) {
        JSONArray a = new JSONArray();
        for (Link l : links) {
            try {
                JSONObject o = new JSONObject();
                o.put("t", l.token);
                o.put("c", l.createdAt);
                o.put("e", l.expiresAt);
                o.put("m", l.maxUses);
                o.put("u", l.uses);
                o.put("r", l.revoked);
                o.put("q", l.requestNeeded);
                a.put(o);
            } catch (Throwable ignored) {}
        }
        sp(ctx).edit().putString(k(roomJid), a.toString()).apply();
    }
}
