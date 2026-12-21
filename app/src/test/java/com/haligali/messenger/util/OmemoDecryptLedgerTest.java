package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Rules around re-decrypting the same OMEMO ciphertext.
 *
 * <p>A Signal message key is single-use, so a second decrypt of the same stanza
 * must always fail. Smack reports that failure with the same text it uses for a
 * missing recipient key ("no suitable message key was provided"), which is why
 * the app must not attempt it in the first place: every repeat produced a bogus
 * error in the field log while the message itself had already been delivered.</p>
 */
public class OmemoDecryptLedgerTest {

    private static final String SENDER = "alice@localhost";
    private static final String ID = "64334e79-a78c-4498-a64d-64b0bdf6f470";

    @Test public void keyIsCaseInsensitiveAndScopedToSender() {
        String key = OmemoDecryptLedger.key("Alice@LocalHost", ID);
        assertEquals(key, OmemoDecryptLedger.key(SENDER, ID));
        assertFalse(key.equals(OmemoDecryptLedger.key("bob@localhost", ID)));
    }

    @Test public void stanzaWithoutIdOrSenderHasNoKey() {
        assertNull(OmemoDecryptLedger.key(SENDER, null));
        assertNull(OmemoDecryptLedger.key(SENDER, ""));
        assertNull(OmemoDecryptLedger.key(null, ID));
        assertNull(OmemoDecryptLedger.key("", ID));
    }

    @Test public void firstAttemptClaimsTheStanza() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        assertTrue(ledger.begin(key));
        // While in flight the ciphertext is taken, but has no outcome yet.
        assertFalse(ledger.begin(key));
        assertTrue(ledger.outcome(key) == null);
    }

    @Test public void deliveredStanzaIsNeverDecryptedAgain() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endDelivered(key);

        assertFalse("a delivered stanza must not be re-decrypted", ledger.begin(key));
        assertEquals(Boolean.TRUE, ledger.outcome(key));
    }

    @Test public void consumedStanzaIsNotRetriedEither() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endConsumed(key);

        // Key transport and untrusted senders consume the key without output,
        // so a retry can only fail.
        assertFalse(ledger.begin(key));
        assertEquals(Boolean.FALSE, ledger.outcome(key));
    }

    @Test public void failedStanzaStaysRetryable() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endFailed(key);

        // Nothing was consumed, so a later delivery (after key exchange or a
        // session repair) must be allowed to succeed.
        assertNull(ledger.outcome(key));
        assertTrue(ledger.begin(key));
    }

    @Test public void carbonCopyDoesNotDowngradeDeliveredOutcome() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endDelivered(key);
        // The carbon copy of our own message is handled after the live delivery.
        ledger.endConsumed(key);
        assertEquals(Boolean.TRUE, ledger.outcome(key));
    }

    @Test public void lateFailureDoesNotEraseKnownOutcome() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endDelivered(key);
        ledger.endFailed(key);
        assertEquals("a settled stanza must stay settled", Boolean.TRUE, ledger.outcome(key));
        assertFalse(ledger.begin(key));
    }

    @Test public void claimsArePerStanza() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String first = OmemoDecryptLedger.key(SENDER, "id-1");
        String second = OmemoDecryptLedger.key(SENDER, "id-2");
        ledger.begin(first);
        assertTrue("a different message must not be blocked", ledger.begin(second));
    }

    @Test public void unidentifiableStanzaIsAlwaysDecryptable() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        // Without an id there is nothing to remember; the old behaviour (try to
        // decrypt) is kept so a message is never dropped because of bookkeeping.
        assertTrue(ledger.begin(null));
        assertTrue(ledger.begin(null));
        assertNull(ledger.outcome(null));
        assertEquals(0, ledger.size());
    }

    @Test public void ledgerDropsOldestEntriesInsteadOfGrowingWithoutBound() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger(3);
        for (int i = 0; i < 5; i++) {
            String key = OmemoDecryptLedger.key(SENDER, "id-" + i);
            ledger.begin(key);
            ledger.endDelivered(key);
        }
        assertEquals(3, ledger.size());
        // The two oldest were trimmed, so they are retryable again; the newest
        // three are still remembered.
        assertFalse(ledger.begin(OmemoDecryptLedger.key(SENDER, "id-4")));
        assertTrue(ledger.begin(OmemoDecryptLedger.key(SENDER, "id-0")));
    }

    @Test public void clearForgetsEverything() {
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        String key = OmemoDecryptLedger.key(SENDER, ID);
        ledger.begin(key);
        ledger.endDelivered(key);
        ledger.clear();
        assertEquals(0, ledger.size());
        assertTrue(ledger.begin(key));
    }
}
