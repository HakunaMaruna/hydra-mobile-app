package com.haligali.messenger.data;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import android.content.Context;

import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Conversation;
import com.haligali.messenger.model.Msg;
import com.haligali.messenger.util.DeletedChatsStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Builds and caches the chat-list conversation rows extracted from
 * {@link com.haligali.messenger.data.ChatStore#conversations()} as part of
 * remediation {@code 2.1.4.a}.
 * <p>
 * Keeps the sorting/tie-break and deleted/banned/hidden filtering in one place
 * so the chat list is built deterministically. ChatStore still owns the raw
 * {@code threads}/{@code titles}/{@code types} maps; this class only transforms
 * them into {@link Conversation} rows.
 */
public final class ConversationCache {
    private ConversationCache() {}

    /**
     * Build the sorted list of visible conversations from the raw thread maps.
     * @param appCtx application context (for deleted-chat lookups)
     * @param threads peer -> message list (last message wins)
     * @param titles peer -> display title
     * @param types peer -> chat type (may be null, defaults to DIRECT/SHOP)
     * @param ownLocal our bare-JID localpart (self-chat guard, passed in)
     */
    @Nullable public static List<Conversation> build(@Nullable Context appCtx,
                                           @Nullable Map<String, List<Msg>> threads,
                                           @Nullable Map<String, String> titles,
                                           @Nullable Map<String, ChatType> types,
                                           @NonNull String ownLocal) {
        if (appCtx == null || threads == null) return Collections.emptyList();
        List<Conversation> out = new ArrayList<>();
        for (Map.Entry<String, List<Msg>> e : threads.entrySet()) {
            String peer = e.getKey();
            if (peer == null) continue;
            if (DeletedChatsStore.isDeleted(appCtx, peer)) continue;
            if (isDeleted(peer) || isBanned(peer)) continue;
            // Discussion rooms are comment storage for a channel, not standalone chats.
            if (isHiddenConversationPeer(peer)) continue;
            List<Msg> list = e.getValue();
            Msg last = list.isEmpty() ? null : list.get(list.size() - 1);
            String title = titles == null ? peer : (titles.getOrDefault(peer, peer));
            boolean isShop = peer.toLowerCase().startsWith("shop") || peer.contains("shop");
            ChatType type = types == null ? null : types.get(peer);
            if (type == null) type = isShop ? ChatType.SHOP : ChatType.DIRECT;
            boolean shopFlag = type == ChatType.SHOP || isShop;
            out.add(new Conversation(peer, title,
                    last != null ? last.text : "",
                    last != null ? last.timestamp : 0,
                    last != null && last.encrypted,
                    shopFlag, type));
        }
        Collections.sort(out, new Comparator<Conversation>() {
            @Override public int compare(Conversation a, Conversation b) {
                int byTime = Long.compare(b.lastTimestamp, a.lastTimestamp);
                if (byTime != 0) return byTime;
                // Deterministic tie-break: equal timestamps used to swap rows
                // between calls, which rebuilt the chat list over and over.
                String ap = a.peer == null ? "" : a.peer;
                String bp = b.peer == null ? "" : b.peer;
                return ap.compareTo(bp);
            }
        });
        return out;
    }

    // Package-private so ChatStore (same package) can delegate its filtering.
    static boolean isDeleted(String peer) {
        return com.haligali.messenger.data.RoomStatusStore.isDeleted(peer);
    }

    static boolean isBanned(String peer) {
        return com.haligali.messenger.data.RoomStatusStore.isBanned(peer);
    }

    static boolean isHiddenConversationPeer(String peer) {
        return com.haligali.messenger.data.ChatStore.isHiddenConversationPeer(peer);
    }
}
