package com.haligali.messenger;

import org.junit.Test;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Pure-JVM checks for RoomCatalogManager panel payload parsing (3.1.5). */
public class RoomCatalogManagerTest {

    @Test public void parsesRoomsLowercasesJidsAndTracksModeration() {
        String json = "{\"rooms\":["
                + "{\"jid\":\"News@Conference.Localhost\",\"subscribers\":42,\"moderated\":true},"
                + "{\"jid\":\"chat@conference.localhost\",\"subscribers\":7},"
                + "{\"jid\":\"\"},"
                + "null"
                + "]}";
        Map<String, Integer> subs = new HashMap<>();
        Set<String> mod = new HashSet<>();
        assertTrue(RoomCatalogManager.parseRooms(json, subs, mod));
        assertEquals(Integer.valueOf(42), subs.get("news@conference.localhost"));
        assertEquals(Integer.valueOf(7), subs.get("chat@conference.localhost"));
        assertFalse(subs.containsKey(""));
        assertEquals(2, subs.size());
        assertTrue(mod.contains("news@conference.localhost"));
        assertFalse(mod.contains("chat@conference.localhost"));
        assertEquals(1, mod.size());
    }

    @Test public void missingOrMalformedRoomsPayloadIsRejected() {
        Map<String, Integer> subs = new HashMap<>();
        Set<String> mod = new HashSet<>();
        assertFalse(RoomCatalogManager.parseRooms(null, subs, mod));
        assertFalse(RoomCatalogManager.parseRooms("  ", subs, mod));
        assertFalse(RoomCatalogManager.parseRooms("{}", subs, mod));
        assertFalse(RoomCatalogManager.parseRooms("{\"rooms\":\"no\"}", subs, mod));
        assertFalse(RoomCatalogManager.parseRooms("not-json", subs, mod));
        assertTrue(subs.isEmpty());
        assertTrue(mod.isEmpty());
    }

    @Test public void emptyRoomsArrayIsValidAndLeavesCacheEmpty() {
        Map<String, Integer> subs = new HashMap<>();
        Set<String> mod = new HashSet<>();
        assertTrue(RoomCatalogManager.parseRooms("{\"rooms\":[]}", subs, mod));
        assertTrue(subs.isEmpty());
        assertTrue(mod.isEmpty());
    }
}
