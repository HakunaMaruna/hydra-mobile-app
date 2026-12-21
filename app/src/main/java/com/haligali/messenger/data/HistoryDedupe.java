package com.haligali.messenger.data;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Msg;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hash-based duplicate detection for a chronologically sorted thread.
 *
 * <p>The previous implementation compared every message with every kept message
 * (O(n^2)), which made cold start slow on large histories. This variant keeps
 * small per-text/per-media buckets instead, matching the same rules:</p>
 * <ul>
 *     <li>same non-empty stanza id;</li>
 *     <li>same direction and same media URL, when the stanza id is missing;</li>
 *     <li>same direction, same text and timestamps within {@link #TEXT_WINDOW_MS}.</li>
 * </ul>
 */
public final class HistoryDedupe {
    /**
     * Only collapse true duplicates that lost their stanza id. Real repeated messages
     * (same text, different sends) must survive.
     */
    public static final long TEXT_WINDOW_MS = 90 * 1000L;

    private HistoryDedupe() {}

    /** @return messages that repeat an earlier message in the sorted list. */
    @NonNull public static List<Msg> duplicates(@NonNull List<Msg> sorted) {
        List<Msg> dups = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> mediaKeys = new HashSet<>();
        Map<String, List<Long>> textTimes = new HashMap<>();
        for (Msg m : sorted) {
            boolean dup = false;
            boolean hasId = m.id != null && !m.id.isEmpty();
            if (hasId && !ids.add(m.id)) dup = true;
            if (!dup && !hasId && m.mediaUrl != null && !m.mediaUrl.isEmpty()) {
                if (!mediaKeys.add(directionKey(m) + m.mediaUrl)) dup = true;
            }
            // Text fallback is ONLY for messages without stable stanza IDs.
            // Messages with different IDs are distinct even if text repeats.
            if (!dup && !hasId && m.text != null && !m.text.isEmpty()) {
                String key = directionKey(m) + m.text;
                List<Long> times = textTimes.get(key);
                if (times == null) {
                    times = new ArrayList<>();
                    textTimes.put(key, times);
                }
                // Timestamps are ascending: forget entries outside the window.
                while (!times.isEmpty() && m.timestamp - times.get(0) >= TEXT_WINDOW_MS) {
                    times.remove(0);
                }
                if (!times.isEmpty()) dup = true;
                else times.add(m.timestamp);
            }
            if (dup) dups.add(m);
        }
        return dups;
    }

    private static String directionKey(Msg m) {
        return m.outgoing ? "1\u0000" : "0\u0000";
    }
}
