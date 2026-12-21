package com.haligali.messenger.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM checks for the room-event rules of section 4.2:
 * replay protection by timestamp and participant counters.
 */
public class RoomEventRulesTest {

    @Test public void newerEventIsApplied() {
        assertTrue(RoomEventRules.isNewer(200L, 100L));
        assertTrue(RoomEventRules.isNewer(1L, 0L));
    }

    @Test public void replayAndSameTimestampAreDropped() {
        assertFalse(RoomEventRules.isNewer(100L, 100L));
        assertFalse(RoomEventRules.isNewer(99L, 100L));
    }

    @Test public void eventWithoutTimestampIsApplied() {
        assertTrue(RoomEventRules.isNewer(0L, 100L));
        assertTrue(RoomEventRules.isNewer(-5L, 100L));
    }

    @Test public void opNamesAreNormalized() {
        assertEquals("member_joined", RoomEventRules.normalizeOp(" Member_Joined "));
        assertEquals("", RoomEventRules.normalizeOp(null));
        assertEquals("", RoomEventRules.normalizeOp("  "));
    }

    @Test public void joinAndLeaveMoveTheKnownCountByOne() {
        assertEquals(4, RoomEventRules.joined(3));
        assertEquals(2, RoomEventRules.left(3));
        assertEquals(0, RoomEventRules.left(0));
    }

    @Test public void unknownCountStaysUnknown() {
        assertEquals(-1, RoomEventRules.joined(-1));
        assertEquals(-1, RoomEventRules.left(-1));
        assertFalse(RoomEventRules.isKnownCount(-1));
        assertTrue(RoomEventRules.isKnownCount(0));
    }

    @Test public void serverCountWinsOverLocalIncrement() {
        assertEquals(42, RoomEventRules.countAfterJoin(3, 42));
        assertEquals(4, RoomEventRules.countAfterJoin(3, -1));
        assertEquals(41, RoomEventRules.countAfterLeave(3, 41));
        assertEquals(2, RoomEventRules.countAfterLeave(3, -1));
    }
}
