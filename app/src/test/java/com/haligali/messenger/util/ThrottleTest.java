package com.haligali.messenger.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Client-side rate limit for bot previews (one request per bot per 10 s).
 *
 * <p>The interval is checked with an explicit clock: a test that had to sleep
 * ten seconds per case would not be run, and an untested limit is the same as
 * no limit.</p>
 */
public class ThrottleTest {

    private static final long TEN_SECONDS = 10_000L;

    @Test public void firstAttemptPassesAndImmediateRetryFails() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("alice@localhost:echo_bot", 1_000L));
        assertFalse(t.tryAcquire("alice@localhost:echo_bot", 1_000L));
        assertFalse(t.tryAcquire("alice@localhost:echo_bot", 1_000L + TEN_SECONDS - 1));
    }

    @Test public void attemptPassesAgainAfterTheInterval() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("k", 0L));
        assertTrue(t.tryAcquire("k", TEN_SECONDS));
    }

    @Test public void keysAreIndependent() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("bot_a", 0L));
        // A second bot in the same chat is a separate request, not a repeat.
        assertTrue(t.tryAcquire("bot_b", 0L));
        assertFalse(t.tryAcquire("bot_a", 1L));
    }

    @Test public void perUserKeysDoNotShareTheLimit() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("alice:echo_bot", 0L));
        // Same bot seen by a different account is a separate cache entry.
        assertTrue(t.tryAcquire("bob:echo_bot", 0L));
    }

    @Test public void isThrottledMatchesTryAcquire() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertFalse(t.isThrottled("k", 0L));
        assertTrue(t.tryAcquire("k", 0L));
        assertTrue(t.isThrottled("k", 5_000L));
        assertFalse(t.isThrottled("k", 10_000L));
    }

    @Test public void nullKeyIsNeverThrottled() {
        Throttle t = new Throttle(TEN_SECONDS);
        // An unidentifiable key means "do not coordinate", same as the ledger.
        assertTrue(t.tryAcquire(null, 0L));
        assertTrue(t.tryAcquire(null, 0L));
        assertFalse(t.isThrottled(null, 0L));
    }

    @Test public void zeroIntervalAlwaysPasses() {
        Throttle t = new Throttle(0L);
        assertTrue(t.tryAcquire("k", 7L));
        assertTrue(t.tryAcquire("k", 7L));
    }

    @Test public void clearByPrefixKeepsOtherUsers() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("alice:bot", 0L));
        assertTrue(t.tryAcquire("bob:bot", 0L));
        t.clear("alice:");
        assertTrue("alice's limit is reset on logout", t.tryAcquire("alice:bot", 1L));
        assertFalse("another account's limit is untouched", t.tryAcquire("bob:bot", 1L));
    }

    @Test public void clearAllResetsEverything() {
        Throttle t = new Throttle(TEN_SECONDS);
        assertTrue(t.tryAcquire("k", 0L));
        t.clear(null);
        assertTrue(t.tryAcquire("k", 1L));
    }

    @Test public void intervalIsExposedForTheCaller() {
        assertEquals(TEN_SECONDS, new Throttle(TEN_SECONDS).intervalMs());
        // Negative intervals collapse to "no limit" instead of throttling forever.
        assertEquals(0L, new Throttle(-5L).intervalMs());
    }
}
