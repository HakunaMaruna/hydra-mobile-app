package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Own display-name persistence/restore rules used across app updates. */
public class ProfileNameStoreTest {

    @Test public void cleanCollapsesWhitespaceAndDropsControlChars() {
        assertEquals("Prada Maruna", ProfileNameStore.clean("  Prada \n\t Maruna  "));
        assertEquals("", ProfileNameStore.clean(null));
    }

    @Test public void pickServerNamePrefersFnThenNickname() {
        assertEquals("Prada", ProfileNameStore.pickServerName(" Prada ", "prada"));
        assertEquals("prada", ProfileNameStore.pickServerName("", " prada "));
        assertEquals("", ProfileNameStore.pickServerName(null, null));
    }

    @Test public void effectiveOwnNameUsesLocalThenServerThenLocalpart() {
        assertEquals("Local Name",
                ProfileNameStore.effectiveOwnName("Local Name", "Server Name", "prada"));
        assertEquals("Server Name",
                ProfileNameStore.effectiveOwnName("", "Server Name", "prada"));
        assertEquals("prada",
                ProfileNameStore.effectiveOwnName("", "", "prada"));
    }

    @Test public void serverNameIsPersistedOnlyWhenLocalEmptyAndNotJustLocalpart() {
        assertTrue(ProfileNameStore.shouldPersistServerName("", "Prada Maruna", "prada"));
        assertTrue(ProfileNameStore.shouldPersistServerName(null, "Prada", "prada"));
        // Local value always wins, even if different from the server.
        assertFalse(ProfileNameStore.shouldPersistServerName("Local", "Server", "prada"));
        // Old builds published the localpart as FN/NICKNAME; don't persist that as custom.
        assertFalse(ProfileNameStore.shouldPersistServerName("", "prada", "prada"));
        assertFalse(ProfileNameStore.shouldPersistServerName("", "", "prada"));
    }
}
