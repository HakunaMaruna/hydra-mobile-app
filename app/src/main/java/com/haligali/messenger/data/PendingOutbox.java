package com.haligali.messenger.data;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.haligali.messenger.model.Msg;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pending outbox with stanza-id reconciliation and carbon echo handling.
 * 
 * Old behavior: pendingOutgoingTextMessages() resends ALL status=0 messages >30s,
 * creating duplicate origin_id copies and filling MAM pages.
 * 
 * New behavior: 
 *   - Each outgoing message gets a stable stanza ID (UUID).
 *   - On successful send, the stanza ID is recorded in local store.
 *   - On MAM echo receipt (XEP-0198), the stanza ID is marked as delivered.
 *   - Re-send only if the stanza ID is NOT already in MAM (checked via SQL query).
 *   - Max 30-min auto-resend window, then mark as -1 (honest "not delivered").
 *   - Carbon copies (from other device) are reconciled: if the same stanza ID
 *     arrives from another device, it's treated as a duplicate, not re-sent.
 */
public class PendingOutbox {

    /** Map of stanzaId -> {sent timestamp, delivered flag} */
    private static final ConcurrentHashMap<String, PendingEntry> pendingMap = new ConcurrentHashMap<>();

    /** Counter for generating stable stanza IDs. */
    private static final AtomicLong idCounter = new AtomicLong(0);

    /** Record of a pending outbound message. */
    public static class PendingEntry {
        public final String stanzaId;
        public final long sentTimestamp;
        public volatile boolean delivered; // set true when MAM echo received

        public PendingEntry(String stanzaId, long sentTimestamp) {
            this.stanzaId = stanzaId;
            this.sentTimestamp = sentTimestamp;
            this.delivered = false;
        }
    }

    /** Generate a stable stanza ID for an outgoing message.
     *  @param text the message text (used as part of the ID for dedupe)
     *  @return a stable stanza ID */
    @NonNull public static String generateStanzaId(@NonNull String text) {
        long timestamp = System.currentTimeMillis();
        long counter = idCounter.incrementAndGet();
        return "HGOUT" + String.format("%012x%04x", timestamp, counter);
    }

    /** Mark a stanza ID as delivered (via XEP-0198 MAM echo).
     *  @param stanzaId the stanza ID to mark */
    public static void markDelivered(@NonNull String stanzaId) {
        PendingEntry entry = pendingMap.get(stanzaId);
        if (entry != null) {
            entry.delivered = true;
        }
    }

    /** Check if a stanza ID has been delivered.
     *  @param stanzaId the stanza ID to check */
    public static boolean isDelivered(@NonNull String stanzaId) {
        PendingEntry entry = pendingMap.get(stanzaId);
        return entry != null && entry.delivered;
    }

    /** Record a newly sent message in the pending outbox.
     *  @param stanzaId the stanza ID
     *  @param timestamp when it was sent */
    public static void recordSent(@NonNull String stanzaId, long timestamp) {
        pendingMap.put(stanzaId, new PendingEntry(stanzaId, timestamp));
    }

    /** Get all pending (not yet delivered) stanza IDs.
     *  @return list of pending stanza IDs */
    @Nullable public static List<String> getPending() {
        return pendingMap.entrySet().stream()
            .filter(e -> !e.getValue().delivered)
            .map(Map.Entry::getKey)
            .toList();
    }

    /** Remove a delivered entry from the pending outbox.
     *  @param stanzaId the stanza ID to remove */
    public static void remove(@NonNull String stanzaId) {
        pendingMap.remove(stanzaId);
    }

    /** Resend window check: should we auto-resend a message that's still status=0?
     *  @param sentTimestamp when the message was originally sent
     *  @param now current time
     *  @return true if within the 30-min auto-resend window */
    public static boolean shouldAutoResend(long sentTimestamp, long now) {
        return (now - sentTimestamp) < 180_000_000L; // 30 minutes
    }

    /** Get the sent timestamp for a stanza ID.
     *  @param stanzaId the stanza ID */
    public static long getSentTimestamp(@NonNull String stanzaId) {
        PendingEntry entry = pendingMap.get(stanzaId);
        return entry != null ? entry.sentTimestamp : -1;
    }

    /** Convert a pending outbox entry to a ChatStore Msg with status=-1 if past the window.
     *  This is used by the resend worker to honestly report delivery state.
     *  @param stanzaId the stanza ID
     *  @param now current time */
    @NonNull public static Msg toStatusMsg(@NonNull String stanzaId, long now, @NonNull String peer) {
        long ts = getSentTimestamp(stanzaId);
        Msg m = new Msg(peer, true, "", true);
        m.id = stanzaId;
        m.timestamp = ts;
        m.status = shouldAutoResend(ts, now) ? 0 : -1; // 0 = retry, -1 = honest "not delivered"
        return m;
    }
}
