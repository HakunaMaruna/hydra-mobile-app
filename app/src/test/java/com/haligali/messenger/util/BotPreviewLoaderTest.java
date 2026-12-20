package com.haligali.messenger.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM checks for the bot preview policy: cache keying, the 24 h cache
 * TTL, the 10 s rate limit, success-code handling, the 1 MB body cap and the
 * 5 s connect timeout. No Android runtime or network is required.
 */
public class BotPreviewLoaderTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long DAY = 24L * 60L * 60L * 1000L;

    @Test public void cacheKeyIsPerUserAndCaseInsensitive() {
        assertEquals("alice:news_bot", BotPreviewLoader.cacheKey("alice", "News_Bot"));
        assertEquals("bob:news_bot", BotPreviewLoader.cacheKey("bob", "news_bot"));
        assertNotEquals(BotPreviewLoader.cacheKey("alice", "news_bot"),
                BotPreviewLoader.cacheKey("bob", "news_bot"));
        // Missing user falls back to a single anonymous bucket.
        assertEquals("anon:news_bot", BotPreviewLoader.cacheKey(null, "  news_bot "));
        assertEquals("anon:news_bot", BotPreviewLoader.cacheKey("", "news_bot"));
    }

    @Test public void cacheIsFreshFor24Hours() {
        assertTrue(BotPreviewLoader.isCacheFresh(NOW - 1_000L, NOW));
        assertTrue(BotPreviewLoader.isCacheFresh(NOW - DAY + 1L, NOW));
        assertFalse(BotPreviewLoader.isCacheFresh(NOW - DAY, NOW));
        assertFalse(BotPreviewLoader.isCacheFresh(NOW - DAY - 1L, NOW));
    }

    @Test public void requestsAreRateLimitedFor10Seconds() {
        assertTrue(BotPreviewLoader.isThrottled(NOW - 1L, NOW));
        assertTrue(BotPreviewLoader.isThrottled(NOW - 9_999L, NOW));
        assertFalse(BotPreviewLoader.isThrottled(NOW - 10_000L, NOW));
        assertFalse(BotPreviewLoader.isThrottled(NOW - 11_000L, NOW));
    }

    @Test public void only200IsSuccess() {
        assertTrue(BotPreviewLoader.isSuccessResponse(200));
        // 404 means "bot not found": the loader must fall back to a miss.
        assertFalse(BotPreviewLoader.isSuccessResponse(404));
        assertFalse(BotPreviewLoader.isSuccessResponse(500));
        assertFalse(BotPreviewLoader.isSuccessResponse(-1));
    }

    @Test public void responseBodyIsCappedAtOneMegabyte() {
        assertTrue(BotPreviewLoader.isWithinBodyLimit(0));
        assertTrue(BotPreviewLoader.isWithinBodyLimit(1_048_576));
        assertFalse(BotPreviewLoader.isWithinBodyLimit(1_048_577));
    }

    @Test public void connectTimeoutStaysFiveSeconds() {
        // REMMEDIATION 3.1.1: connect timeout must stay 5 s.
        assertEquals(5000, BotPreviewLoader.connectTimeoutMs);
        assertEquals(15000, BotPreviewLoader.readTimeoutMs);
    }
}
