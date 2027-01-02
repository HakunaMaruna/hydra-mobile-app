package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

public class ChatFolderTest {

    private ChatFolder sample() {
        return new ChatFolder("work", "Работа", "💼", "#3b82f6",
                Arrays.asList("direct", "group"), false, false,
                Collections.singletonList("Bob@Localhost"), null);
    }

    @Test public void jsonRoundtripKeepsAllFields() {
        ChatFolder f = sample().withRules(Arrays.asList("direct", "channel"), true, true,
                Arrays.asList("a@localhost", "A@localhost", "b@localhost"), Collections.singletonList("c@localhost"));
        ChatFolder back = ChatFolder.fromJson(f.toJson());
        assertNotNull(back);
        assertEquals("work", back.id);
        assertEquals("Работа", back.name);
        assertEquals("💼", back.icon);
        assertEquals("#3B82F6", back.color);
        assertEquals(Arrays.asList("direct", "channel"), back.includeTypes);
        assertTrue(back.unreadOnly);
        assertTrue(back.includeArchived);
        assertEquals(Arrays.asList("a@localhost", "b@localhost"), back.includeChats);
        assertEquals(Collections.singletonList("c@localhost"), back.excludeChats);
    }

    @Test public void fromJsonRejectsInvalid() {
        assertNull(ChatFolder.fromJson(null));
        assertNull(ChatFolder.fromJson(new JSONObject()));
        JSONObject badId = new JSONObject();
        try { badId.put("id", "bad id!"); badId.put("name", "X"); } catch (Throwable ignored) {}
        assertNull(ChatFolder.fromJson(badId));
        JSONObject badName = new JSONObject();
        try { badName.put("id", "ok"); badName.put("name", "   "); } catch (Throwable ignored) {}
        assertNull(ChatFolder.fromJson(badName));
        JSONObject clean = new JSONObject();
        try {
            clean.put("id", "OK_1");
            clean.put("name", " Тест ");
            clean.put("color", "red");
            clean.put("includeTypes", new org.json.JSONArray().put("direct").put("nope").put("direct"));
        } catch (Throwable ignored) {}
        ChatFolder f = ChatFolder.fromJson(clean);
        assertNotNull(f);
        assertEquals("ok_1", f.id);
        assertEquals("Тест", f.name);
        assertEquals(ChatFolder.DEFAULT_COLOR, f.color);
        assertEquals(Collections.singletonList("direct"), f.includeTypes);
    }

    @Test public void cleanNameValidation() {
        assertEquals("Работа", ChatFolder.cleanName("  Работа  "));
        assertNull(ChatFolder.cleanName(""));
        assertNull(ChatFolder.cleanName(null));
        assertNull(ChatFolder.cleanName("x".repeat(33)));
        assertNull(ChatFolder.cleanName("a\nb"));
    }

    @Test public void rulesMatchTypesAndUnread() {
        ChatFolder groups = new ChatFolder("g", "Группы", "", "#20A56A",
                Collections.singletonList("group"), false, false, null, null);
        assertTrue(groups.matches("room@conference.localhost", "group", false, false));
        assertFalse(groups.matches("bob@localhost", "direct", false, false));
        assertFalse(groups.matches("room@conference.localhost", "group", false, true));

        ChatFolder unread = new ChatFolder("u", "Непрочитанные", "", "#20A56A",
                null, true, false, null, null);
        assertTrue(unread.matches("bob@localhost", "direct", true, false));
        assertFalse(unread.matches("bob@localhost", "direct", false, false));

        ChatFolder withArchive = groups.withRules(Collections.singletonList("group"), false, true, null, null);
        assertTrue(withArchive.matches("room@conference.localhost", "group", false, true));
    }

    @Test public void explicitIncludeExcludeWin() {
        ChatFolder f = sample();
        // Explicit include passes even if its type is not selected.
        assertTrue(f.matches("bob@localhost", "channel", false, false));
        ChatFolder excluded = f.withRules(f.includeTypes, false, false, f.includeChats,
                Collections.singletonList("bob@localhost"));
        assertFalse(excluded.matches("bob@localhost", "direct", false, false));
    }

    @Test public void manualOnlyFolderShowsOnlyIncludedChats() {
        ChatFolder manual = new ChatFolder("m", "Избранные", "", "#20A56A",
                null, false, false, Collections.singletonList("bob@localhost"), null);
        assertFalse(manual.hasAutoRules());
        assertTrue(manual.matches("bob@localhost", "direct", false, false));
        assertFalse(manual.matches("carol@localhost", "direct", false, false));
        assertFalse(manual.matches("bob@localhost", "direct", false, true));
    }

    @Test public void withChatIncludedMovesPeerBetweenLists() {
        ChatFolder f = sample().withRules(f().includeTypes, false, false, f().includeChats,
                Collections.singletonList("carol@localhost"));
        ChatFolder inc = f.withChatIncluded("Carol@Localhost", true);
        assertTrue(inc.includesExplicitly("carol@localhost"));
        assertFalse(inc.excludeChats.contains("carol@localhost"));
        ChatFolder dec = inc.withChatIncluded("carol@localhost", false);
        assertFalse(dec.includesExplicitly("carol@localhost"));
    }

    private ChatFolder f() { return sample(); }
}
