package com.haligali.messenger.util;

import org.junit.Test;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * parsePublicKey must only accept valid non-infinity points on P-256
 * (secp256r1) before the key is ever used for ECDH.
 */
public class CryptoPointValidationTest {

    private static void assertRejected(String b64, String what) {
        try {
            Crypto.parsePublicKey(b64);
            fail("expected rejection: " + what);
        } catch (GeneralSecurityException expected) {
            assertNotNull(expected.getMessage());
            assertFalse(expected.getMessage().isEmpty());
        }
    }

    @Test public void validP256KeyIsAccepted() throws Exception {
        Crypto crypto = new Crypto();
        crypto.generate();
        PublicKey key = Crypto.parsePublicKey(crypto.publicKeyB64());
        assertTrue(key instanceof ECPublicKey);
        ECPublicKey ec = (ECPublicKey) key;
        assertNotNull(ec.getParams());
        assertNotNull(ec.getW());
    }

    @Test public void offCurvePointIsRejected() throws Exception {
        Crypto crypto = new Crypto();
        crypto.generate();
        byte[] encoded = Base64.getDecoder().decode(crypto.publicKeyB64());
        // Uncompressed SEC1 point is the tail of the SPKI: 0x04 || X || Y.
        // Flipping a Y byte moves the point off the curve.
        encoded[encoded.length - 1] ^= 0x01;
        assertRejected(Base64.getEncoder().encodeToString(encoded), "off-curve point");
    }

    @Test public void wrongCurveIsRejected() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp384r1"));
        KeyPair kp = kpg.generateKeyPair();
        String b64 = Base64.getEncoder().encodeToString(kp.getPublic().getEncoded());
        assertRejected(b64, "secp384r1 key");
    }

    @Test public void garbageInputIsRejected() {
        assertRejected("", "empty string");
        assertRejected("not-base64!!!", "malformed base64");
        assertRejected("AAAA", "truncated/garbage DER");
        byte[] random = new byte[91];
        for (int i = 0; i < random.length; i++) random[i] = (byte) (i * 31 + 7);
        assertRejected(Base64.getEncoder().encodeToString(random), "random bytes");
    }
}
