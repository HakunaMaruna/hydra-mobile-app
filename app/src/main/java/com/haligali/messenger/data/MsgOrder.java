package com.haligali.messenger.data;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Msg;

import java.util.Comparator;
import java.util.List;

/**
 * Chronological ordering helpers for a chat thread.
 *
 * <p>Messages arrive from several sources (local send, live delivery, MAM
 * backfill), so a thread has to be kept sorted after every insert. Inserting by
 * binary search avoids re-sorting the whole thread for each incoming message;
 * MAM batches sort once at the end instead.</p>
 */
public final class MsgOrder {
    private MsgOrder() {}

    /** Sorts by timestamp, with the id as a deterministic tie-breaker. */
    public static final Comparator<Msg> CHRONOLOGICAL = (a, b) -> {
        int byTime = Long.compare(a.timestamp, b.timestamp);
        if (byTime != 0) return byTime;
        String ai = a.id == null ? "" : a.id;
        String bi = b.id == null ? "" : b.id;
        return ai.compareTo(bi);
    };

    public static void sort(@NonNull List<Msg> list) {
        list.sort(CHRONOLOGICAL);
    }

    /** Inserts {@code m} at its chronological position (O(log n) search + shift). */
    public static void insertSorted(@NonNull List<Msg> list, @NonNull Msg m) {
        int lo = 0;
        int hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (CHRONOLOGICAL.compare(list.get(mid), m) <= 0) lo = mid + 1;
            else hi = mid;
        }
        list.add(lo, m);
    }
}
