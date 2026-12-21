package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-key minimum interval between attempts.
 *
 * <p>Used by the preview loaders so a list of ten bots does not fire ten
 * requests for the same bot, and so a retry loop cannot turn one missing bot
 * into a request per frame. Pure Java with an injectable clock, so the rule is
 * unit-testable without waiting ten seconds.</p>
 */
public final class Throttle {

    private final long intervalMs;
    private final ConcurrentHashMap<String, Long> lastAt = new ConcurrentHashMap<>();

    public Throttle(long intervalMs) {
        this.intervalMs = Math.max(0L, intervalMs);
    }

    /**
     * Record an attempt for {@code key}.
     *
     * @return true when the caller may proceed, false when the previous attempt
     *         is younger than the interval
     */
    public boolean tryAcquire(@NonNull String key) {
        return tryAcquire(key, System.currentTimeMillis());
    }

    /** Same as {@link #tryAcquire(String)} with an explicit clock. */
    public boolean tryAcquire(@Nullable String key, long now) {
        if (key == null) return true;
        Long prev = lastAt.putIfAbsent(key, now);
        if (prev == null) return true;
        if (now - prev < intervalMs) return false;
        // replace() instead of put() so concurrent callers cannot both win:
        // only the one that observes the old value moves it forward.
        return lastAt.replace(key, prev, now);
    }

    /** True when the key was attempted less than the interval ago. */
    public boolean isThrottled(@Nullable String key, long now) {
        if (key == null) return false;
        Long prev = lastAt.get(key);
        return prev != null && now - prev < intervalMs;
    }

    /** Drop all keys, or only those with the given prefix when non-null. */
    public void clear(@Nullable String prefix) {
        if (prefix == null) {
            lastAt.clear();
        } else {
            lastAt.keySet().removeIf(k -> k != null && k.startsWith(prefix));
        }
    }

    public long intervalMs() {
        return intervalMs;
    }
}
