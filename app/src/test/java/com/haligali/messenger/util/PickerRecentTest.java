package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class PickerRecentTest {

    @Test public void moveToFrontDedupesAndCaps() {
        List<String> in = Arrays.asList("a", "b", "c");
        assertEquals(Arrays.asList("c", "a", "b"),
                PickerRecent.moveToFront(in, "c", 24));
        assertEquals(Arrays.asList("x", "a", "b"),
                PickerRecent.moveToFront(in, "x", 3));
    }

    @Test public void moveToFrontToleratesNullAndEmpty() {
        assertEquals(Arrays.asList("k"), PickerRecent.moveToFront(null, "k", 48));
        assertEquals(Arrays.asList("a"), PickerRecent.moveToFront(
                Arrays.asList("a", null, ""), "", 48));
    }

    @Test public void toggleInListAddsAndRemoves() {
        List<String> in = Arrays.asList("a", "b");
        assertEquals(Arrays.asList("c", "a", "b"),
                PickerRecent.toggleInList(in, "c", 24));
        assertEquals(Arrays.asList("b"), PickerRecent.toggleInList(in, "a", 24));
        assertEquals(Arrays.asList("a", "b"), PickerRecent.toggleInList(in, "", 24));
    }

    @Test public void keyFormatsAreStable() {
        assertEquals("u\u0001😂", PickerRecent.emojiKey("😂"));
        assertEquals("e\u0001pack\u00017", PickerRecent.customEmojiKey("pack", 7));
        assertEquals("pack\u00013", PickerRecent.stickerKey("pack", 3));
    }
}
