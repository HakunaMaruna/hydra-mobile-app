package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

public class BlockedStoreTest {

    @Test public void normalizeStripsResourceAndLowercases() {
        assertEquals("bob@localhost", BlockedStore.normalize("Bob@LocalHost/phone"));
        assertEquals("bob@localhost", BlockedStore.normalize("  bob@localhost "));
        assertEquals("", BlockedStore.normalize(null));
        assertEquals("", BlockedStore.normalize(""));
    }

    @Test public void containsMatchesBareFormsOnly() {
        Set<String> set = new HashSet<>();
        set.add("bob@localhost");
        assertTrue(BlockedStore.contains(set, "bob@localhost"));
        assertTrue(BlockedStore.contains(set, "BOB@localhost/hydra-android"));
        assertFalse(BlockedStore.contains(set, "alice@localhost"));
        assertFalse(BlockedStore.contains(set, null));
        assertFalse(BlockedStore.contains(null, "bob@localhost"));
        // Conference rooms are never in the block set by construction, and a
        // room JID must not accidentally match a user entry.
        assertFalse(BlockedStore.contains(set, "bob@conference.localhost"));
    }
}
