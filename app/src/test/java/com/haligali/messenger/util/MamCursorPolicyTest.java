package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * JVM contract tests for MamCursorPolicy (P2-X5).
 *
 * Cases mirror real branches in XmppManager.syncMam/resyncArchiveFromScratch.
 */
public class MamCursorPolicyTest {

    @Test
    public void normalizeSince_clampsClockSkewedCursorToNow() {
        assertEquals(1000L, MamCursorPolicy.normalizeSince(5000L, 1000L));
        assertEquals(1000L, MamCursorPolicy.normalizeSince(1000L, 1000L));
        assertEquals(700L, MamCursorPolicy.normalizeSince(700L, 1000L));
    }

    @Test
    public void overlapStart_usesTwoMinuteOverlapAndClampsAtZero() {
        assertEquals(0L, MamCursorPolicy.overlapStart(0L));
        assertEquals(0L, MamCursorPolicy.overlapStart(-1L));
        assertEquals(0L, MamCursorPolicy.overlapStart(60_000L)); // 1min - 2min => clamp
        long since = 10L * 60L * 1000L;
        assertEquals(since - 2L * 60L * 1000L, MamCursorPolicy.overlapStart(since));
    }

    @Test
    public void gapWindowValidity_invalidWhenUpperBoundNotAfterLowerBound() {
        assertFalse(MamCursorPolicy.isGapWindowValid(100L, 100L)); // start >= end
        assertFalse(MamCursorPolicy.isGapWindowValid(100L, 50L));
        assertTrue(MamCursorPolicy.isGapWindowValid(100L, 101L));
        // no active gap window (gapUntil<=0) is not "invalid persisted gap" branch
        assertTrue(MamCursorPolicy.isGapWindowValid(100L, 0L));
        assertTrue(MamCursorPolicy.isGapWindowValid(0L, 0L));
    }

    @Test
    public void gapModeAndQueryStartFrom_matchLegacySelection() {
        assertFalse(MamCursorPolicy.isGapMode(0L));
        assertTrue(MamCursorPolicy.isGapMode(1L));

        long since = 10L * 60L * 1000L;
        // tail mode: overlap from cursor
        assertEquals(since - MamCursorPolicy.OVERLAP_MS,
                MamCursorPolicy.queryStartFrom(false, 123L, since));
        // gap mode: exact gap lower bound
        assertEquals(123L, MamCursorPolicy.queryStartFrom(true, 123L, since));
    }

    @Test
    public void clampMaxTs_dropsFarFutureTimestamp() {
        long now = 1_000_000L;
        assertEquals(now, MamCursorPolicy.clampMaxTs(now + 61_000L, now));
        assertEquals(now + 60_000L, MamCursorPolicy.clampMaxTs(now + 60_000L, now));
        assertEquals(now - 1L, MamCursorPolicy.clampMaxTs(now - 1L, now));
    }

    @Test
    public void globalSyncThrottle_matchesThreeSecondWindow() {
        assertTrue(MamCursorPolicy.shouldThrottleGlobalSync(5000L, 3000L));  // 2s
        assertFalse(MamCursorPolicy.shouldThrottleGlobalSync(6000L, 3000L)); // 3s
        assertFalse(MamCursorPolicy.shouldThrottleGlobalSync(7000L, 3000L));
    }

    @Test
    public void resolveGapAfterSync_complete_clearsGapAndResetsChain() {
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(true, 500L, 100L, 900L);
        assertTrue(r.getClearGap());
        assertNull(r.getNewGapUntilMs());
        assertTrue(r.getResetGapChain());
    }

    @Test
    public void resolveGapAfterSync_incompleteProgress_shrinksUpperBoundAndResetsChain() {
        // oldestFetchedTs=500 => newUntil=1500 (+1s), which is < gapUntil and > gapSince
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(false, 500L, 100L, 5000L);
        assertFalse(r.getClearGap());
        assertEquals(Long.valueOf(1500L), r.getNewGapUntilMs());
        assertTrue(r.getResetGapChain());
    }

