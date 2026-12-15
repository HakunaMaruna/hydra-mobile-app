package com.haligali.messenger.data;

import com.haligali.messenger.model.Msg;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class HistoryDedupeTest {
    private static final long MIN = 60_000L;
    private static final long T = 1_700_000_000_000L;

    private static Msg text(String id, boolean outgoing, String body, long ts) {
        Msg m = new Msg();
        m.id = id;
        m.outgoing = outgoing;
        m.text = body;
        m.timestamp = ts;
        return m;
    }

    private static Msg media(String id, boolean outgoing, String url, long ts) {
        Msg m = text(id, outgoing, "", ts);
        m.mediaUrl = url;
        return m;
    }

    @Test public void removesSameId() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("1", false, "hi", T),
                text("1", false, "hi", T + MIN)));
        assertEquals(1, HistoryDedupe.duplicates(list).size());
    }

    @Test public void removesSameTextWithinWindow() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("", false, "ok", T),
                text("", false, "ok", T + MIN)));
        List<Msg> dups = HistoryDedupe.duplicates(list);
        assertEquals(1, dups.size());
    }

    @Test public void keepsSameTextOutsideWindow() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("1", false, "ok", T),
                text("2", false, "ok", T + HistoryDedupe.TEXT_WINDOW_MS)));
        assertTrue(HistoryDedupe.duplicates(list).isEmpty());
    }

    @Test public void keepsSameTextInOppositeDirection() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("1", false, "ok", T),
                text("2", true, "ok", T + MIN)));
        assertTrue(HistoryDedupe.duplicates(list).isEmpty());
    }

    @Test public void keepsSameMediaUrlWithDistinctIds() {
        // Forwarding/re-sending the same file produces a new stanza id: it is a
        // new message, not a duplicate. Collapsing it ate real history on load.
        List<Msg> list = new ArrayList<>(Arrays.asList(
                media("1", true, "https://x/y.jpg", T),
                media("2", true, "https://x/y.jpg", T + 24 * 60 * MIN)));
        assertTrue(HistoryDedupe.duplicates(list).isEmpty());
    }

    @Test public void removesSameMediaUrlWithoutId() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                media("", true, "https://x/y.jpg", T),
                media("", true, "https://x/y.jpg", T + 24 * 60 * MIN)));
        assertEquals(1, HistoryDedupe.duplicates(list).size());
    }

    @Test public void keepsDistinctMessages() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("1", false, "one", T),
                text("2", false, "two", T + MIN),
                media("3", false, "https://x/z.jpg", T + 2 * MIN)));
        assertTrue(HistoryDedupe.duplicates(list).isEmpty());
    }

    @Test public void ignoresEmptyTextAndEmptyId() {
        List<Msg> list = new ArrayList<>(Arrays.asList(
                text("", false, "", T),
                text("", false, "", T)));
        assertTrue(HistoryDedupe.duplicates(list).isEmpty());
    }
}
