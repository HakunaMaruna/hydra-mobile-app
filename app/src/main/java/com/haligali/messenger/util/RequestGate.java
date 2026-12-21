package com.haligali.messenger.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Shared limit on how many catalog requests one device may run at once.
 *
 * <p>Four screens ({@code ChatsActivity}, the channel catalog, global search and
 * the bot list) plus the XMPP manager all fetch the same panel endpoints on
 * their own threads. Nothing coordinated them, so opening a channel list while
 * a background repair was running meant two identical GETs, and a fast tap
 * through several screens could stack more. The panel rate-limits per IP, so
 * the extra requests only bought 429s.</p>
 *
 * <p>Two rules are enforced:</p>
 * <ul>
 *   <li>at most {@code maxConcurrent} requests in flight from this device;</li>
 *   <li>at most one request per key, so a second caller waiting on the same
 *       URL just uses what it already has instead of duplicating the call.</li>
 * </ul>
 *
 * <p>Pure Java with no Android dependency so the rule is unit-tested on the
 * JVM.</p>
 */
public final class RequestGate {

    /** The one gate every catalog fetch goes through. */
    public static final RequestGate PANEL = new RequestGate(2);

    private final Semaphore permits;
    private final ConcurrentHashMap<String, Boolean> inFlight = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong rejectedInFlight = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong rejectedLimit = new java.util.concurrent.atomic.AtomicLong();

    public RequestGate(int maxConcurrent) {
        this.permits = new Semaphore(Math.max(1, maxConcurrent), true);
    }

    /**
     * Reserve the right to run {@code key}.
     *
     * @return true when the caller now owns the key and must call {@link #end}
     */
    public boolean tryBegin(@Nullable String key) {
        if (key == null) return false;
        if (inFlight.putIfAbsent(key, Boolean.TRUE) != null) {
            long hits = rejectedInFlight.incrementAndGet();
            DiagLog.w("RATE_LIMIT", "request deduped key=" + key + " inFlightHits=" + hits);
            return false;
        }
        if (!permits.tryAcquire()) {
            inFlight.remove(key);
            long hits = rejectedLimit.incrementAndGet();
            DiagLog.w("RATE_LIMIT", "request limited key=" + key + " limitHits=" + hits
                    + " available=" + permits.availablePermits());
            return false;
        }
        return true;
    }

    /** Release a reservation taken by a successful {@link #tryBegin}. */
    public void end(@Nullable String key) {
        if (key == null) return;
        if (inFlight.remove(key) != null) permits.release();
    }

    /**
     * Wait up to {@code waitMs} for one of the device-wide permits, without
     * any per-key deduplication.
     *
     * <p>Use this when the caller cannot work with an empty answer: a search
     * tab with no bots is worse than a request that waited two seconds behind
     * the catalog screen.</p>
     *
     * @return true when the caller must call {@link #release()}
     */
    public boolean acquire(long waitMs) {
        try {
            return permits.tryAcquire(Math.max(0L, waitMs), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Release a permit taken by {@link #acquire(long)}. */
    public void release() {
        permits.release();
    }

    /** True while another caller is already loading this key. */
    public boolean isInFlight(@Nullable String key) {
        return key != null && inFlight.containsKey(key);
    }

    /** Free permits, for diagnostics and tests. */
    public int available() {
        return permits.availablePermits();
    }

    /**
     * Run {@code task} under the gate, or return {@code fallback} when the key
     * is busy or the device is already at its limit.
     */
    @NonNull public <T> T call(@NonNull String key, @NonNull Callable<T> task, @NonNull T fallback) {
        if (!tryBegin(key)) return fallback;
        try {
            return task.call();
        } catch (Exception e) {
            DiagLog.w("GATE", key + " failed: " + e);
            return fallback;
        } finally {
            end(key);
        }
    }
}
