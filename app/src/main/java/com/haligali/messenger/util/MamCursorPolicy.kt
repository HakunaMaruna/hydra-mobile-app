package com.haligali.messenger.util

/**
 * Pure policy for MAM cursor/gap decisions (P2-X5).
 *
 * Why: XmppManager.syncMam mixes network paging with cursor/gap state transitions.
 * These rules are extracted 1:1 so they can be unit-tested without Smack/Android.
 * No behavior changes: only decisions that are explicitly visible in XmppManager.
 */
object MamCursorPolicy {

    /** Tail sync overlap to cover second-precision stamps and small clock skew. */
    const val OVERLAP_MS: Long = 2L * 60L * 1000L

    /** Bound for chained gap-window rounds from one sync (anti-loop guard). */
    const val MAX_GAP_CHAIN: Int = 5

    /** Global MAM sync throttle window. */
    const val GLOBAL_SYNC_THROTTLE_MS: Long = 3000L

    /** Max tolerated future skew for cursor/maxTs clamping. */
    const val FUTURE_SKEW_TOLERANCE_MS: Long = 60_000L

    /**
     * Clock-skewed stamp must never push sync cursor into the future.
     * Mirrors: `since = Math.min(prefs.getLong("mam_since", 0L), nowMs)`.
     */
    @JvmStatic
    fun normalizeSince(rawSinceMs: Long, nowMs: Long): Long = minOf(rawSinceMs, nowMs)

    /**
     * Tail-sync lower bound with overlap; zero means "no lower bound".
     * Mirrors: `since > 0L ? Math.max(0L, since - 2 * 60 * 1000L) : 0L`.
     */
    @JvmStatic
    @JvmOverloads
    fun overlapStart(sinceMs: Long, overlapMs: Long = OVERLAP_MS): Long {
        return if (sinceMs > 0L) maxOf(0L, sinceMs - overlapMs) else 0L
    }

    /**
     * Invalid persisted gap window is dropped (start >= end breaks Smack query).
     * Mirrors: `gapUntil > 0L && gapUntil <= gapSince` => invalid.
     */
    @JvmStatic
    fun isGapWindowValid(gapSinceMs: Long, gapUntilMs: Long): Boolean {
        return !(gapUntilMs > 0L && gapUntilMs <= gapSinceMs)
    }

    /** Gap mode is active only when a positive upper bound exists. */
    @JvmStatic
    fun isGapMode(gapUntilMs: Long): Boolean = gapUntilMs > 0L

    /**
     * Query range start: gap window uses gapSince, tail uses overlap from cursor.
     */
    @JvmStatic
    @JvmOverloads
    fun queryStartFrom(
        gapMode: Boolean,
        gapSinceMs: Long,
        sinceMs: Long,
        overlapMs: Long = OVERLAP_MS
    ): Long {
        return if (gapMode) gapSinceMs else overlapStart(sinceMs, overlapMs)
    }

    /**
     * Guard against future-dated archived timestamps moving cursor into future.
     * Mirrors: `if (maxTs > nowMs + 60_000L) maxTs = nowMs`.
     */
    @JvmStatic
    @JvmOverloads
    fun clampMaxTs(maxTs: Long, nowMs: Long, toleranceMs: Long = FUTURE_SKEW_TOLERANCE_MS): Long {
        return if (maxTs > nowMs + toleranceMs) nowMs else maxTs
    }

    /** Mirrors global sync throttle: `now - lastMamSync < 3000`. */
    @JvmStatic
    @JvmOverloads
    fun shouldThrottleGlobalSync(
        nowMs: Long,
        lastMamSyncMs: Long,
        intervalMs: Long = GLOBAL_SYNC_THROTTLE_MS
    ): Boolean {
        return nowMs - lastMamSyncMs < intervalMs
    }

    /**
     * Result of gap-window resolution after a gap-mode page.
     *
     * Fields are nullable/flags so caller can apply only explicit state changes
     * (prefs edits / chain reset) exactly as legacy code did.
     */
    data class GapResolution(
        /** Remove mam_gap_until and mam_gap_since. */
        val clearGap: Boolean = false,
        /** When set, persist mam_gap_until to this value (progress within gap). */
        val newGapUntilMs: Long? = null,
        /** Whether mamGapChain must be reset to 0. */
        val resetGapChain: Boolean = false
    )

