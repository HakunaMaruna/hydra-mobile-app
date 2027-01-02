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
import java.util.List;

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

    @Test public void invalidPeersAreFilteredAndListsAreUnmodifiable() {
        ChatFolder f = new ChatFolder("p", "Чаты", "", "#20A56A", null, false, false,
                Arrays.asList("bob@localhost", "bad peer", "no-at", "a@b@localhost", "bob@localhost",
                        "x\ny@localhost", "s" + "a".repeat(250) + "@localhost"),
                Collections.singletonList("carol@localhost"));
        assertEquals(Arrays.asList("bob@localhost", "a@b@localhost"), f.includeChats);
        assertEquals(Collections.singletonList("carol@localhost"), f.excludeChats);
        try {
            f.includeChats.add("z@localhost");
            org.junit.Assert.fail("includeChats must be unmodifiable");
        } catch (UnsupportedOperationException expected) { /* ok */ }
        try {
            f.includeTypes.add("group");
            org.junit.Assert.fail("includeTypes must be unmodifiable");
        } catch (UnsupportedOperationException expected) { /* ok */ }
    }

    @Test public void peerFormatValidation() {
        assertTrue(ChatFolder.isValidPeer("bob@localhost"));
        assertTrue(ChatFolder.isValidPeer("room@conference.localhost"));
        assertTrue(ChatFolder.isValidPeer("user\\40mail.ru@localhost"));
        assertFalse(ChatFolder.isValidPeer(""));
        assertFalse(ChatFolder.isValidPeer("bob"));
        assertFalse(ChatFolder.isValidPeer("a b@localhost"));
        // Resource suffix is stripped to the bare JID before validation.
        assertTrue(ChatFolder.isValidPeer("bob@localhost/resource"));
        assertFalse(ChatFolder.isValidPeer("bob@local host/resource"));
        assertFalse(ChatFolder.isValidPeer("x@y\nz"));
        assertFalse(ChatFolder.isValidPeer("a".repeat(210) + "@localhost"));
    }

    @Test public void chatListLimitIsEnforced() {
        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i < ChatFolder.MAX_CHATS_PER_LIST + 20; i++) many.add("u" + i + "@localhost");
        ChatFolder f = new ChatFolder("l", "Лимит", "", "#20A56A", null, false, false, many, null);
        assertEquals(ChatFolder.MAX_CHATS_PER_LIST, f.includeChats.size());
    }

    @Test public void newIdsAreUnique() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (int i = 0; i < 200; i++) {
            String id = ChatFolder.newId();
            assertTrue(id.matches("^[a-z0-9_-]{1,32}$"));
            assertTrue("duplicate id " + id, ids.add(id));
        }
    }

    @Test public void parseDropsInvalidAndDuplicateIdsAndCapsLimit() {
        StringBuilder sb = new StringBuilder("[");
        sb.append("{\"id\":\"a\",\"name\":\"A\"},");
        sb.append("{\"id\":\"a\",\"name\":\"A2\"},");
        sb.append("{\"id\":\"bad id\",\"name\":\"B\"},");
        for (int i = 0; i < 30; i++) sb.append("{\"id\":\"f").append(i).append("\",\"name\":\"F").append(i).append("\"},");
        sb.setLength(sb.length() - 1);
        sb.append("]");
        java.util.List<ChatFolder> list = FoldersStore.parse(sb.toString());
        assertEquals(ChatFolder.MAX_FOLDERS, list.size());
        assertEquals("a", list.get(0).id);
        assertEquals("A", list.get(0).name);
        assertEquals(ChatFolder.MAX_FOLDERS, new java.util.HashSet<>(java.util.Arrays.asList(
                list.stream().map(x -> x.id).toArray())).size());
        assertTrue(FoldersStore.parse("broken").isEmpty());
        assertTrue(FoldersStore.parse(null).isEmpty());
    }

    @Test public void vectorIconRoundtripsWithinServerLengthLimit() {
        ChatFolder f = new ChatFolder("v", "Вектор", "vec:channel", "#20A56A",
                Collections.singletonList("channel"), false, false, null, null);
        org.junit.Assert.assertTrue(f.icon.length() <= 16);
        ChatFolder back = ChatFolder.fromJson(f.toJson());
        assertNotNull(back);
        assertEquals("vec:channel", back.icon);
        assertEquals(Collections.singletonList("channel"), back.includeTypes);
    }
}
