package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Telegram-style chat folder: a named pill above the chat list with its own
 * include/exclude rules. Immutable snapshot: mutators return new instances so
 * the UI can freely cache/replace folder lists without aliasing bugs.
 *
 * Rule semantics (mirrors Telegram's folder logic):
 *  - explicit {@code excludeChats} always wins;
 *  - explicit {@code includeChats} always passes (unless excluded);
 *  - otherwise rules apply when at least one auto-rule is set
 *    ({@code includeTypes} non-empty or {@code unreadOnly}); a folder with no
 *    auto-rules shows only its explicitly included chats;
 *  - archived chats are hidden unless {@code includeArchived} is set.
 */
public final class ChatFolder {
    public static final int MAX_FOLDERS = 20;
    public static final int MAX_NAME_LEN = 32;
    public static final int MAX_CHATS_PER_LIST = 100;
    public static final int MAX_PEER_LEN = 200;
    public static final String DEFAULT_COLOR = "#20A56A";
    public static final String[] TYPE_KEYS = {"direct", "group", "channel", "bot"};

    public final String id;
    public final String name;
    public final String icon;
    public final String color;
    public final List<String> includeTypes;
    public final boolean unreadOnly;
    public final boolean includeArchived;
    public final List<String> includeChats;
    public final List<String> excludeChats;

    public ChatFolder(@NonNull String id, @NonNull String name, @Nullable String icon, @Nullable String color,
                      @Nullable List<String> includeTypes, boolean unreadOnly, boolean includeArchived,
                      @Nullable List<String> includeChats, @Nullable List<String> excludeChats) {
        this.id = id;
        this.name = name;
        this.icon = icon == null ? "" : icon;
        this.color = normalizeColor(color);
        this.includeTypes = immutableCopy(includeTypes);
        this.unreadOnly = unreadOnly;
        this.includeArchived = includeArchived;
        this.includeChats = normalizePeers(includeChats);
        this.excludeChats = normalizePeers(excludeChats);
    }

    public static ChatFolder create(@NonNull String id, @NonNull String name) {
        return new ChatFolder(id, name, "", DEFAULT_COLOR, null, false, false, null, null);
    }

    /** Returns a copy with the presentation fields replaced. */
    public ChatFolder withPresentation(@Nullable String newName, @Nullable String newIcon, @Nullable String newColor) {
        return new ChatFolder(id, newName == null ? name : newName, newIcon == null ? icon : newIcon,
                newColor == null ? color : newColor, includeTypes, unreadOnly, includeArchived,
                includeChats, excludeChats);
    }

    /** Returns a copy with the rule fields replaced. */
    public ChatFolder withRules(@Nullable List<String> types, boolean unread, boolean archived,
                                @Nullable List<String> includes, @Nullable List<String> excludes) {
        return new ChatFolder(id, name, icon, color, types == null ? includeTypes : types, unread, archived,
                includes == null ? includeChats : includes, excludes == null ? excludeChats : excludes);
    }

    /** Copy with one chat explicitly included or removed from the include list. */
    public ChatFolder withChatIncluded(@NonNull String peer, boolean included) {
        String p = normPeer(peer);
        if (p.isEmpty()) return this;
        List<String> inc = new ArrayList<>(includeChats);
        List<String> exc = new ArrayList<>(excludeChats);
        if (included) {
            if (!inc.contains(p)) inc.add(p);
            exc.remove(p);
        } else {
            inc.remove(p);
        }
        return withRules(includeTypes, unreadOnly, includeArchived, inc, exc);
    }

    /** True when the folder has at least one automatic rule (not counting manual chats). */
    public boolean hasAutoRules() {
        return !includeTypes.isEmpty() || unreadOnly;
    }

    /** True when {@code peer} is explicitly attached to this folder. */
    public boolean includesExplicitly(@Nullable String peer) {
        return includeChats.contains(normPeer(peer));
    }

    /**
     * Does the folder show a chat with the given facts?
     *
     * @param peer    chat bare JID
     * @param typeKey one of {@link #TYPE_KEYS} (see {@link #typeKeyOf(Conversation)})
     * @param unread  chat has unread messages
     * @param archived chat is in the archive
     */
    public boolean matches(@Nullable String peer, @Nullable String typeKey, boolean unread, boolean archived) {
        String p = normPeer(peer);
        if (!p.isEmpty() && excludeChats.contains(p)) return false;
        if (archived && !includeArchived) return false;
        if (!p.isEmpty() && includeChats.contains(p)) return true;
        if (!hasAutoRules()) return false;
        if (!includeTypes.isEmpty() && (typeKey == null || !includeTypes.contains(typeKey))) return false;
        if (unreadOnly && !unread) return false;
        return true;
    }

    /** Type bucket used by folder rules for a conversation. */
    @NonNull
    public static String typeKeyOf(@Nullable Conversation c) {
        if (c == null) return "direct";
        if (c.type == ChatType.GROUP) return "group";
        if (c.type == ChatType.CHANNEL) return "channel";
        if (c.type == ChatType.DIRECT && c.peer != null && Usernames.isBot(c.peer)) return "bot";
        return "direct";
    }

    @NonNull
    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("name", name);
            o.put("icon", icon);
            o.put("color", color);
            o.put("includeTypes", new JSONArray(includeTypes));
            o.put("unreadOnly", unreadOnly);
            o.put("includeArchived", includeArchived);
            o.put("includeChats", new JSONArray(includeChats));
            o.put("excludeChats", new JSONArray(excludeChats));
        } catch (org.json.JSONException e) { /* put() only fails on invalid keys, ours are constants */ }
        return o;
    }

    @Nullable
    public static ChatFolder fromJson(@Nullable JSONObject o) {
        if (o == null) return null;
        String id = safeId(o.optString("id", ""));
        String name = cleanName(o.optString("name", ""));
        if (id.isEmpty() || name == null || name.isEmpty()) return null;
        String icon = o.optString("icon", "");
        if (icon.length() > 16) icon = "";
        String color = normalizeColor(o.optString("color", DEFAULT_COLOR));
        List<String> types = new ArrayList<>();
        JSONArray ta = o.optJSONArray("includeTypes");
        if (ta != null) {
            for (int i = 0; i < ta.length(); i++) {
                String t = ta.optString(i, "").toLowerCase(Locale.ROOT);
                if (isKnownType(t) && !types.contains(t)) types.add(t);
            }
        }
        List<String> inc = readPeers(o.optJSONArray("includeChats"));
        List<String> exc = readPeers(o.optJSONArray("excludeChats"));
        return new ChatFolder(id, name, icon, color, types, o.optBoolean("unreadOnly", false),
                o.optBoolean("includeArchived", false), inc, exc);
    }

    @Nullable
    public static String cleanName(@Nullable String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > MAX_NAME_LEN) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c == 127) return null;
        }
        return s;
    }

    @NonNull
    public static String normalizeColor(@Nullable String raw) {
        if (raw == null) return DEFAULT_COLOR;
        String s = raw.trim();
        if (s.matches("^#[0-9A-Fa-f]{6}$")) return s.toUpperCase(Locale.ROOT);
        return DEFAULT_COLOR;
    }

    @NonNull
    public static String newId() {
        // NanoTime suffix keeps ids unique even for back-to-back creations in the same ms.
        return "f" + Long.toString(System.currentTimeMillis(), 36)
                + Integer.toString((int) (System.nanoTime() & 0xffff), 36);
    }

    /** True when the peer matches the server-side peer format (must contain '@'). */
    public static boolean isValidPeer(@Nullable String peer) {
        String p = normPeer(peer);
        return !p.isEmpty() && p.length() <= MAX_PEER_LEN
                && p.matches("^[^\\s/<>\"'&]+@[^\\s/<>\"'&]+$");
    }

    @NonNull
    public static String normPeer(@Nullable String peer) {
        if (peer == null) return "";
        String p = peer.trim().toLowerCase(Locale.ROOT);
        int slash = p.indexOf('/');
        if (slash >= 0) p = p.substring(0, slash);
        return p;
    }

    private static boolean isKnownType(String t) {
        for (String k : TYPE_KEYS) if (k.equals(t)) return true;
        return false;
    }

    private static String safeId(String raw) {
        String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return s.matches("^[a-z0-9_-]{1,32}$") ? s : "";
    }

    private static List<String> readPeers(@Nullable JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < arr.length() && out.size() < MAX_CHATS_PER_LIST; i++) {
            String p = normPeer(arr.optString(i, ""));
            if (isValidPeer(p) && seen.add(p)) out.add(p);
        }
        return java.util.Collections.unmodifiableList(out);
    }

    private static List<String> normalizePeers(@Nullable List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return java.util.Collections.emptyList();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String s : raw) {
            String p = normPeer(s);
            // Invalid peers are dropped here so the server never rejects the whole
            // snapshot because of one malformed chat id.
            if (isValidPeer(p) && seen.add(p) && out.size() < MAX_CHATS_PER_LIST) out.add(p);
        }
        return java.util.Collections.unmodifiableList(out);
    }

    private static List<String> immutableCopy(@Nullable List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return java.util.Collections.emptyList();
        for (String t : raw) {
            String s = t == null ? "" : t.toLowerCase(Locale.ROOT);
            if (isKnownType(s) && !out.contains(s)) out.add(s);
        }
        return java.util.Collections.unmodifiableList(out);
    }
}
