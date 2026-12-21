package com.haligali.messenger.util;

import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Checks the catalog request gate: one request per URL, a hard cap on how many
 * run at once, and that a refused caller does not leak a permit.
 */
public class RequestGateTest {

    @Test public void firstCallerOwnsTheKey() {
        RequestGate gate = new RequestGate(2);
        assertTrue(gate.tryBegin("rooms"));
        assertFalse("a second caller must not duplicate the same fetch", gate.tryBegin("rooms"));
        gate.end("rooms");
    }

    @Test public void keyIsFreeAgainAfterEnd() {
        RequestGate gate = new RequestGate(1);
        assertTrue(gate.tryBegin("rooms"));
        gate.end("rooms");
        assertTrue(gate.tryBegin("rooms"));
        gate.end("rooms");
    }

    @Test public void differentKeysRunIndependently() {
        RequestGate gate = new RequestGate(2);
        assertTrue(gate.tryBegin("rooms"));
        assertTrue(gate.tryBegin("bots"));
        gate.end("rooms");
        gate.end("bots");
    }

    @Test public void concurrencyIsCapped() {
        RequestGate gate = new RequestGate(1);
        assertTrue(gate.tryBegin("rooms"));
        // A different URL still has to wait: the cap is per device, not per key.
        assertFalse(gate.tryBegin("bots"));
        assertEquals(0, gate.available());
        gate.end("rooms");
        assertEquals(1, gate.available());
        assertTrue(gate.tryBegin("bots"));
        gate.end("bots");
    }

    @Test public void refusedCallerDoesNotLeakAPermit() {
        RequestGate gate = new RequestGate(1);
        assertTrue(gate.tryBegin("rooms"));
        for (int i = 0; i < 50; i++) {
            assertFalse(gate.tryBegin("rooms")); // same key
            assertFalse(gate.tryBegin("bots"));  // no permit left
        }
        gate.end("rooms");
        assertEquals("permit count must survive a burst of refusals", 1, gate.available());
    }

    @Test public void endForAKeyThatWasNeverBegunIsANoOp() {
        RequestGate gate = new RequestGate(1);
        gate.end("never-begun");
        assertEquals(1, gate.available());
    }

    @Test public void nullKeyIsRejectedInsteadOfTakingTheOnlyPermit() {
        RequestGate gate = new RequestGate(1);
        assertFalse(gate.tryBegin(null));
        assertEquals(1, gate.available());
        assertFalse(gate.isInFlight(null));
    }

    @Test public void callReleasesTheKeyEvenWhenTheTaskThrows() {
        RequestGate gate = new RequestGate(1);
        Object got = gate.call("rooms", () -> { throw new java.io.IOException("boom"); }, "fallback");
        assertEquals("fallback", got);
        assertEquals("a failed fetch must not block the next real one", 1, gate.available());
        assertFalse(gate.isInFlight("rooms"));
        assertTrue(gate.tryBegin("rooms"));
        gate.end("rooms");
    }

    @Test public void callReturnsTheTaskValue() {
        RequestGate gate = new RequestGate(1);
        assertEquals("rooms-json", gate.call("rooms", () -> "rooms-json", "fallback"));
        assertEquals(1, gate.available());
    }

    @Test public void callSkipsTheTaskWhenAnotherCallerHoldsTheKey() {
        RequestGate gate = new RequestGate(2);
        AtomicInteger ran = new AtomicInteger();
        assertTrue(gate.tryBegin("rooms"));
        Object got = gate.call("rooms", () -> { ran.incrementAndGet(); return "fresh"; }, "cached");
        assertEquals("cached", got);
        assertEquals("the duplicate fetch must not run at all", 0, ran.get());
        gate.end("rooms");
    }

    @Test public void twoThreadsCannotBothWinTheSameKey() throws Exception {
        RequestGate gate = new RequestGate(4);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        Thread[] threads = new Thread[8];
        for (int i = 0; i < threads.length; i++) {
            threads[i] = new Thread(() -> {
                try { start.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (gate.tryBegin("rooms")) winners.incrementAndGet();
            });
            threads[i].start();
        }
        start.countDown();
        for (Thread t : threads) t.join(5000);
        assertEquals("exactly one caller may fetch the same URL", 1, winners.get());
    }

    @Test public void panelGateUsesTwoPermits() {
        assertEquals(2, RequestGate.PANEL.available());
        assertTrue(RequestGate.PANEL.tryBegin("selftest"));
        RequestGate.PANEL.end("selftest");
        assertEquals(2, RequestGate.PANEL.available());
    }

    @Test public void acquireAndReleaseRespectTheDeviceCap() {
        RequestGate gate = new RequestGate(1);
        assertTrue(gate.acquire(0));
        assertFalse("no permit left for a second request", gate.acquire(0));
        gate.release();
        assertEquals(1, gate.available());
        assertTrue(gate.acquire(0));
        gate.release();
    }

    @Test public void acquireDoesNotBlockWhenAPermitIsFree() {
        RequestGate gate = new RequestGate(2);
        long start = System.nanoTime();
        assertTrue(gate.acquire(5_000));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        gate.release();
        assertTrue("a free permit must not wait out the timeout: " + elapsedMs + "ms", elapsedMs < 1000);
    }

    @Test public void acquireAndKeyedBeginShareTheSamePermits() {
        RequestGate gate = new RequestGate(1);
        assertTrue(gate.tryBegin("rooms"));
        assertFalse("a keyed request already holds the only slot", gate.acquire(0));
        gate.end("rooms");
        assertTrue(gate.acquire(0));
        gate.release();
    }
}
