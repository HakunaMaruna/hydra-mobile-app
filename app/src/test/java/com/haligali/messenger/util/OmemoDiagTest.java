package com.haligali.messenger.util;

import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Parser for Smack's OMEMO failure text.
 *
 * <p>The "Provides keys" list is the set of recipients in the stanza header, not
 * the keys that were attempted. The tests pin that down, because reading it as
 * "keys that failed" once led to a wrong diagnosis: a stanza re-decrypted after
 * its single-use message key had been consumed still lists our own device.</p>
 */
public class OmemoDiagTest {

    /** Verbatim text from the field log (9 recipient devices). */
    private static final String FIELD_TEXT =
            "Transported key could not be decrypted, since no suitable message key was provided. "
                    + "Provides keys: [1252765455, 581437378, 179654318, 1854002723, 2022124251, "
                    + "35416319, 482451751, 617607531, 824361793]";

    @Test public void parsesProvidedKeys() {
        Set<Integer> ids = OmemoDiag.providedDeviceIds(FIELD_TEXT);
        assertEquals(9, ids.size());
        assertTrue(ids.contains(1252765455));
        assertTrue(ids.contains(824361793));
        assertTrue(ids.contains(35416319));
    }

    @Test public void listsOurDeviceWhenTheSenderAddressedIt() {
        assertTrue(OmemoDiag.addressedTo(FIELD_TEXT, 581437378));
        assertEquals("recipients=9 ours-present", OmemoDiag.describe(FIELD_TEXT, 581437378));
    }

    @Test public void listsAbsenceOnlyAsHeaderFact() {
        assertFalse(OmemoDiag.addressedTo(FIELD_TEXT, 999));
        assertEquals("recipients=9 ours-absent-999", OmemoDiag.describe(FIELD_TEXT, 999));
    }

    @Test public void consumedKeyStillReportsOurDevicePresent() {
        // The exact trap: this stanza was decrypted successfully a moment earlier,
        // so its message key was consumed. Our device is still in the header.
        // A classifier that treats "absent from the list" as the failure cause
        // would also have to treat this case as healthy, which it is not.
        assertTrue(OmemoDiag.addressedTo(FIELD_TEXT, 581437378));
    }

    @Test public void noRecipientListIsReportedAsSuch() {
        // An auth-tag or payload failure carries no "Provides keys" section.
        String other = "Invalid message key length: 12";
        assertTrue(OmemoDiag.providedDeviceIds(other).isEmpty());
        assertEquals("no-recipient-list", OmemoDiag.describe(other, 42));
    }

    @Test public void malformedEntriesAreSkipped() {
        Set<Integer> ids = OmemoDiag.providedDeviceIds("Provides keys: [7, x, 9, ]");
        assertEquals(2, ids.size());
        assertTrue(ids.contains(7));
        assertTrue(ids.contains(9));
    }

    @Test public void emptyListPreservesDeviceIdInSummary() {
        assertTrue(OmemoDiag.providedDeviceIds("Provides keys: []").isEmpty());
        assertEquals("no-recipient-list", OmemoDiag.describe("Provides keys: []", 42));
    }

    @Test public void nullAndBlankAreSafe() {
        assertTrue(OmemoDiag.providedDeviceIds(null).isEmpty());
        assertTrue(OmemoDiag.providedDeviceIds("").isEmpty());
        assertFalse(OmemoDiag.addressedTo(null, 1));
        assertEquals("no-recipient-list", OmemoDiag.describe(null, 1));
    }
}
