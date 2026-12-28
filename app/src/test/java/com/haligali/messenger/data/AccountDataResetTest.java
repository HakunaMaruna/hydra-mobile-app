package com.haligali.messenger.data;

import com.haligali.messenger.model.Msg;

import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Account switch must not leak the previous user's in-memory chats or wipe device prefs. */
public class AccountDataResetTest {

    @After public void cleanup() {
        ChatStore.reset();
    }

    @Test public void deviceWidePrefsAreKeptAndAccountPrefsAreNot() {
        assertTrue(AccountDataReset.keepPref("haligali_theme"));
        assertTrue(AccountDataReset.keepPref("haligali_font"));
        assertTrue(AccountDataReset.keepPref("hg_updates"));
        assertTrue(AccountDataReset.keepPref("hg_metrics"));
        assertFalse(AccountDataReset.keepPref("chat_store"));
        assertFalse(AccountDataReset.keepPref("hg_profile"));
        assertFalse(AccountDataReset.keepPref("haligali_prefs"));
        assertFalse(AccountDataReset.keepPref("miniapp_widgets"));
    }

    @Test public void chatStoreResetDropsThreadsAndMessages() {
        ChatStore.reset();
        Msg old = new Msg("previous@localhost", false, "old account message", false);
        assertTrue(ChatStore.addMessage(old));
        assertTrue(ChatStore.hasConversation("previous@localhost"));
        assertFalse(ChatStore.messagesFor("previous@localhost").isEmpty());

        ChatStore.reset();

        assertFalse(ChatStore.hasConversation("previous@localhost"));
        assertTrue(ChatStore.messagesFor("previous@localhost").isEmpty());
        assertTrue(ChatStore.conversations().isEmpty());
    }

    @Test public void resetAdvancesGenerationForStaleSyncGuards() {
        ChatStore.reset();
        long before = ChatStore.currentGeneration();
        ChatStore.reset();
        assertTrue(ChatStore.currentGeneration() > before);
    }
}
