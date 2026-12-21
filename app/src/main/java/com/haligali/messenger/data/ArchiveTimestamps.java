package com.haligali.messenger.data;

import androidx.annotation.NonNull;

import java.util.List;

/**
 * Timestamp resolution for XEP-0313 (MAM) archive entries.
 *
 * <p>The archive normally carries a {@code <delay/>} stamp inside the
 * {@code <forwarded/>} element. Some servers omit it; Smack then reports the
 * stamp as {@code 0}. Falling back to the local clock for those entries stamps
 * days-old messages with "now", so they jump to the bottom of a chat and get
 * interleaved with freshly delivered ones. Instead they are pinned before the
 * oldest known archive time in the same page: they stay in history and never
 * masquerade as new messages.</p>
 */
public final class ArchiveTimestamps {
    private ArchiveTimestamps() {}

    /**
     * Replaces unknown (null or {@code <= 0}) timestamps with fallbacks anchored
     * to the oldest server stamp in the same batch, preserving their relative
     * order. Known timestamps are left untouched.
     *
     * <p>The fallback is anchored to the archive data and not to
     * {@code cutoff} (= time of this sync). Anchoring to the cutoff made the same
     * archived messages land in a different place after every sync, which is what
     * made history appear in a different order on each visit; the cutoff is only
     * used when the whole page carries no server stamp at all.</p>
     *
     * @param stamps archive timestamps, modified in place
     * @param cutoff instant at or before which messages count as history
     * @return the newest known timestamp, or {@code 0} when none was known
     */
    public static long fillUnknown(@NonNull List<Long> stamps, long cutoff) {
        int n = stamps.size();
        long newest = 0L;
        for (Long value : stamps) {
            long ts = value == null ? 0L : value;
            if (ts > newest) newest = ts;
        }
        // Fill each run of unknown stamps *between its known neighbours* instead of
        // pinning the whole page to one anchor. Pinning everything to "just before
        // the cutoff" made every own message whose archive copy has no <delay/> sit
        // at the very bottom of the chat, below the real newest messages.
        int i = 0;
        while (i < n) {
            Long value = stamps.get(i);
            if (value != null && value > 0L) { i++; continue; }
            int start = i;
            while (i < n) {
                Long v = stamps.get(i);
                if (v != null && v > 0L) break;
                i++;
            }
            int end = i; // exclusive
            int run = end - start;
            long prev = 0L, next = 0L;
            for (int k = start - 1; k >= 0; k--) {
                Long v = stamps.get(k);
                if (v != null && v > 0L) { prev = v; break; }
            }
            for (int k = end; k < n; k++) {
                Long v = stamps.get(k);
                if (v != null && v > 0L) { next = v; break; }
            }
            if (prev > 0L && next > prev) {
                long step = Math.max(1L, (next - prev) / (run + 1L));
                for (int k = 0; k < run; k++) stamps.set(start + k, prev + step * (k + 1L));
            } else if (prev > 0L) {
                // Trailing run: these are the newest entries of the page.
                for (int k = 0; k < run; k++) stamps.set(start + k, prev + k + 1L);
            } else if (next > 0L) {
                long base = Math.max(0L, next - run - 1L);
                for (int k = 0; k < run; k++) stamps.set(start + k, base + k);
            } else {
                // Nothing in the whole page carries a stamp: keep it as history.
                long base = Math.max(0L, Math.min(cutoff, System.currentTimeMillis()) - run - 1L);
                for (int k = 0; k < run; k++) stamps.set(start + k, base + k);
            }
        }
        return newest;
    }
}
