package com.haligali.messenger.data;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Room lifecycle flags (deleted/banned) are MUC-only. A direct chat with such a
 * flag used to disappear from the chat list forever even after sending new messages.
 */
public class RoomStatusStoreTest {

    @Test public void roomPeerIsDetectedByConferenceDomain() {
        assertTrue(RoomStatusStore.isRoomPeer("room@conference.localhost"));
        assertTrue(RoomStatusStore.isRoomPeer("Room@CONFERENCE.localhost/nick"));
        assertFalse(RoomStatusStore.isRoomPeer("bob@localhost"));
        assertFalse(RoomStatusStore.isRoomPeer(null));
    }

    @Test public void deleteAndBanFlagsAreIgnoredForDirectChats() {
        String peer = "direct-room-status-test@localhost";
        RoomStatusStore.markDeleted(peer, 100L);
        assertFalse(RoomStatusStore.isDeleted(peer));
        assertEquals(0L, RoomStatusStore.lastEventTs(peer));

        RoomStatusStore.markBanned(peer, 200L);
        assertFalse(RoomStatusStore.isBanned(peer));
        assertFalse(RoomStatusStore.isDeleted(peer));
        assertEquals(0L, RoomStatusStore.lastEventTs(peer));
    }

    @Test public void deleteFlagStillWorksForRooms() {
        String peer = "room-status-test@conference.localhost";
        RoomStatusStore.markDeleted(peer, 100L);
        assertTrue(RoomStatusStore.isDeleted(peer));

        RoomStatusStore.unmarkDeleted(peer);
        assertFalse(RoomStatusStore.isDeleted(peer));
    }

    @Test public void banFlagStillWorksForRooms() {
        String peer = "ban-status-test@conference.localhost";
        RoomStatusStore.markBanned(peer, 100L);
        assertTrue(RoomStatusStore.isBanned(peer));
    }
}
