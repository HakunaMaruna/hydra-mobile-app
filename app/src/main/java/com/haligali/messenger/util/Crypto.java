package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * End-to-end encryption for Hydra messages.
 *
 * <p>Scheme (demo-grade, self-contained, no external crypto dependency):
 * <ul>
 *   <li>Each device has a long-term EC P-256 (secp256r1) key pair.</li>
 *   <li>The public key (X.509, base64) is shared with contacts over XMPP.</li>
 *   <li>Per message a shared secret is derived with ECDH, then run through
 *       HKDF-SHA256 (with a fixed salt and a domain info string) to a 256-bit
 *       AES key.</li>
 *   <li>The body is encrypted with AES-256-GCM (96-bit random IV, 128-bit tag);
 *       output = base64( IV || ciphertext ).</li>
 * </ul>
 *
 * <p>The XMPP server only ever sees ciphertext. NOTE: this is NOT XEP-0384 OMEMO;
 * it has no forward secrecy and no device verification. It is a clear, auditable
 * E2EE demo. For production use Smack's smack-omemo + smack-omemo-signal.
 */
public class Crypto {

    public static final String ENC_PREFIX = "HGENC1:";
    public static final String KEY_PREFIX = "HGKEY1:";

    private static final String KEY_ALG = "EC";
    private static final String CURVE = "secp256r1";
    private static final String AGREEMENT = "ECDH";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int AES_KEY_BYTES = 32;

    private PrivateKey privateKey;
    private PublicKey publicKey;
    private String publicKeyB64;

    /** Generate a fresh key pair. */
    public void generate() throws GeneralSecurityException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(KEY_ALG);
        kpg.initialize(new ECGenParameterSpec(CURVE), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        this.privateKey = kp.getPrivate();
        this.publicKey = kp.getPublic();
        this.publicKeyB64 = b64(publicKey.getEncoded());
    }

    /** Restore a key pair from base64 exports. */
    public void restore(@NonNull String privB64, @NonNull String pubB64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        byte[] priv = unb64(privB64);
        byte[] pub = unb64(pubB64);
        this.privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(priv));
        this.publicKey = kf.generatePublic(new X509EncodedKeySpec(pub));
        this.publicKeyB64 = b64(this.publicKey.getEncoded());
    }

    public boolean isReady() {
        return privateKey != null && publicKey != null;
    }

    /** Our own public key, base64 X.509. */
    @NonNull public String publicKeyB64() {
        return publicKeyB64;
    }

    /** Our own private key, base64 PKCS#8 (for local persistence only). */
    @Nullable public String privateKeyB64() {
        return privateKey == null ? null : b64(privateKey.getEncoded());
    }

    /** Wire token announcing our public key. */
    @NonNull public String keyAnnouncement() {
        return KEY_PREFIX + publicKeyB64;
    }

    /** Decode a contact's base64 X.509 public key. */
    @NonNull public static PublicKey parsePublicKey(@NonNull String b64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        return kf.generatePublic(new X509EncodedKeySpec(unb64(b64)));
    }

    /** Raw ECDH shared secret with a contact (input keying material). */
    private byte[] ecdhSecret(PublicKey other) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance(AGREEMENT);
        ka.init(privateKey);
        ka.doPhase(other, true);
        return ka.generateSecret();
    }

    /** Derive the shared AES-256 key with a contact via ECDH + HKDF-SHA256. */
    public byte[] sharedKey(@NonNull PublicKey other) throws GeneralSecurityException {
        return hkdfSha256(ecdhSecret(other), HKDF_SALT, HKDF_INFO);
    }

    /**
     * Pre-HKDF key derivation (plain SHA-256 of the ECDH secret), kept only so
     * ciphertexts produced by older builds still decrypt. New messages are
     * always encrypted with the HKDF key.
     */
    private byte[] sharedKeyLegacy(PublicKey other) throws GeneralSecurityException {
        return sha256(ecdhSecret(other));
    }

    /** Encrypt UTF-8 plaintext for a contact; returns {@code HGENC1:base64}. */
    @NonNull public String encryptFor(@NonNull String plaintext, @NonNull PublicKey recipient) throws GeneralSecurityException {
        byte[] key = sharedKey(recipient);
        byte[] iv = new byte[GCM_IV_BYTES];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance(CIPHER);
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
        byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return ENC_PREFIX + b64(out);
    }

    /** Decrypt a {@code HGENC1:...} body from a contact. */
    @NonNull public String decryptFrom(@NonNull String wire, @NonNull PublicKey sender) throws GeneralSecurityException {
        String data = wire.startsWith(ENC_PREFIX) ? wire.substring(ENC_PREFIX.length()) : wire;
        byte[] blob = unb64(data);
        if (blob.length < GCM_IV_BYTES + 1) throw new GeneralSecurityException("ciphertext too short");
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(blob, 0, iv, 0, GCM_IV_BYTES);
        byte[] ct = new byte[blob.length - GCM_IV_BYTES];
        System.arraycopy(blob, GCM_IV_BYTES, ct, 0, ct.length);
        // Current HKDF key first; legacy SHA-256-derived key as fallback so
        // messages sent by older builds (pre-HKDF) still decrypt.
        GeneralSecurityException failure = null;
        byte[][] candidateKeys = new byte[][]{sharedKey(sender), sharedKeyLegacy(sender)};
        for (byte[] key : candidateKeys) {
            try {
                Cipher c = Cipher.getInstance(CIPHER);
                c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                byte[] pt = c.doFinal(ct);
                return new String(pt, StandardCharsets.UTF_8);
            } catch (GeneralSecurityException e) {
                failure = e; // wrong key version: try the next derivation
            }
        }
        throw failure;
    }

    // ---------- helpers ----------

    private static final byte[] HKDF_SALT = "Hydra/ECDH-HKDF/v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] HKDF_INFO = "Hydra/ECDH/fallback".getBytes(StandardCharsets.UTF_8);
    private static final int HKDF_HASH_LEN = 32;

    /**
     * HKDF (RFC 5869) with SHA-256: PRK = HMAC(salt, ikm), OKM = Expand(PRK, info || 0x01).
     * Both sides compute the same key because salt/info are constants shared by all
     * pairs; per-pair salt/epoch and key rotation are not part of the wire protocol yet.
     */
    private static byte[] hkdfSha256(byte[] ikm, byte[] salt, byte[] info) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] prk = mac.doFinal(ikm);
        mac.init(new SecretKeySpec(prk, "HmacSHA256"));
        byte[] okm = new byte[HKDF_HASH_LEN];
        byte[] t = new byte[0];
        int filled = 0;
        // RFC 5869 Expand: T(i) = HMAC(PRK, T(i-1) || info || i), T(0) empty.
        for (int counter = 1; filled < HKDF_HASH_LEN; counter++) {
            mac.update(t);
            mac.update(info);
            mac.update((byte) counter);
            t = mac.doFinal();
            for (int i = 0; i < t.length && filled < HKDF_HASH_LEN; i++) {
                okm[filled++] = t[i];
            }
        }
        return okm;
    }

    public static byte[] sha256(byte[] in) throws GeneralSecurityException {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(in);
        // trim/extend to AES_KEY_BYTES just in case (SHA-256 is already 32)
        byte[] out = new byte[AES_KEY_BYTES];
        System.arraycopy(d, 0, out, 0, Math.min(d.length, AES_KEY_BYTES));
        return out;
    }

    @NonNull public static String b64(byte[] data) {
        return java.util.Base64.getEncoder().encodeToString(data);
    }

    public static byte[] unb64(@NonNull String s) {
        return java.util.Base64.getDecoder().decode(s);
    }
}
