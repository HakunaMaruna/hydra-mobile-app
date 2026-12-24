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
    /** Old own private keys kept so archived messages encrypted to a previous
     *  public key still decrypt after an own-key rotation. */
    private final java.util.List<PrivateKey> historicalPrivateKeys = new java.util.ArrayList<>();

    /** Generate a fresh key pair. */
    public void generate() throws GeneralSecurityException {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance(KEY_ALG);
        kpg.initialize(new ECGenParameterSpec(CURVE), new SecureRandom());
        KeyPair kp = kpg.generateKeyPair();
        this.privateKey = kp.getPrivate();
        this.publicKey = kp.getPublic();
        this.publicKeyB64 = b64(publicKey.getEncoded());
    }

    /**
     * Restore a key pair from base64 exports.
     *
     * <p>The public key is re-derived from the private key instead of trusting
     * {@code pubB64}: if the stored pair ever desynchronised (e.g. pub from a
     * previous generate), the old code silently kept the mismatched pair and
     * every message failed with AEADBadTag. The private key is the source of
     * truth; {@code pubB64} is only validated for well-formedness. If the
     * public key cannot be derived, this throws so the caller generates a
     * fresh pair instead of running with a broken one.</p>
     */
    public void restore(@NonNull String privB64, @NonNull String pubB64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        try {
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(unb64(privB64)));
            kf.generatePublic(new X509EncodedKeySpec(unb64(pubB64))); // validate only
            PublicKey derived = derivePublicKey(priv);
            if (derived == null) throw new GeneralSecurityException("cannot derive public key from private key");
            this.privateKey = priv;
            this.publicKey = derived;
            this.publicKeyB64 = b64(derived.getEncoded());
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed stored key: " + e.getMessage());
        }
    }

    /** Restore only the private half and re-derive its public key (used when
     *  the stored public half is missing but the private key is intact). */
    public void restorePrivate(@NonNull String privB64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        try {
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(unb64(privB64)));
            PublicKey derived = derivePublicKey(priv);
            if (derived == null) throw new GeneralSecurityException("cannot derive public key from private key");
            this.privateKey = priv;
            this.publicKey = derived;
            this.publicKeyB64 = b64(derived.getEncoded());
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed stored key: " + e.getMessage());
        }
    }

    /** Keep an older own private key for decrypting messages addressed to the
     *  previous public key (for example after a key rotation/reinstall). */
    public synchronized void addHistoricalPrivateKey(@NonNull String privB64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        try {
            PrivateKey priv = kf.generatePrivate(new PKCS8EncodedKeySpec(unb64(privB64)));
            byte[] enc = priv.getEncoded();
            for (PrivateKey existing : historicalPrivateKeys) {
                if (java.util.Arrays.equals(existing.getEncoded(), enc)) return;
            }
            historicalPrivateKeys.add(priv);
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("malformed historical key: " + e.getMessage());
        }
    }

    public synchronized void clearHistoricalPrivateKeys() {
        historicalPrivateKeys.clear();
    }

    /** Derive the EC public key matching {@code priv} (s * G on the curve), or null. */
    private static PublicKey derivePublicKey(PrivateKey priv) {
        try {
            if (!(priv instanceof java.security.interfaces.ECPrivateKey)) return null;
            java.security.interfaces.ECPrivateKey ecPriv = (java.security.interfaces.ECPrivateKey) priv;
            java.security.AlgorithmParameters params =
                    java.security.AlgorithmParameters.getInstance(KEY_ALG);
            params.init(new ECGenParameterSpec(CURVE));
            java.security.spec.ECParameterSpec spec = params.getParameterSpec(java.security.spec.ECParameterSpec.class);
            if (!(spec.getCurve().getField() instanceof java.security.spec.ECFieldFp)) return null;
            java.math.BigInteger p = ((java.security.spec.ECFieldFp) spec.getCurve().getField()).getP();
            java.security.spec.ECPoint g = spec.getGenerator();
            java.math.BigInteger s = ecPriv.getS();
            java.security.spec.ECPoint q = scalarMultiply(g, s, spec.getCurve().getA(), p);
            return KeyFactory.getInstance(KEY_ALG).generatePublic(new java.security.spec.ECPublicKeySpec(q, spec));
        } catch (Throwable t) {
            return null;
        }
    }

    /** Affine double-and-add for s*G over GF(p) with curve coefficient a. */
    private static java.security.spec.ECPoint scalarMultiply(java.security.spec.ECPoint point,
                                                             java.math.BigInteger s,
                                                             java.math.BigInteger a,
                                                             java.math.BigInteger p) {
        if (point == null || java.security.spec.ECPoint.POINT_INFINITY.equals(point)) {
            return java.security.spec.ECPoint.POINT_INFINITY;
        }
        java.security.spec.ECPoint result = java.security.spec.ECPoint.POINT_INFINITY;
        java.security.spec.ECPoint addend = point;
        for (int i = 0; i < s.bitLength(); i++) {
            if (s.testBit(i)) result = ecAdd(result, addend, a, p);
            addend = ecAdd(addend, addend, a, p);
        }
        return result;
    }

    private static java.security.spec.ECPoint ecAdd(java.security.spec.ECPoint p1,
                                                    java.security.spec.ECPoint p2,
                                                    java.math.BigInteger a,
                                                    java.math.BigInteger p) {
        if (java.security.spec.ECPoint.POINT_INFINITY.equals(p1)) return p2;
        if (java.security.spec.ECPoint.POINT_INFINITY.equals(p2)) return p1;
        java.math.BigInteger x1 = p1.getAffineX(), y1 = p1.getAffineY();
        java.math.BigInteger x2 = p2.getAffineX(), y2 = p2.getAffineY();
        java.math.BigInteger lambda;
        if (x1.equals(x2) && y1.add(y2).mod(p).equals(java.math.BigInteger.ZERO)) {
            return java.security.spec.ECPoint.POINT_INFINITY;
        }
        if (x1.equals(x2) && y1.equals(y2)) {
            // lambda = (3*x1^2 + a) / (2*y1)
            lambda = x1.multiply(x1).multiply(java.math.BigInteger.valueOf(3)).add(a)
                    .multiply(y1.shiftLeft(1).mod(p).modInverse(p)).mod(p);
        } else {
            lambda = y2.subtract(y1).multiply(x2.subtract(x1).mod(p).modInverse(p)).mod(p);
        }
        java.math.BigInteger x3 = lambda.multiply(lambda).subtract(x1).subtract(x2).mod(p);
        java.math.BigInteger y3 = lambda.multiply(x1.subtract(x3)).subtract(y1).mod(p);
        return new java.security.spec.ECPoint(x3, y3);
    }

    public boolean isReady() {
        return privateKey != null && publicKey != null;
    }

    /** Our own public key, base64 X.509 (empty until generate/restore succeeded). */
    @NonNull public String publicKeyB64() {
        return publicKeyB64 == null ? "" : publicKeyB64;
    }

    /** Fail with a catchable security exception (not NPE) when used before ready. */
    private void requireReady() throws GeneralSecurityException {
        if (!isReady()) throw new GeneralSecurityException("crypto not ready");
    }

    /** Our own private key, base64 PKCS#8 (for local persistence only). */
    @Nullable public String privateKeyB64() {
        return privateKey == null ? null : b64(privateKey.getEncoded());
    }

    /** Wire token announcing our public key (empty key part until ready). */
    @NonNull public String keyAnnouncement() {
        return KEY_PREFIX + publicKeyB64();
    }

    /** Decode a contact's base64 X.509 public key. */
    @NonNull public static PublicKey parsePublicKey(@NonNull String b64) throws GeneralSecurityException {
        KeyFactory kf = KeyFactory.getInstance(KEY_ALG);
        return kf.generatePublic(new X509EncodedKeySpec(unb64(b64)));
    }

    /** Raw ECDH shared secret with a contact (input keying material). */
    private byte[] ecdhSecret(PublicKey other) throws GeneralSecurityException {
        requireReady();
        return ecdhSecret(privateKey, other);
    }

    private static byte[] ecdhSecret(PrivateKey ownKey, PublicKey other) throws GeneralSecurityException {
        KeyAgreement ka = KeyAgreement.getInstance(AGREEMENT);
        ka.init(ownKey);
        ka.doPhase(other, true);
        return ka.generateSecret();
    }

    /** Derive the shared AES-256 key with a contact via ECDH + HKDF-SHA256. */
    public byte[] sharedKey(@NonNull PublicKey other) throws GeneralSecurityException {
        requireReady();
        return hkdfSha256(ecdhSecret(other), HKDF_SALT, HKDF_INFO);
    }

    private static byte[] sharedKeyWith(PrivateKey ownKey, PublicKey other) throws GeneralSecurityException {
        return hkdfSha256(ecdhSecret(ownKey, other), HKDF_SALT, HKDF_INFO);
    }

    /**
     * Pre-HKDF key derivation (plain SHA-256 of the ECDH secret), kept only so
     * ciphertexts produced by older builds still decrypt. New messages are
     * always encrypted with the HKDF key.
     */
    private static byte[] sharedKeyLegacyWith(PrivateKey ownKey, PublicKey other) throws GeneralSecurityException {
        return sha256(ecdhSecret(ownKey, other));
    }

    /** Encrypt UTF-8 plaintext for a contact; returns {@code HGENC1:base64}. */
    @NonNull public String encryptFor(@NonNull String plaintext, @NonNull PublicKey recipient) throws GeneralSecurityException {
        requireReady();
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
        requireReady();
        String data = wire.startsWith(ENC_PREFIX) ? wire.substring(ENC_PREFIX.length()) : wire;
        byte[] blob = unb64(data);
        if (blob.length < GCM_IV_BYTES + 1) throw new GeneralSecurityException("ciphertext too short");
        byte[] iv = new byte[GCM_IV_BYTES];
        System.arraycopy(blob, 0, iv, 0, GCM_IV_BYTES);
        byte[] ct = new byte[blob.length - GCM_IV_BYTES];
        System.arraycopy(blob, GCM_IV_BYTES, ct, 0, ct.length);
        // Current key + HKDF first, then legacy SHA-256 derivation, then the
        // same for every archived own private key. This keeps messages sent to
        // a previous public key readable after an own-key rotation/reinstall.
        java.util.List<PrivateKey> ownKeys = new java.util.ArrayList<>();
        synchronized (this) {
            if (privateKey != null) ownKeys.add(privateKey);
            ownKeys.addAll(historicalPrivateKeys);
        }
        GeneralSecurityException failure = null;
        for (PrivateKey ownKey : ownKeys) {
            byte[][] candidateKeys;
            try {
                candidateKeys = new byte[][]{sharedKeyWith(ownKey, sender), sharedKeyLegacyWith(ownKey, sender)};
            } catch (GeneralSecurityException e) {
                failure = e;
                continue;
            }
            for (byte[] key : candidateKeys) {
                try {
                    Cipher c = Cipher.getInstance(CIPHER);
                    c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
                    byte[] pt = c.doFinal(ct);
                    return new String(pt, StandardCharsets.UTF_8);
                } catch (GeneralSecurityException e) {
                    failure = e; // wrong key version/identity: try the next candidate
                }
            }
        }
        throw failure != null ? failure : new GeneralSecurityException("no private key available");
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
