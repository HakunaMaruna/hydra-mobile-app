package com.haligali.messenger.data;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Pure rules for server room events (remediation 4.2.4).
 *
 * <p>No Android types here, so the staleness and counter rules are checked by
 * the plain JUnit build. {@link RoomStatusStore} keeps the state and calls
 * these methods.
 */
public final class RoomEventRules {

    private RoomEventRules() {}

    /**
     * True when an event must be applied. An incoming event without a
     * timestamp cannot be compared, so it is applied. An event with a
     * timestamp older than, or equal to, the stored one is a replay and is
     * dropped.
     */
    public static boolean isNewer(long incomingTs, long storedTs) {
        if (incomingTs <= 0L) return true;
        return incomingTs > storedTs;
    }

    /** Lower-case event name, or an empty string for null. */
    @NonNull public static String normalizeOp(@Nullable String op) {
        if (op == null) return "";
        return op.trim().toLowerCase(Locale.ROOT);
    }

    /** Count after a join. -1 means "count unknown". */
    public static int joined(int current) {
        return current < 0 ? -1 : current + 1;
    }

    /** Count after a leave, never below zero. -1 means "count unknown". */
    public static int left(int current) {
        if (current < 0) return -1;
        return current == 0 ? 0 : current - 1;
    }

    /** True when the server sent a usable participant count. */
    public static boolean isKnownCount(int count) {
        return count >= 0;
    }

    /**
     * Count to store after an event: the server count wins when present,
     * otherwise the local count moves by one.
     */
    public static int countAfterJoin(int current, int serverCount) {
        return isKnownCount(serverCount) ? serverCount : joined(current);
    }

    /** Same as {@link #countAfterJoin} for a leave event. */
    public static int countAfterLeave(int current, int serverCount) {
        return isKnownCount(serverCount) ? serverCount : left(current);
    }
}
