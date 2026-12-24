package com.haligali.messenger.util;

import org.junit.Test;

import java.security.GeneralSecurityException;
import java.security.PublicKey;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Two devices exchanging an end-to-end message (audit 1.1.6 and 1.1.7).
 *
 * <p>1.1.6 asks for a unit proof that one device encrypts and the other
 * decrypts; 1.1.7 asks for the delivery path, where the same ciphertext
 * reaches the receiver more than once (live stanza, carbon copy, MAM replay)
 * and must still produce exactly one message. Both run here against the real
 * {@link Crypto} implementation, with two independent key pairs standing in
 * for two devices. The OMEMO half of 1.1.7 is covered separately by
 * {@link OmemoDecryptLedgerTest}, which drives the ledger the app uses for
 * those repeats.</p>
 */
public class CryptoTwoDeviceTest {

    /**
     * One device: its own key pair, plus the public key it advertises on the
     * wire. Encryption takes the <em>receiver's</em> key, decryption takes the
     * <em>sender's</em> key -- exactly how the app uses {@link Crypto}.
     */
    private static final class Device {
        final String name;
        final Crypto crypto = new Crypto();
        final PublicKey ownKey;

        Device(String name) throws GeneralSecurityException {
            this.name = name;
            crypto.generate();
            this.ownKey = Crypto.parsePublicKey(crypto.publicKeyB64());
        }
    }

    private static Device[] twoDevices() throws GeneralSecurityException {
        return new Device[]{new Device("alice@localhost"), new Device("bob@localhost")};
    }

    // ---------- 1.1.6: one device encrypts, the other decrypts ----------

