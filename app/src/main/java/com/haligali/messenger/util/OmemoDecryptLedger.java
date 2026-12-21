package com.haligali.messenger.util;

import androidx.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Remembers which OMEMO stanzas have already been decrypted.
 *
 * <p>An OMEMO message key is single-use: a ciphertext can be decrypted exactly
 * once, ever. The same stanza still reaches the app more than once &mdash; a
 * live delivery and a carbon copy, a MAM replay of a message that was already
 * read, or Smack's own OMEMO listener racing the app's fallback handler. Every
 * attempt after the first must fail, and Smack reports that as
 * {@code CryptoFailedException: Transported key could not be decrypted, since
 * no suitable message key was provided} &mdash; text that reads like "the
 * sender did not address our device", which it does not mean: the very same
 * message lists our device id among the recipients.</p>
 *
 * <p>Two rules follow, and both matter:</p>
 * <ul>
 *   <li>Only one thread may decrypt a given stanza. {@link #begin(String)}
 *       claims it, closing the race between Smack's listener thread and the
 *       app's message handler, where both would decrypt and one would always
 *       fail.</li>
 *   <li>Only a <b>successful</b> decryption is remembered. A failed attempt does
 *       not consume the key, so the stanza stays retryable &mdash; that is what
 *       lets an unreadable message be healed once the session is repaired.</li>
 * </ul>
 *
 * <p>Pure Java (no Android, no Smack) so the rule is unit-testable.</p>
 */
public final class OmemoDecryptLedger {

    /** How many stanza ids to remember before the oldest entries are dropped. */
    static final int DEFAULT_CAPACITY = 512;

    /** Ciphertext decrypted and its plaintext handed to the app. */
    private static final Boolean DELIVERED = Boolean.TRUE;
    /** Ciphertext decrypted but deliberately not shown (key transport, trust). */
    private static final Boolean CONSUMED = Boolean.FALSE;

    private final int capacity;
    /** Insertion-ordered so trimming drops the oldest ids, not arbitrary ones. */
    private final LinkedHashMap<String, Boolean> spent;

    public OmemoDecryptLedger() {
        this(DEFAULT_CAPACITY);
    }

    public OmemoDecryptLedger(int capacity) {
        this.capacity = Math.max(1, capacity);
        this.spent = new LinkedHashMap<String, Boolean>(64, 0.75f, false) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > OmemoDecryptLedger.this.capacity;
            }
        };
    }

    /**
     * Ledger key for a stanza, or {@code null} when it cannot be identified (no
     * stanza id, or no sender). Callers treat {@code null} as "no memory", which
     * is the previous behaviour and never loses a message.
     */
    @Nullable public static String key(@Nullable String senderBare, @Nullable String stanzaId) {
        if (senderBare == null || senderBare.isEmpty()) return null;
        if (stanzaId == null || stanzaId.isEmpty()) return null;
        return senderBare.toLowerCase(Locale.ROOT) + '|' + stanzaId;
    }

    /**
     * Try to take ownership of decrypting this stanza.
     *
     * @return true when the caller must decrypt; false when the ciphertext was
     *         already decrypted or another thread is decrypting it right now, in
     *         which case the caller must neither decrypt nor report a failure.
     */
    public boolean begin(@Nullable String key) {
        if (key == null) return true; // unidentifiable: nothing to coordinate on
        synchronized (spent) {
            if (spent.containsKey(key)) return false;
            spent.put(key, null); // null = in flight
            return true;
        }
    }

    /**
     * What a previous attempt achieved: {@code TRUE} plaintext delivered,
     * {@code FALSE} decrypted but deliberately not shown, {@code null} not
     * decrypted yet (or still in flight, or the last attempt failed).
     */
    @Nullable public Boolean outcome(@Nullable String key) {
        if (key == null) return null;
        synchronized (spent) {
            return spent.get(key);
        }
    }

    /** The ciphertext was decrypted and the plaintext was passed to the app. */
    public void endDelivered(@Nullable String key) {
        if (key == null) return;
        synchronized (spent) {
            spent.put(key, DELIVERED);
        }
    }

    /**
     * The ciphertext was decrypted but nothing is shown to the user: a key
     * transport message (session setup only), an empty body, or a sender the
     * trust policy rejected. The key is gone either way, so a retry is pointless.
     *
     * <p>Never downgrades a recorded delivery: for a carbon copy of a message
     * that already arrived live, the delivered outcome is the true one.</p>
     */
    public void endConsumed(@Nullable String key) {
        if (key == null) return;
        synchronized (spent) {
            if (DELIVERED.equals(spent.get(key))) return;
            spent.put(key, CONSUMED);
        }
    }

    /**
     * The attempt failed, so the message key was not consumed. Release the claim
     * to keep the stanza retryable after a session repair or key exchange.
     */
    public void endFailed(@Nullable String key) {
        if (key == null) return;
        synchronized (spent) {
            if (DELIVERED.equals(spent.get(key)) || CONSUMED.equals(spent.get(key))) return;
            spent.remove(key);
        }
    }

    /** Number of remembered stanzas (for diagnostics and tests). */
    public int size() {
        synchronized (spent) {
            return spent.size();
        }
    }

    /** Forget everything; used when the account or the OMEMO store is rebuilt. */
    public void clear() {
        synchronized (spent) {
            spent.clear();
        }
    }
}