    @Test
    public void resolveGapAfterSync_incompleteNoProgress_forcesProgressOrClears() {
        // newUntil would be oldestFetchedTs+1000 = 5000 >= gapUntil(5000) => force to gapUntil-1 = 4999
        MamCursorPolicy.GapResolution forced = MamCursorPolicy.resolveGapAfterSync(false, 4000L, 100L, 5000L);
        assertEquals(Long.valueOf(4999L), forced.getNewGapUntilMs());
        assertTrue(forced.getResetGapChain());
        assertFalse(forced.getClearGap());

        // forced bound would not be > gapSince => clear gap
        MamCursorPolicy.GapResolution clear = MamCursorPolicy.resolveGapAfterSync(false, 4000L, 4999L, 5000L);
        assertTrue(clear.getClearGap());
        assertNull(clear.getNewGapUntilMs());
        assertTrue(clear.getResetGapChain());
    }

    @Test
    public void resolveGapAfterSync_incompleteWithoutOldestTs_makesNoChange() {
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(false, 0L, 100L, 5000L);
        assertFalse(r.getClearGap());
        assertNull(r.getNewGapUntilMs());
        assertFalse(r.getResetGapChain());
    }

    @Test
    public void resolveTailAfterSync_incomplete_opensGapWindowAndMayAdvanceCursor() {
        long startFrom = 1000L;
        long oldestFetched = 2000L;
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                false, oldestFetched, startFrom, 9000L, 8000L);
        assertEquals(Long.valueOf(startFrom), r.getSetGapSinceMs());
        assertEquals(Long.valueOf(oldestFetched + 1000L), r.getSetGapUntilMs());
        assertEquals(Long.valueOf(9000L), r.getAdvanceSinceToMs());
    }

    @Test
    public void resolveTailAfterSync_complete_advancesCursorOnlyWhenNewer() {
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                true, 2000L, 1000L, 9000L, 8000L);
        assertNull(r.getSetGapSinceMs());
        assertNull(r.getSetGapUntilMs());
        assertEquals(Long.valueOf(9000L), r.getAdvanceSinceToMs());

        MamCursorPolicy.TailResolution noAdvance = MamCursorPolicy.resolveTailAfterSync(
                true, 2000L, 1000L, 8000L, 8000L);
        assertNull(noAdvance.getAdvanceSinceToMs());
    }

    @Test
    public void resolveTailAfterSync_incompleteButNoOldestTs_doesNotOpenGap() {
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                false, 0L, 1000L, 500L, 400L);
        assertNull(r.getSetGapSinceMs());
        assertNull(r.getSetGapUntilMs());
        assertEquals(Long.valueOf(500L), r.getAdvanceSinceToMs());
    }

    @Test
    public void chainDecision_matchesLegacyGuards() {
        assertTrue(MamCursorPolicy.shouldChainGap(0, 100L, false));
        assertTrue(MamCursorPolicy.shouldChainGap(4, 100L, false)); // < 5
        assertFalse(MamCursorPolicy.shouldChainGap(5, 100L, false)); // limit reached
        assertFalse(MamCursorPolicy.shouldChainGap(0, 0L, false));   // no gap
        assertFalse(MamCursorPolicy.shouldChainGap(0, 100L, true));  // empty page

        assertEquals(1, MamCursorPolicy.nextGapChain(0));
        assertTrue(MamCursorPolicy.shouldResetGapChainWhenNoGap(0L));
        assertTrue(MamCursorPolicy.shouldResetGapChainWhenNoGap(-1L));
        assertFalse(MamCursorPolicy.shouldResetGapChainWhenNoGap(1L));
    }

    @Test
    public void resyncFromScratchState_resetsCursorGapAndChain() {
        MamCursorPolicy.ResyncState s = MamCursorPolicy.resyncFromScratchState();
        assertEquals(0L, s.getSinceMs());
        assertTrue(s.getClearGap());
        assertEquals(0, s.getGapChain());
    }
}