    @Test public void bobReadsWhatAliceWrote() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];

        String wire = alice.crypto.encryptFor("привет из Hydra", bob.ownKey);
        assertEquals("привет из Hydra", bob.crypto.decryptFrom(wire, alice.ownKey));
    }

    @Test public void wireCarriesNoPlaintext() throws GeneralSecurityException {
        Device[] d = twoDevices();
        String secret = "секретный адрес https://example.org/private?token=42";
        String wire = d[0].crypto.encryptFor(secret, d[1].ownKey);

        assertTrue("wire must keep the HGENC1 envelope", wire.startsWith(Crypto.ENC_PREFIX));
        assertFalse("plaintext must not survive on the wire", wire.contains("example.org"));
        assertFalse(wire.contains("token=42"));
    }

    @Test public void conversationGoesBothWays() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];

        String toBob = alice.crypto.encryptFor("ты тут?", bob.ownKey);
        assertEquals("ты тут?", bob.crypto.decryptFrom(toBob, alice.ownKey));

        String toAlice = bob.crypto.encryptFor("да, пишу", alice.ownKey);
        assertEquals("да, пишу", alice.crypto.decryptFrom(toAlice, bob.ownKey));
    }

    @Test public void sameBodyEncryptsDifferentlyEveryTime() throws GeneralSecurityException {
        Device[] d = twoDevices();
        String a = d[0].crypto.encryptFor("ok", d[1].ownKey);
        String b = d[0].crypto.encryptFor("ok", d[1].ownKey);

        // A fresh IV per message: identical plaintext must not give identical
        // ciphertext, otherwise the server can tell repeated messages apart.
        assertNotEquals(a, b);
        assertEquals("ok", d[1].crypto.decryptFrom(a, d[0].ownKey));
        assertEquals("ok", d[1].crypto.decryptFrom(b, d[0].ownKey));
    }

    @Test public void thirdPartyCannotDecrypt() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device eve = new Device("eve@localhost");

        String wire = d[0].crypto.encryptFor("только для боба", d[1].ownKey);
        try {
            String leaked = eve.crypto.decryptFrom(wire, d[0].ownKey);
            fail("outsider decrypted the message: " + leaked);
        } catch (GeneralSecurityException expected) {
            // AES-GCM tag check fails: exactly what must happen.
        }
    }

    @Test public void tamperedCiphertextIsRejected() throws GeneralSecurityException {
        Device[] d = twoDevices();
        String wire = d[0].crypto.encryptFor("не подделать", d[1].ownKey);

        // Flip one character inside the ciphertext: GCM authentication must
        // reject it instead of returning corrupted text.
        char[] chars = wire.toCharArray();
        int idx = Crypto.ENC_PREFIX.length() + 8;
        chars[idx] = chars[idx] == 'A' ? 'B' : 'A';
        try {
            d[1].crypto.decryptFrom(new String(chars), d[0].ownKey);
            fail("tampered ciphertext was accepted");
        } catch (GeneralSecurityException expected) {
            // integrity check failed as designed
        }
    }

    @Test public void keyPairSurvivesRestore() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Crypto restored = new Crypto();
        restored.restore(d[0].crypto.privateKeyB64(), d[0].crypto.publicKeyB64());

        assertEquals(d[0].crypto.publicKeyB64(), restored.publicKeyB64());
        String wire = restored.encryptFor("после перезапуска", d[1].ownKey);
        assertEquals("после перезапуска", d[1].crypto.decryptFrom(wire, d[0].ownKey));
    }

    @Test public void restoreDerivesPublicKeyFromPrivate() throws GeneralSecurityException {
        // Desync regression: stored pub from a different pair must not poison
        // the restored identity (every message used to fail AEADBadTag).
        Device[] d = twoDevices();
        Crypto restored = new Crypto();
        restored.restore(d[0].crypto.privateKeyB64(), d[1].crypto.publicKeyB64());

        assertEquals("public key must follow the private key", d[0].crypto.publicKeyB64(), restored.publicKeyB64());
        String wire = restored.encryptFor("расcинхрон не страшен", d[1].ownKey);
        assertEquals("расcинхрон не страшен", d[1].crypto.decryptFrom(wire, d[0].ownKey));
    }

    @Test public void notReadyCryptoFailsClosed() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Crypto fresh = new Crypto();
        assertFalse(fresh.isReady());
        assertEquals("", fresh.publicKeyB64());
        assertEquals(Crypto.KEY_PREFIX, fresh.keyAnnouncement());
        try {
            fresh.encryptFor("hi", d[1].ownKey);
            fail("encrypt before generate/restore must throw");
        } catch (GeneralSecurityException expected) {
            // catchable failure, not NPE/IllegalState from internals
        }
        try {
            fresh.decryptFrom(Crypto.ENC_PREFIX + "AAAA", d[0].ownKey);
            fail("decrypt before generate/restore must throw");
        } catch (GeneralSecurityException expected) {
            // same contract
        }
    }

    // ---------- 1.1.7: delivery path, same stanza arrives twice ----------

    /**
     * Simulated delivery: the server hands the same stanza to the receiver
     * twice (live + carbon copy), as ejabberd does for our own account.
     */
    private static final class Delivery {
        private final Device receiver;
        private final OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        int delivered;
        int skipped;
        String lastPlaintext;

        Delivery(Device receiver) {
            this.receiver = receiver;
        }

        /**
         * @param senderBare the sender's bare JID, as it arrives in the stanza
         * @param senderKey  the sender's advertised public key
         * @param stanzaId   the XMPP stanza id, identical for both deliveries
         * @param wire       the ciphertext the server stores and forwards
         */
        void deliver(String senderBare, PublicKey senderKey, String stanzaId, String wire) {
            String key = OmemoDecryptLedger.key(senderBare, stanzaId);
            if (!ledger.begin(key)) {
                skipped++;
                return;
            }
            try {
                String plaintext = receiver.crypto.decryptFrom(wire, senderKey);
                ledger.endDelivered(key);
                delivered++;
                lastPlaintext = plaintext;
            } catch (GeneralSecurityException e) {
                ledger.endFailed(key);
                throw new AssertionError("decrypt failed", e);
            }
        }
    }

    @Test public void redeliveredStanzaIsShownOnce() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];
        String wire = alice.crypto.encryptFor("одно сообщение", bob.ownKey);

        Delivery toBob = new Delivery(bob);
        toBob.deliver("alice@localhost", alice.ownKey, "stanza-1", wire);   // live
        toBob.deliver("alice@localhost", alice.ownKey, "stanza-1", wire);   // carbon copy
        toBob.deliver("alice@localhost", alice.ownKey, "stanza-1", wire);   // MAM replay

        assertEquals("plaintext must be surfaced exactly once", 1, toBob.delivered);
        assertEquals(2, toBob.skipped);
        assertEquals("одно сообщение", toBob.lastPlaintext);
    }

    @Test public void distinctStanzasAreAllDelivered() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];
        Delivery toBob = new Delivery(bob);

        for (int i = 0; i < 5; i++) {
            String wire = alice.crypto.encryptFor("msg " + i, bob.ownKey);
            toBob.deliver("alice@localhost", alice.ownKey, "stanza-" + i, wire);
            toBob.deliver("alice@localhost", alice.ownKey, "stanza-" + i, wire);
        }

        assertEquals(5, toBob.delivered);
        assertEquals(5, toBob.skipped);
        assertEquals("msg 4", toBob.lastPlaintext);
    }

    @Test public void failedDecryptStaysRetryable() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];
        String wire = alice.crypto.encryptFor("починится", bob.ownKey);
        String key = OmemoDecryptLedger.key("alice@localhost", "stanza-7");

        // First attempt hits a stanza the receiver cannot open yet.
        OmemoDecryptLedger ledger = new OmemoDecryptLedger();
        assertTrue(ledger.begin(key));
        ledger.endFailed(key);
        assertNull(ledger.outcome(key));

        // After the session is repaired, the same stanza must decrypt.
        assertTrue("a failed attempt must not consume the key", ledger.begin(key));
        assertEquals("починится", bob.crypto.decryptFrom(wire, alice.ownKey));
        ledger.endDelivered(key);
        assertFalse(ledger.begin(key));
    }

    @Test public void ledgerIsScopedPerSender() throws GeneralSecurityException {
        Device[] d = twoDevices();
        Device alice = d[0], bob = d[1];
        Device carol = new Device("carol@localhost");

        // Two senders may reuse the same stanza id; only the (sender, id) pair
        // identifies a message, so neither delivery may be swallowed.
        Delivery toBob = new Delivery(bob);
        toBob.deliver("alice@localhost", alice.ownKey, "shared-id",
                alice.crypto.encryptFor("от алисы", bob.ownKey));
        toBob.deliver("carol@localhost", carol.ownKey, "shared-id",
                carol.crypto.encryptFor("от кэрол", bob.ownKey));

        assertEquals(2, toBob.delivered);
        assertEquals(0, toBob.skipped);
    }
}
