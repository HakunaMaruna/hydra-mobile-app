package com.haligali.messenger.data;

import org.junit.Test;

import java.util.concurrent.TimeUnit;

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

    /**
     * Регрессия AB-BA дедлока: RoomStatusStore под своим локом звал
     * ChatStore.notifyListeners()/setTitle(), а ChatStore под своим локом —
     * RoomStatusStore.isDeleted()/ownRole()/memberCount(). Из-за этого после
     * логина замирал список чатов и экран «Подключение…».
     */
    @Test(timeout = 5000)
    public void roomStatusNeverCallsChatStoreWhileHoldingItsLock() throws Exception {
        // Держим монитор ChatStore, как это делает любой его synchronized-метод.
        synchronized (ChatStore.class) {
            String peer = "deadlock-test@conference.localhost";
            Thread notifier = new Thread(() -> RoomStatusStore.markDeleted(peer, 1000L),
                    "room-status-notifier");
            notifier.start();

            // Ждём, пока уведомляющий поток дойдёт до ChatStore.notifyListeners()
            // и заблокируется на удерживаемом нами мониторе ChatStore.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (notifier.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertEquals(Thread.State.BLOCKED, notifier.getState());

            // Лок RoomStatusStore к этому моменту уже должен быть отпущен,
            // иначе isDeleted() зависнет до нашего выхода из synchronized.
            boolean[] deleted = {false};
            Thread reader = new Thread(() -> deleted[0] = RoomStatusStore.isDeleted(peer),
                    "room-status-reader");
            reader.start();
            reader.join(1000);
            assertFalse("RoomStatusStore lock held while waiting for ChatStore",
                    reader.isAlive());
            assertTrue(deleted[0]);
        }
    }
}
