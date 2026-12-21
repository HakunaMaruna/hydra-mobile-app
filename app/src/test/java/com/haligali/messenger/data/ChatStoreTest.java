package com.haligali.messenger.data;

import com.haligali.messenger.model.ChatType;
import com.haligali.messenger.model.Msg;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM checks for the conversation store logic that does not need Room or
 * a Context: deleted-message tombstones, chat-list filtering, and room type.
 */
public class ChatStoreTest {

    private static Msg msg(String peer, boolean outgoing, String text) {
        Msg m = new Msg(peer, outgoing, text, false);
        return m;
    }

    @Test public void deletedKeyIsStableAndContentAware() {
        Msg a = msg("bob@localhost", false, "hi");
        Msg b = msg("bob@localhost", false, "hi");
        assertEquals(ChatStore.deletedContentKey(a), ChatStore.deletedContentKey(b));
        b.text = "other";
        assertNotEquals(ChatStore.deletedContentKey(a), ChatStore.deletedContentKey(b));
        a.mediaUrl = "https://x/y.jpg";
        assertNotEquals(ChatStore.deletedContentKey(a), ChatStore.deletedContentKey(b));
    }

    @Test public void tombstoneMatchesByIdWhenIdPresent() {
        Msg m = msg("bob@localhost", false, "hi");
        m.id = "m-1";
        Set<String> ids = new HashSet<>(Arrays.asList("m-1"));
        Set<String> sigs = new HashSet<>();
        assertTrue(ChatStore.tombstoneMatches(ids, sigs, m));
        assertFalse(ChatStore.tombstoneMatches(new HashSet<>(), sigs, m));
    }

    @Test public void tombstoneFallsBackToSignatureWithoutId() {
        Msg m = msg("bob@localhost", false, "hi");
        m.id = "";
        Set<String> sigs = new HashSet<>(Arrays.asList(ChatStore.deletedContentKey(m)));
        assertTrue(ChatStore.tombstoneMatches(new HashSet<>(), sigs, m));
        assertFalse(ChatStore.tombstoneMatches(new HashSet<>(), new HashSet<>(), m));
    }

    @Test public void nullInputsAreSafe() {
        assertFalse(ChatStore.tombstoneMatches(null, null, null));
        assertFalse(ChatStore.isHiddenConversationPeer(null));
        assertNull(ChatStore.titleFor(null));
    }

    @Test public void discussionRoomsAreHiddenFromChatList() {
        assertTrue(ChatStore.isHiddenConversationPeer("news_comments@conference.localhost"));
        // The channel itself is a real chat row.
        assertFalse(ChatStore.isHiddenConversationPeer("news@conference.localhost"));
        assertFalse(ChatStore.isHiddenConversationPeer("bob@localhost"));
    }

    @Test public void storeFlowsExposeVersionForReactiveUi() {
        long before = ChatStoreFlows.getVersion().getValue();
        ChatStore.setType("flowroom@conference.localhost", ChatType.GROUP);
        assertTrue(ChatStoreFlows.getVersion().getValue() > before);
    }

    @Test public void roomTypeDefaultsToDirectAndCanBeSet() {
        assertEquals(ChatType.DIRECT, ChatStore.typeOf("room@conference.localhost"));
        ChatStore.setType("room@conference.localhost", ChatType.CHANNEL);
        assertEquals(ChatType.CHANNEL, ChatStore.typeOf("room@conference.localhost"));
        assertTrue(ChatStore.isChannel("room@conference.localhost"));
        ChatStore.setType("group@conference.localhost", ChatType.GROUP);
        assertFalse(ChatStore.isChannel("group@conference.localhost"));
    }
}
