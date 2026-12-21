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

/** Local communities: a named group of channels and chats. */
public final class CommunityStore {

    /** One private invite link created on the server (metadata only, no token). */
    public static final class SpaceInvite {
        public String id = "";
        public long createdAt;
        public long expiresAt;
        public int maxUses;
        public int uses;
        public boolean active = true;
    }

    /** Moderation/activity log entry for a shared space. */
    public static final class SpaceEvent {
        public String id = "";
        public long at;
        public String actor = "";
        public String type = "";
        public String target = "";
        public String detail = "";
    }

    public static final class Community {
        public String id;
        public String name;
        /** Local file path of the space photo, or null. */
        public String photo;
        /** Server alias once this local space is shared. */
        public String slug;
        /** Space description shown on the card and in settings. */
        public String description = "";
        /** open or approval: whether joining needs owner/admin approval. */
        public String joinMode = "open";
        /** local, public or private. */
        public String visibility = "local";
        public String owner;
        /** Pending join requests (visible to owner/admin). */
        public final List<String> joinRequests = new ArrayList<>();
        /** Invite links metadata (visible to owner/admin). */
        public final List<SpaceInvite> invites = new ArrayList<>();
        /** Whether a public space is shown in the public catalog. */
        public boolean listed;
        /** Banned accounts (visible to owner/admin). */
        public final List<String> banned = new ArrayList<>();
        /** Recent moderation events (visible to owner/admin). */
        public final List<SpaceEvent> events = new ArrayList<>();
        /** Server-side photo version (0 when the space has no photo). */
        public long photoUpdatedAt;
        /** Photo version already downloaded or uploaded on this device. */
        public long photoSyncedAt;
        /** Local ordering of peers inside this space. */
        public final List<String> order = new ArrayList<>();
        /** Members with administrator rights (owner is not listed here). */
        public final List<String> admins = new ArrayList<>();
        public final List<String> moderators = new ArrayList<>();
        /** Private invite bearer token, persisted only in encrypted form. */
        public String inviteToken;
        public final List<String> members = new ArrayList<>();
        /** Owner-only entries excluded from an open shared space (DMs/private rooms). */
        public final List<String> localPeers = new ArrayList<>();
        /** Whether this space is archived (hidden from the main list). */
        public boolean archived;
        /** Pinned announcement shown at the top of the space. */
        public String pinnedPost = "";
        /** Peer -> category name for grouping chats inside the space. */
        public final java.util.Map<String, String> peerCategories = new java.util.LinkedHashMap<>();
        public final List<String> peers = new ArrayList<>();
    }

    private static final String PREF = "communities";
    private static final String KEY = "list_v1";

