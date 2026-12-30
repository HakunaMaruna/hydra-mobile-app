package com.haligali.messenger;

import org.json.JSONArray;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Key history must survive key rotation and the one-time migration after an
 * app update: archived HGENC1 messages under replaced keys stay decryptable.
 */
public class KeyHistoryTest {
    @Test public void prependsNewKeyBeforeExistingHistory() throws Exception {
        JSONArray arr = new JSONArray(XmppManager.prependKeyHistory(
                "[\"A\",\"B\"]", "C", "D", 16));
        assertEquals(3, arr.length());
        assertEquals("C", arr.getString(0));
        assertEquals("A", arr.getString(1));
        assertEquals("B", arr.getString(2));
    }

    @Test public void dropsExcludedCurrentKeyAndDuplicates() throws Exception {
        JSONArray excluded = new JSONArray(XmppManager.prependKeyHistory(
                "[\"B\",\"A\",\"B\"]", "A", "A", 16));
        assertEquals(1, excluded.length());
        assertEquals("B", excluded.getString(0));

        JSONArray deduped = new JSONArray(XmppManager.prependKeyHistory(
                "[\"A\",\"B\",\"A\"]", "A", "C", 16));
        assertEquals(2, deduped.length());
        assertEquals("A", deduped.getString(0));
        assertEquals("B", deduped.getString(1));
    }

    @Test public void capsHistoryAndKeepsNewestKeys() throws Exception {
        JSONArray prev = new JSONArray();
        for (int i = 0; i < 25; i++) prev.put("k" + i);
        JSONArray arr = new JSONArray(XmppManager.prependKeyHistory(
                prev.toString(), "new", "current", 16));
        assertEquals(16, arr.length());
        assertEquals("new", arr.getString(0));
        assertEquals("k0", arr.getString(1));
        assertEquals("k14", arr.getString(15));
    }

    @Test public void handlesMissingOrBrokenHistory() {
        String fresh = XmppManager.prependKeyHistory(null, "A", "B", 16);
        assertTrue(fresh.contains("\"A\""));
        assertTrue(fresh.contains("["));
        // Malformed JSON is returned untouched instead of crashing the store.
        assertEquals("{broken", XmppManager.prependKeyHistory("{broken", "A", "B", 16));
    }
}