    /**
     * Resolve gap-window state after a gap-mode MAM query.
     *
     * Only valid when [gapMode] is true. Legacy behavior:
     * - complete => clear gap + reset chain
     * - incomplete + oldestFetchedTs>0 => shrink upper bound (+1s, force progress),
     *   reset chain on progress; else clear gap + reset chain
     * - incomplete + oldestFetchedTs<=0 => no state change
     */
    @JvmStatic
    fun resolveGapAfterSync(
        mamComplete: Boolean,
        oldestFetchedTs: Long,
        gapSinceMs: Long,
        gapUntilMs: Long
    ): GapResolution {
        if (mamComplete) {
            return GapResolution(clearGap = true, resetGapChain = true)
        }
        if (oldestFetchedTs <= 0L) {
            // Legacy code does not mutate gap state in this branch.
            return GapResolution()
        }
        // Shrink window from top (+1s: second-precision stamps can share oldest stamp).
        var newUntil = oldestFetchedTs + 1000L
        if (newUntil >= gapUntilMs) newUntil = gapUntilMs - 1L
        return if (newUntil > gapSinceMs) {
            // Progress made: advance bound and reset chain so chaining can continue.
            GapResolution(newGapUntilMs = newUntil, resetGapChain = true)
        } else {
            GapResolution(clearGap = true, resetGapChain = true)
        }
    }

    /**
     * Result of tail-mode cursor/gap updates after sync.
     *
     * Tail mode may both open a gap window (when incomplete) and advance mam_since.
     */
    data class TailResolution(
        /** Open/replace gap window lower bound (mam_gap_since). */
        val setGapSinceMs: Long? = null,
        /** Open/replace gap window upper bound (mam_gap_until). */
        val setGapUntilMs: Long? = null,
        /** Advance mam_since cursor to this value when present. */
        val advanceSinceToMs: Long? = null
    )

    /**
     * Resolve tail-mode state after a non-gap MAM query.
     *
     * Mirrors legacy:
     * - if incomplete and oldestFetchedTs>0: remember unfetched older window
     *   [startFrom, oldestFetchedTs+1000]
     * - if maxTs > currentSinceMs: advance cursor to maxTs
     */
    @JvmStatic
    fun resolveTailAfterSync(
        mamComplete: Boolean,
        oldestFetchedTs: Long,
        startFrom: Long,
        maxTs: Long,
        currentSinceMs: Long
    ): TailResolution {
        val setGapSince = if (!mamComplete && oldestFetchedTs > 0L) startFrom else null
        val setGapUntil = if (!mamComplete && oldestFetchedTs > 0L) oldestFetchedTs + 1000L else null
        val advanceSince = if (maxTs > currentSinceMs) maxTs else null
        return TailResolution(
            setGapSinceMs = setGapSince,
            setGapUntilMs = setGapUntil,
            advanceSinceToMs = advanceSince
        )
    }

    /**
     * Whether to chain another gap round immediately.
     * Mirrors: `gapUntil > 0L && !ext.isEmpty() && mamGapChain < 5`.
     */
    @JvmStatic
    @JvmOverloads
    fun shouldChainGap(
        mamGapChain: Int,
        gapUntilMs: Long,
        pageEmpty: Boolean,
        maxChain: Int = MAX_GAP_CHAIN
    ): Boolean {
        return gapUntilMs > 0L && !pageEmpty && mamGapChain < maxChain
    }

    /** Chain counter increment used only on the chaining branch. */
    @JvmStatic
    fun nextGapChain(mamGapChain: Int): Int = mamGapChain + 1

    /**
     * Chain is reset when gap is absent after sync (legacy `else if (gap_until <= 0L)`).
     * Caller decides based on persisted/current gapUntil.
     */
    @JvmStatic
    fun shouldResetGapChainWhenNoGap(gapUntilMs: Long): Boolean = gapUntilMs <= 0L

    /**
     * Fresh resync from scratch resets cursor/gap/chain.
     * Represented as data for tests/docs; caller still owns prefs writes.
     */
    @JvmStatic
    fun resyncFromScratchState(): ResyncState = ResyncState(
        sinceMs = 0L,
        clearGap = true,
        gapChain = 0
    )

    data class ResyncState(
        val sinceMs: Long,
        val clearGap: Boolean,
        val gapChain: Int
    )
}