    private CommunityStore() {}

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    @Nullable public static synchronized List<Community> list(@Nullable Context c) {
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
                cm.slug = emptyToNull(o.optString("slug", ""));
                cm.visibility = o.optString("visibility", "local");
                cm.joinMode = o.optString("joinMode", "open");
                cm.photoUpdatedAt = o.optLong("photoUpdatedAt", 0L);
                cm.photoSyncedAt = o.optLong("photoSyncedAt", 0L);
                JSONArray order = o.optJSONArray("order");
                if (order != null) {
                    for (int j = 0; j < order.length(); j++) {
                        String peer = order.optString(j, "");
                        if (!peer.isEmpty() && !cm.order.contains(peer)) cm.order.add(peer);
                    }
                }
                cm.owner = emptyToNull(o.optString("owner", ""));
                cm.description = o.optString("description", "");
                JSONArray requests = o.optJSONArray("joinRequests");
                if (requests != null) {
                    for (int j = 0; j < requests.length(); j++) {
                        String req = requests.optString(j, "");
                        if (!req.isEmpty() && !cm.joinRequests.contains(req)) cm.joinRequests.add(req);
                    }
                }
                JSONArray invites = o.optJSONArray("invites");
                if (invites != null) {
                    for (int j = 0; j < invites.length(); j++) {
                        JSONObject in = invites.optJSONObject(j);
                        if (in == null) continue;
                        SpaceInvite inv = new SpaceInvite();
                        inv.id = in.optString("id", "");
                        inv.createdAt = in.optLong("createdAt", 0L);
                        inv.expiresAt = in.optLong("expiresAt", 0L);
                        inv.maxUses = in.optInt("maxUses", 0);
                        inv.uses = in.optInt("uses", 0);
                        inv.active = in.optBoolean("active", true);
                        if (!inv.id.isEmpty()) cm.invites.add(inv);
                    }
                }
                cm.listed = o.optBoolean("listed", false);
                cm.archived = o.optBoolean("archived", false);
                cm.pinnedPost = o.optString("pinnedPost", "");
                JSONObject cats = o.optJSONObject("peerCategories");
                if (cats != null) {
                    java.util.Iterator<String> it = cats.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        String v = cats.optString(k, "");
                        if (!k.isEmpty() && !v.isEmpty()) cm.peerCategories.put(k, v);
                    }
                }
                JSONArray banned = o.optJSONArray("banned");
                if (banned != null) {
                    for (int j = 0; j < banned.length(); j++) {
                        String user = banned.optString(j, "");
                        if (!user.isEmpty() && !cm.banned.contains(user)) cm.banned.add(user);
                    }
                }
                JSONArray events = o.optJSONArray("events");
                if (events != null) {
                    for (int j = 0; j < events.length(); j++) {
                        JSONObject eo = events.optJSONObject(j);
                        if (eo == null) continue;
                        SpaceEvent ev = new SpaceEvent();
                        ev.id = eo.optString("id", "");
                        ev.at = eo.optLong("at", 0L);
                        ev.actor = eo.optString("actor", "");
                        ev.type = eo.optString("type", "");
                        ev.target = eo.optString("target", "");
                        ev.detail = eo.optString("detail", "");
                        if (!ev.type.isEmpty()) cm.events.add(ev);
                    }
                }
                JSONArray admins = o.optJSONArray("admins");
                if (admins != null) {
                    for (int j = 0; j < admins.length(); j++) {
                        String admin = admins.optString(j, "");
                        if (!admin.isEmpty() && !cm.admins.contains(admin)) cm.admins.add(admin);
                    }
                }
                JSONArray moderators = o.optJSONArray("moderators");
                if (moderators != null) {
                    for (int j = 0; j < moderators.length(); j++) {
                        String moderator = moderators.optString(j, "");
                        if (!moderator.isEmpty() && !cm.moderators.contains(moderator)) cm.moderators.add(moderator);
                    }
                }
                String tokenEnc = o.optString("inviteTokenEnc", "");
                cm.inviteToken = tokenEnc.isEmpty() ? null : SecretBox.decrypt(tokenEnc);
                JSONArray localPeers = o.optJSONArray("localPeers");
                if (localPeers != null) {
                    for (int j = 0; j < localPeers.length(); j++) {
                        String p = localPeers.optString(j, "");
                        if (!p.isEmpty() && !cm.localPeers.contains(p)) cm.localPeers.add(p);
                    }
                }
                JSONArray members = o.optJSONArray("members");
                if (members != null) {
                    for (int j = 0; j < members.length(); j++) {
                        String member = members.optString(j, "");
                        if (!member.isEmpty()) cm.members.add(member);
                    }
                }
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
                o.put("slug", cm.slug == null ? "" : cm.slug);
                o.put("visibility", cm.visibility == null ? "local" : cm.visibility);
                o.put("joinMode", cm.joinMode == null ? "open" : cm.joinMode);
                o.put("listed", cm.listed);
                o.put("archived", cm.archived);
                o.put("pinnedPost", cm.pinnedPost == null ? "" : cm.pinnedPost);
                JSONObject cats = new JSONObject();
                for (java.util.Map.Entry<String, String> e : cm.peerCategories.entrySet()) {
                    try { cats.put(e.getKey(), e.getValue()); } catch (Throwable ignored) {}
                }
                o.put("peerCategories", cats);
                o.put("banned", new JSONArray(cm.banned));
                JSONArray eventsArr = new JSONArray();
                for (SpaceEvent ev : cm.events) {
                    JSONObject eo = new JSONObject();
                    eo.put("id", ev.id);
                    eo.put("at", ev.at);
                    eo.put("actor", ev.actor);
                    eo.put("type", ev.type);
                    eo.put("target", ev.target);
                    eo.put("detail", ev.detail);
                    eventsArr.put(eo);
                }
                o.put("events", eventsArr);
                o.put("photoUpdatedAt", cm.photoUpdatedAt);
                o.put("photoSyncedAt", cm.photoSyncedAt);
                o.put("order", new JSONArray(cm.order));
                o.put("owner", cm.owner == null ? "" : cm.owner);
                o.put("description", cm.description == null ? "" : cm.description);
                o.put("admins", new JSONArray(cm.admins));
                o.put("moderators", new JSONArray(cm.moderators));
                o.put("joinRequests", new JSONArray(cm.joinRequests));
                JSONArray inviteArr = new JSONArray();
                for (SpaceInvite inv : cm.invites) {
                    JSONObject in = new JSONObject();
                    in.put("id", inv.id);
                    in.put("createdAt", inv.createdAt);
                    in.put("expiresAt", inv.expiresAt);
                    in.put("maxUses", inv.maxUses);
                    in.put("uses", inv.uses);
                    in.put("active", inv.active);
                    inviteArr.put(in);
                }
                o.put("invites", inviteArr);
                String tokenEnc = cm.inviteToken == null ? null : SecretBox.encrypt(cm.inviteToken);
                o.put("inviteTokenEnc", tokenEnc == null ? "" : tokenEnc);
                o.put("members", new JSONArray(cm.members));
                o.put("localPeers", new JSONArray(cm.localPeers));
                o.put("peers", new JSONArray(cm.peers));
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        prefs(c).edit().putString(KEY, arr.toString()).apply();
    }

    @Nullable public static synchronized Community get(@NonNull Context c, @Nullable String id) {
        if (id == null) return null;
        for (Community cm : list(c)) if (id.equals(cm.id)) return cm;
        return null;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    @Nullable public static synchronized Community bySlug(@NonNull Context c, @Nullable String slug) {
        if (slug == null) return null;
        for (Community cm : list(c)) if (slug.equalsIgnoreCase(cm.slug)) return cm;
        return null;
    }

    /** Role from the server-backed membership record; local spaces belong to this account. */
    @NonNull public static String roleOf(@Nullable Community cm, @Nullable String account) {
        if (cm == null || account == null || account.isEmpty()) return "";
        if (cm.slug == null || cm.slug.isEmpty()) return Permissions.OWNER;
        if (account.equalsIgnoreCase(cm.owner)) return Permissions.OWNER;
        for (String admin : cm.admins) if (account.equalsIgnoreCase(admin)) return Permissions.ADMIN;
        for (String moderator : cm.moderators) if (account.equalsIgnoreCase(moderator)) return Permissions.MODERATOR;
        for (String member : cm.members) if (account.equalsIgnoreCase(member)) return Permissions.MEMBER;
        return "";
    }

    /** Check membership using the same full account address as the server. */
    public static boolean isMember(@Nullable Context c, @Nullable Community cm) {
        if (c == null || cm == null) return false;
        String me;
        try {
            me = com.haligali.messenger.XmppManager.get(c).ownBareJid();
        } catch (Throwable ignored) {
            return false;
        }
        if (me == null || me.isEmpty()) return false;
        return !roleOf(cm, me).isEmpty();
    }

    /** Merge a server space into the local cache, preserving its local photo/id. */
    @Nullable public static synchronized Community mergeRemote(@Nullable Context c, @Nullable JSONObject remote) {
        if (c == null || remote == null) return null;
        String slug = remote.optString("slug", "").trim().toLowerCase(java.util.Locale.ROOT);
        if (slug.isEmpty()) return null;
        List<Community> items = list(c);
        Community target = null;
        for (Community cm : items) if (slug.equalsIgnoreCase(cm.slug)) { target = cm; break; }
        if (target == null) {
            target = new Community();
            target.id = "remote:" + slug;
            items.add(target);
        }
        target.slug = slug;
        target.name = remote.optString("name", target.name == null ? slug : target.name);
        target.visibility = remote.optString("visibility", "public");
        if (remote.has("joinMode")) target.joinMode = remote.optString("joinMode", "open");
        if (target.joinMode == null || target.joinMode.isEmpty()) target.joinMode = "open";
        if (remote.has("photoUpdatedAt")) target.photoUpdatedAt = remote.optLong("photoUpdatedAt", 0L);
        if (remote.has("listed")) target.listed = remote.optBoolean("listed", false);
        if (remote.has("archived")) target.archived = remote.optBoolean("archived", false);
        if (remote.has("pinnedPost")) target.pinnedPost = remote.optString("pinnedPost", "");
        if (remote.has("peerCategories")) {
            target.peerCategories.clear();
            JSONObject cats = remote.optJSONObject("peerCategories");
            if (cats != null) {
                java.util.Iterator<String> it = cats.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    String v = cats.optString(k, "");
                    if (!k.isEmpty() && !v.isEmpty()) target.peerCategories.put(k, v);
                }
            }
        }
        if (remote.has("banned")) {
            target.banned.clear();
            JSONArray remoteBanned = remote.optJSONArray("banned");
            if (remoteBanned != null) {
                for (int i = 0; i < remoteBanned.length(); i++) {
                    String user = remoteBanned.optString(i, "");
                    if (!user.isEmpty() && !target.banned.contains(user)) target.banned.add(user);
                }
            }
        }
        if (remote.has("events")) {
            target.events.clear();
            JSONArray remoteEvents = remote.optJSONArray("events");
            if (remoteEvents != null) {
                for (int i = 0; i < remoteEvents.length(); i++) {
                    JSONObject eo = remoteEvents.optJSONObject(i);
                    if (eo == null) continue;
                    SpaceEvent ev = new SpaceEvent();
                    ev.id = eo.optString("id", "");
                    ev.at = eo.optLong("at", 0L);
                    ev.actor = eo.optString("actor", "");
                    ev.type = eo.optString("type", "");
                    ev.target = eo.optString("target", "");
                    ev.detail = eo.optString("detail", "");
                    if (!ev.type.isEmpty()) target.events.add(ev);
                }
            }
        }
        target.owner = emptyToNull(remote.optString("owner", ""));
        target.moderators.clear();
        JSONArray remoteModerators = remote.optJSONArray("moderators");
        if (remoteModerators != null) {
            for (int i = 0; i < remoteModerators.length(); i++) {
                String moderator = remoteModerators.optString(i, "");
                if (!moderator.isEmpty() && !target.moderators.contains(moderator)) target.moderators.add(moderator);
            }
        }
        if (remote.has("description")) target.description = remote.optString("description", "");
        if (remote.has("joinRequests")) {
            target.joinRequests.clear();
            JSONArray remoteRequests = remote.optJSONArray("joinRequests");
            if (remoteRequests != null) {
                for (int i = 0; i < remoteRequests.length(); i++) {
                    String req = remoteRequests.optString(i, "");
                    if (!req.isEmpty() && !target.joinRequests.contains(req)) target.joinRequests.add(req);
                }
            }
        }
        if (remote.has("invites")) {
            target.invites.clear();
            JSONArray remoteInvites = remote.optJSONArray("invites");
            if (remoteInvites != null) {
                for (int i = 0; i < remoteInvites.length(); i++) {
                    JSONObject in = remoteInvites.optJSONObject(i);
                    if (in == null) continue;
                    SpaceInvite inv = new SpaceInvite();
                    inv.id = in.optString("id", "");
                    inv.createdAt = in.optLong("createdAt", 0L);
                    inv.expiresAt = in.optLong("expiresAt", 0L);
                    inv.maxUses = in.optInt("maxUses", 0);
                    inv.uses = in.optInt("uses", 0);
                    inv.active = in.optBoolean("active", true);
                    if (!inv.id.isEmpty()) target.invites.add(inv);
                }
            }
        }
        if (remote.has("admins")) {
            target.admins.clear();
            JSONArray remoteAdmins = remote.optJSONArray("admins");
            if (remoteAdmins != null) {
                for (int i = 0; i < remoteAdmins.length(); i++) {
                    String admin = remoteAdmins.optString(i, "");
                    if (!admin.isEmpty() && !target.admins.contains(admin)) target.admins.add(admin);
                }
            }
        }
        target.peers.clear();
        JSONArray remotePeers = remote.optJSONArray("peers");
        if (remotePeers != null) {
            for (int i = 0; i < remotePeers.length(); i++) {
                String peer = remotePeers.optString(i, "");
                if (!peer.isEmpty() && !target.peers.contains(peer)) target.peers.add(peer);
            }
        }
        target.members.clear();
        JSONArray remoteMembers = remote.optJSONArray("members");
        if (remoteMembers != null) {
            for (int i = 0; i < remoteMembers.length(); i++) {
                String member = remoteMembers.optString(i, "");
                if (!member.isEmpty()) target.members.add(member);
            }
        }
        save(c, items);
        return target;
    }

    public static synchronized void reconcileRemote(@Nullable Context c, @Nullable java.util.Set<String> remoteSlugs) {
        if (c == null || remoteSlugs == null) return;
        List<Community> keep = new ArrayList<>();
        for (Community cm : list(c)) {
            boolean shared = cm.slug != null && !cm.slug.isEmpty()
                    && cm.visibility != null && !"local".equals(cm.visibility);
            if (!shared || remoteSlugs.contains(cm.slug)) keep.add(cm);
        }
        save(c, keep);
    }

    /** Apply server-side visibility filtering without losing owner-only entries. */
    public static synchronized void applyPublishedPeers(@Nullable Context c, @Nullable String id,
                                                        @Nullable List<String> acceptedPeers) {
        if (c == null || id == null || acceptedPeers == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) {
            List<String> requested = new ArrayList<>(cm.peers);
            cm.peers.clear();
            for (String peer : acceptedPeers) if (peer != null && !cm.peers.contains(peer)) cm.peers.add(peer);
            for (String peer : requested) {
                if (!cm.peers.contains(peer) && !cm.localPeers.contains(peer)) cm.localPeers.add(peer);
            }
        }
        save(c, items);
    }

    public static synchronized void setSharing(@Nullable Context c, @Nullable String id, @NonNull String slug,
                                               @Nullable String visibility, @NonNull String owner,
                                               @Nullable String inviteToken, @Nullable List<String> members,
                                               @Nullable List<String> admins, @Nullable String description) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            cm.slug = emptyToNull(slug);
            cm.visibility = visibility == null ? "local" : visibility;
            cm.owner = emptyToNull(owner);
            if (inviteToken != null) cm.inviteToken = emptyToNull(inviteToken);
            if (members != null) {
                cm.members.clear();
                for (String member : members) if (member != null && !member.isEmpty()) cm.members.add(member);
            }
            if (admins != null) {
                cm.admins.clear();
                for (String admin : admins) if (admin != null && !admin.isEmpty()) cm.admins.add(admin);
            }
            if (description != null) cm.description = description;
        }
        save(c, items);
    }

    public static synchronized void setDescription(@Nullable Context c, @Nullable String id, @Nullable String description) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.description = description == null ? "" : description;
        save(c, items);
    }

    public static synchronized void setListed(@Nullable Context c, @Nullable String id, boolean listed) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.listed = listed;
        save(c, items);
    }

    public static synchronized void setArchived(@Nullable Context c, @Nullable String id, boolean archived) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.archived = archived;
        save(c, items);
    }

    public static synchronized void setPinnedPost(@Nullable Context c, @Nullable String id, @Nullable String text) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.pinnedPost = text == null ? "" : text;
        save(c, items);
    }

    public static synchronized void setPeerCategory(@Nullable Context c, @Nullable String id, @Nullable String peer, @Nullable String category) {
        if (c == null || id == null || peer == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) {
            if (category == null || category.trim().isEmpty()) cm.peerCategories.remove(peer);
            else cm.peerCategories.put(peer, category.trim());
        }
        save(c, items);
    }

    public static synchronized void setJoinMode(@Nullable Context c, @Nullable String id, @NonNull String joinMode) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        String mode = "approval".equals(joinMode) ? "approval" : "open";
        for (Community cm : items) if (id.equals(cm.id)) cm.joinMode = mode;
        save(c, items);
    }

    @Nullable public static synchronized Community create(@Nullable Context c, @Nullable String name) {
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

    public static synchronized void delete(@Nullable Context c, @Nullable String id) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        List<Community> keep = new ArrayList<>();
        for (Community cm : items) if (!id.equals(cm.id)) keep.add(cm);
        save(c, keep);
    }

    private static boolean locallyPrivatePeer(Context c, String peer) {
        if (peer == null) return true;
        String p = peer.toLowerCase(java.util.Locale.ROOT);
        if (!p.contains("@conference.")) return true;
        return c != null && !ChannelSettings.published(c, p);
    }

    public static synchronized void addPeer(@Nullable Context c, @Nullable String id, @Nullable String peer) {
        if (c == null || id == null || peer == null || peer.isEmpty()) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            List<String> target = "public".equals(cm.visibility) && locallyPrivatePeer(c, peer)
                    ? cm.localPeers : cm.peers;
            if (!target.contains(peer)) target.add(peer);
            if (!cm.order.contains(peer)) cm.order.add(peer);
        }
        save(c, items);
    }

    public static synchronized void removePeer(@Nullable Context c, @Nullable String id, @Nullable String peer) {
        if (c == null || id == null || peer == null) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            cm.peers.remove(peer);
            cm.localPeers.remove(peer);
            cm.order.remove(peer);
        }
        save(c, items);
    }

    public static synchronized void restoreLocalContent(@Nullable Context c, @Nullable String id, @Nullable String visibility,
                                                         @Nullable List<String> peers, @Nullable List<String> localPeers) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) {
            cm.visibility = visibility == null ? "local" : visibility;
            cm.peers.clear();
            if (peers != null) cm.peers.addAll(peers);
            cm.localPeers.clear();
            if (localPeers != null) cm.localPeers.addAll(localPeers);
        }
        save(c, items);
    }

    /** Partition entries before sharing: open spaces publish only public rooms. */
    @Nullable public static synchronized Community prepareForShare(@Nullable Context c, @Nullable String id, @NonNull String visibility) {
        if (c == null || id == null) return null;
        List<Community> items = list(c);
        Community found = null;
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            found = cm;
            if ("public".equals(visibility)) {
                for (String peer : new ArrayList<>(cm.peers)) {
                    if (locallyPrivatePeer(c, peer)) {
                        cm.peers.remove(peer);
                        if (!cm.localPeers.contains(peer)) cm.localPeers.add(peer);
                    }
                }
            } else if ("private".equals(visibility)) {
                for (String peer : new ArrayList<>(cm.localPeers)) {
                    if (!cm.peers.contains(peer)) cm.peers.add(peer);
                }
                cm.localPeers.clear();
            }
            cm.visibility = visibility;
        }
        save(c, items);
        return found;
    }

    public static synchronized void setPhotoSyncedAt(@Nullable Context c, @Nullable String id, long version) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.photoSyncedAt = version;
        save(c, items);
    }

    /** Peers in explicit local order, then any remaining peers. */
    @NonNull public static synchronized List<String> orderedPeers(@Nullable Community cm) {
        List<String> out = new ArrayList<>();
        if (cm == null) return out;
        List<String> all = new ArrayList<>(cm.peers);
        for (String peer : cm.localPeers) if (!all.contains(peer)) all.add(peer);
        for (String peer : cm.order) {
            if (all.contains(peer) && !out.contains(peer)) out.add(peer);
        }
        for (String peer : all) if (!out.contains(peer)) out.add(peer);
        return out;
    }

    public static synchronized void setOrder(@Nullable Context c, @Nullable String id, @Nullable List<String> order) {
        if (c == null || id == null || order == null) return;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            cm.order.clear();
            for (String peer : order) {
                if (peer != null && !peer.isEmpty() && !cm.order.contains(peer)) cm.order.add(peer);
            }
        }
        save(c, items);
    }

    /** Move a peer one position up (negative delta) or down (positive). */
    public static synchronized boolean movePeer(@Nullable Context c, @Nullable String id, @Nullable String peer, int delta) {
        if (c == null || id == null || peer == null || delta == 0) return false;
        List<Community> items = list(c);
        for (Community cm : items) {
            if (!id.equals(cm.id)) continue;
            List<String> ordered = orderedPeers(cm);
            int index = ordered.indexOf(peer);
            int next = index + delta;
            if (index < 0 || next < 0 || next >= ordered.size()) return false;
            java.util.Collections.swap(ordered, index, next);
            cm.order.clear();
            cm.order.addAll(ordered);
            save(c, items);
            return true;
        }
        return false;
    }

    public static synchronized void setPhoto(@Nullable Context c, @Nullable String id, @NonNull String path) {
        if (c == null || id == null) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.photo = path;
        save(c, items);
    }

    public static synchronized void rename(@Nullable Context c, @Nullable String id, @Nullable String name) {
        if (c == null || id == null || name == null || name.trim().isEmpty()) return;
        List<Community> items = list(c);
        for (Community cm : items) if (id.equals(cm.id)) cm.name = name.trim();
        save(c, items);
    }
}
