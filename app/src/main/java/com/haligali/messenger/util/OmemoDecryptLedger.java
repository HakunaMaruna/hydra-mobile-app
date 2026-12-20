package com.haligali.messenger.util;

/**
 * Small in-memory ledger that stops a room post from being decrypted twice.
 *
 * <p>One post can arrive live and again from the archive (MAM). Its OMEMO
 * message key is single-use, so the second attempt can only fail and would
 * log a fake error. This ledger remembers the keys that were already handled.
 * It is bounded so it cannot grow without limit.</p>
 */
public final class OmemoDecryptLedger {

    private static final int MAX_ENTRIES = 512;

    /** Keys already handled (delivered or consumed). */
    private final java.util.LinkedHashMap<String, Boolean> handled =
            new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        java.util.Map.Entry<String, Boolean> eldest) {
                    return size() > MAX_ENTRIES;
                }
            };

    /** Keys that are being decrypted right now. */
    private final java.util.HashSet<String> inFlight = new java.util.HashSet<>();

    /**
     * Stable key for one room post: sender plus stanza id. Returns null when
     * the stanza has no id (no way to dedupe, so the caller proceeds).
     */
    public static String key(String sender, String stanzaId) {
        if (stanzaId == null || stanzaId.isEmpty()) return null;
        return (sender == null ? "" : sender) + "|" + stanzaId;
    }

    /**
     * Mark the key as in flight.
     *
     * @return true when the caller should decrypt; false when the post was
     *         already handled or is being handled now.
     */
    public synchronized boolean begin(String key) {
        if (key == null) return true;
        if (handled.containsKey(key) || inFlight.contains(key)) return false;
        inFlight.add(key);
        return true;
    }

    /** The post was handled without a usable body; never decrypt it again. */
    public synchronized void endConsumed(String key) {
        if (key == null) return;
        inFlight.remove(key);
        handled.put(key, Boolean.TRUE);
    }

    /** The post was decrypted and delivered; never decrypt it again. */
    public synchronized void endDelivered(String key) {
        endConsumed(key);
    }

    /** Decryption failed; allow a later retry (for example after a key request). */
    public synchronized void endFailed(String key) {
        if (key == null) return;
        inFlight.remove(key);
    }
}
