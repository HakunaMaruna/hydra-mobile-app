package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AES-256-GCM encryption of small secrets (XMPP password, own E2EE private key)
 * with a non-exportable AndroidKeyStore key. Stored format:
 * "v1:" + base64( iv(12) || ciphertext+tag ). Returns null on any failure;
 * callers must treat that as fail closed: never fall back to storing secrets in
 * plaintext (legacy plaintext fields are migrated once and then removed).
 */
public final class SecretBox {
    private static final String ALIAS = "haligali_secret_v1";
    private static final String PREFIX = "v1:";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private SecretBox() {}

    /** Drop the stored key (e.g. after KeyPermanentlyInvalidatedException). */
    private static void deleteKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS);
        } catch (Throwable t) {
            DiagLog.w("SECRET", "delete key failed: " + t);
        }
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            KeyStore.Entry e = ks.getEntry(ALIAS, null);
            if (e instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) e).getSecretKey();
            // Stale/non-secret entry under our alias: remove it, generate fresh below.
            ks.deleteEntry(ALIAS);
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    @Nullable public static String encrypt(@Nullable String plain) {
        if (plain == null) return null;
        // A permanently invalidated keystore key (lock-screen/biometric change)
        // must not wedge us forever: delete the alias and retry once with a
        // fresh key. Old ciphertexts stay undecryptable either way (fail closed).
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, key());
                byte[] iv = c.getIV();
                byte[] ct = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
                byte[] out = new byte[iv.length + ct.length];
                System.arraycopy(iv, 0, out, 0, iv.length);
                System.arraycopy(ct, 0, out, iv.length, ct.length);
                return PREFIX + Base64.encodeToString(out, Base64.NO_WRAP);
            } catch (KeyPermanentlyInvalidatedException e) {
                DiagLog.w("SECRET", "keystore key permanently invalidated on encrypt, recreating");
                deleteKey();
            } catch (Throwable t) {
                DiagLog.w("SECRET", "encrypt failed: " + t);
                return null;
            }
        }
        return null;
    }

    /** Decrypts a value produced by {@link #encrypt}; null on failure (fail closed). */
    @Nullable public static String decrypt(@Nullable String stored) {
        if (stored == null || !stored.startsWith(PREFIX)) return null;
        try {
            byte[] raw = Base64.decode(stored.substring(PREFIX.length()), Base64.NO_WRAP);
            if (raw.length <= IV_BYTES) return null;
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(TAG_BITS,
                    java.util.Arrays.copyOfRange(raw, 0, IV_BYTES)));
            byte[] pt = c.doFinal(raw, IV_BYTES, raw.length - IV_BYTES);
            return new String(pt, StandardCharsets.UTF_8);
        } catch (KeyPermanentlyInvalidatedException e) {
            // Ключ хранилища недействителен (пользователь сменил блокировку экрана).
            // Старый шифротекст не восстановить, но не удаляем alias — иначе на
            // следующем запуске у нас не останется ни ключа, ни возможности
            // попытаться снова после разблокировки. Возвращаем null (fail closed);
            // вызывающий (loadOrCreateOwnKey) создаст новую пару ключей.
            DiagLog.w("SECRET", "keystore key permanently invalidated on decrypt; own key lost");
            return null;
        } catch (Throwable t) {
            DiagLog.w("SECRET", "decrypt failed: " + t);
            return null;
        }
    }
}
