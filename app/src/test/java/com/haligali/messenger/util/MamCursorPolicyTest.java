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

    // ---- Edge cases from real XmppManager.syncMam logic ----

    @Test
    public void normalizeSince_negativeStoredCursor_staysNegativeButDoesNotJumpToFuture() {
        // Реальная логика: prefs могли содержать мусор. normalizeSince не чинит отрицательное
        // значение, но и не двигает курсор в будущее; дальнейший overlapStart вернёт 0.
        long now = 10_000L;
        assertEquals(-5L, MamCursorPolicy.normalizeSince(-5L, now));
        assertEquals(0L, MamCursorPolicy.normalizeSince(0L, now));
        assertEquals(0L, MamCursorPolicy.overlapStart(MamCursorPolicy.normalizeSince(-5L, now)));
    }

    @Test
    public void gapWindowValidity_realDropBranch_onlyWhenActiveGapIsInverted() {
        // XmppManager: invalid только если gapUntil > 0 && gapSince >= gapUntil.
        // При gapUntil <= 0 окна нет (валидно, нечего дропать), даже если gapSince странный.
        assertTrue("no active gap", MamCursorPolicy.isGapWindowValid(999L, 0L));
        assertTrue("no active gap negative", MamCursorPolicy.isGapWindowValid(999L, -1L));
        assertFalse("inverted active gap", MamCursorPolicy.isGapWindowValid(500L, 100L));
        assertFalse("equal bounds active gap", MamCursorPolicy.isGapWindowValid(500L, 500L));
    }

    @Test
    public void queryStartFrom_gapModeUsesGapSinceEvenWhenZero() {
        // Реальный gap-mode: верхняя граница задана, нижняя может быть 0 (начало архива).
        long since = 50_000L;
        assertEquals(0L, MamCursorPolicy.queryStartFrom(true, 0L, since));
        assertEquals(123L, MamCursorPolicy.queryStartFrom(true, 123L, since));
        // Tail-mode при since==0 не ставит lower bound (иначе Smack получит отрицательный/нулевой смысл).
        assertEquals(0L, MamCursorPolicy.queryStartFrom(false, 123L, 0L));
    }

    @Test
    public void clampMaxTs_unknownOrNegativeTimestamp_isNotPushedForward() {
        long now = 1_000_000L;
        // maxTs==0 означает "не видели валидных stamp" — не превращаем в now.
        assertEquals(0L, MamCursorPolicy.clampMaxTs(0L, now));
        assertEquals(-1L, MamCursorPolicy.clampMaxTs(-1L, now));
        // Ровно на границе допуска (now + tolerance) оставляем как есть.
        assertEquals(now + MamCursorPolicy.FUTURE_SKEW_TOLERANCE_MS,
                MamCursorPolicy.clampMaxTs(now + MamCursorPolicy.FUTURE_SKEW_TOLERANCE_MS, now));
    }

    @Test
    public void resolveGapAfterSync_negativeOldestFetchedTs_treatedAsNoChange() {
        // Защита как в коде: oldestFetchedTs <= 0 => не мутировать gap state.
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(false, -100L, 100L, 5000L);
        assertFalse(r.getClearGap());
        assertNull(r.getNewGapUntilMs());
        assertFalse(r.getResetGapChain());
    }

    @Test
    public void resolveGapAfterSync_boundaryForcesProgressByMinusOne() {
        // oldestFetchedTs+1000 == gapUntil => newUntil форсируется в gapUntil-1 (прогресс обязателен).
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(false, 4000L, 100L, 5000L);
        assertEquals(Long.valueOf(4999L), r.getNewGapUntilMs());
        assertFalse(r.getClearGap());
        assertTrue(r.getResetGapChain());
    }

    @Test
    public void resolveGapAfterSync_oldestAtGapSince_clearsStuckWindow() {
        // Если форсированный bound не двигает окно вперёд (newUntil <= gapSince), окно чистится.
        MamCursorPolicy.GapResolution r = MamCursorPolicy.resolveGapAfterSync(false, 100L, 1100L, 2000L);
        // newUntil = 1100 >= gapUntil? no (2000), so newUntil stays 1100; 1100 > gapSince(1100)? no => clear.
        assertTrue(r.getClearGap());
        assertNull(r.getNewGapUntilMs());
        assertTrue(r.getResetGapChain());
    }

    @Test
    public void resolveTailAfterSync_incompleteFromZeroCursor_opensGapFromZero() {
        // Реальный кейс: первый sync (since==0/startFrom==0), страница неполная.
        // Код открывает gap [0, oldestFetchedTs+1000], чтобы добрать более старую часть.
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                false, 500L, 0L, 700L, 0L);
        assertEquals(Long.valueOf(0L), r.getSetGapSinceMs());
        assertEquals(Long.valueOf(1500L), r.getSetGapUntilMs());
        assertEquals(Long.valueOf(700L), r.getAdvanceSinceToMs());
    }

    @Test
    public void resolveTailAfterSync_completeWithZeroMaxTs_doesNotAdvanceCursor() {
        // maxTs==0 (ничего валидного не распарсили) не должен сдвигать существующий курсор назад/в 0.
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                true, 0L, 1000L, 0L, 5000L);
        assertNull(r.getSetGapSinceMs());
        assertNull(r.getSetGapUntilMs());
        assertNull("cursor must not regress to 0", r.getAdvanceSinceToMs());
    }

    @Test
    public void resolveTailAfterSync_maxTsOlderThanCurrent_doesNotRegressCursor() {
        // Даже после clamp maxTs может быть <= currentSince; курсор не откатываем.
        MamCursorPolicy.TailResolution r = MamCursorPolicy.resolveTailAfterSync(
                true, 100L, 200L, 3000L, 5000L);
        assertNull(r.getAdvanceSinceToMs());
    }

    @Test
    public void shouldChainGap_respectsCustomMaxAndNoGapMeansReset() {
        // Граница maxChain настраиваемая (дефолт 5), отрицательный gapUntil трактуем как "нет gap".
        assertTrue(MamCursorPolicy.shouldChainGap(2, 100L, false, 3));
        assertFalse(MamCursorPolicy.shouldChainGap(3, 100L, false, 3));
        assertFalse(MamCursorPolicy.shouldChainGap(0, -1L, false));

        assertTrue(MamCursorPolicy.shouldResetGapChainWhenNoGap(-10L));
        assertFalse(MamCursorPolicy.shouldResetGapChainWhenNoGap(10L));
    }
}
