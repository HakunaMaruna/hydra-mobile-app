package com.haligali.messenger.core.xmpp;

import com.haligali.messenger.XmppClient;
import com.haligali.messenger.XmppManager;
import com.haligali.messenger.model.Msg;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/**
 * JVM contract tests for FakeXmppClient (P5-03).
 *
 * Цель: зафиксировать, что fake реализует узкий контракт XmppClient и даёт
 * детерминированные очереди/флаги для тестов без Smack/Android.
 */
public class FakeXmppClientTest {

    /** Минимальная реализация listener'а: пишет события в список для проверки. */
    private static class RecordingListener implements XmppManager.XmppListener {
        final List<String> events = new ArrayList<>();

        @Override public void onConnected(String ownBareJid) { events.add("connected:" + ownBareJid); }
        @Override public void onDisconnected(String reason) { events.add("disconnected:" + reason); }
        @Override public void onMessage(Msg msg) { events.add("message:" + msg.text); }
        @Override public void onKeyUpdate(String peer) { events.add("key:" + peer); }
        @Override public void onError(String message) { events.add("error:" + message); }
        @Override public void onSocialChanged() { events.add("social"); }
        @Override public void onEncryptionChanged(String peer, boolean on) { events.add("enc:" + peer + ":" + on); }
    }

    @Test
    public void implementsXmppClient_andHasSafeDefaults() {
        FakeXmppClient fake = new FakeXmppClient();

        // Должен использоваться как XmppClient (узкий контракт для нового кода).
        XmppClient asContract = fake;
        assertNotNull(asContract);

        assertFalse("по умолчанию не подключён", fake.isConnected());
        assertNull("по умолчанию jid неизвестен", fake.ownBareJid());
        assertEquals(0, fake.listenerCount());
        assertTrue(fake.listenersSnapshot().isEmpty());
        assertEquals(0, fake.getAddListenerCalls());
        assertEquals(0, fake.getRemoveListenerCalls());
    }

    @Test
    public void flags_areMutableForTestSetup() {
        FakeXmppClient fake = new FakeXmppClient();

        fake.setConnectedFlag(true);
        fake.setOwnBareJidValue("user@example.com");

        assertTrue(fake.isConnected());
        assertEquals("user@example.com", fake.ownBareJid());

        // Можно вернуть в "offline" состояние без пересоздания fake.
        fake.setConnectedFlag(false);
        fake.setOwnBareJidValue(null);
        assertFalse(fake.isConnected());
        assertNull(fake.ownBareJid());
    }

    @Test
    public void addAndRemoveListener_recordCallsAndUpdateSnapshot() {
        FakeXmppClient fake = new FakeXmppClient();
        RecordingListener a = new RecordingListener();
        RecordingListener b = new RecordingListener();

        fake.addListener(a);
        fake.addListener(b);

        assertEquals(2, fake.getAddListenerCalls());
        assertEquals(0, fake.getRemoveListenerCalls());
        assertEquals(Arrays.asList(a, b), new ArrayList<>(fake.getAddedListeners()));
        assertEquals(Arrays.asList(a, b), fake.listenersSnapshot());
        assertEquals(2, fake.listenerCount());

        fake.removeListener(a);

        assertEquals(2, fake.getAddListenerCalls());
        assertEquals(1, fake.getRemoveListenerCalls());
        assertEquals(Arrays.asList(a), new ArrayList<>(fake.getRemovedListeners()));
        assertEquals(Arrays.asList(b), fake.listenersSnapshot());
        assertEquals(1, fake.listenerCount());
    }

    @Test
    public void fireHelpers_deliverEventsToCurrentListenersInOrder() {
        FakeXmppClient fake = new FakeXmppClient();
        RecordingListener a = new RecordingListener();
        RecordingListener b = new RecordingListener();
        fake.addListener(a);
        fake.addListener(b);

        Msg msg = new Msg();
        msg.text = "hello";

        fake.fireConnected("me@example.com");
        fake.fireMessage(msg);
        fake.fireKeyUpdate("peer@example.com");
        fake.fireEncryptionChanged("peer@example.com", true);
        fake.fireSocialChanged();
        fake.fireError("boom");
        fake.fireDisconnected("bye");

        List<String> expected = Arrays.asList(
                "connected:me@example.com",
                "message:hello",
                "key:peer@example.com",
                "enc:peer@example.com:true",
                "social",
                "error:boom",
                "disconnected:bye"
        );
        assertEquals(expected, a.events);
        assertEquals(expected, b.events);
    }

    @Test
    public void removedListener_stopsReceivingEvents() {
        FakeXmppClient fake = new FakeXmppClient();
        RecordingListener a = new RecordingListener();
        fake.addListener(a);

        fake.fireError("first");
        fake.removeListener(a);
        fake.fireError("second");

        // После remove события больше не доходят.
        assertEquals(Arrays.asList("error:first"), a.events);
    }

    @Test
    public void clear_resetsStateFlagsAndHistory() {
        FakeXmppClient fake = new FakeXmppClient();
        RecordingListener a = new RecordingListener();
        fake.setConnectedFlag(true);
        fake.setOwnBareJidValue("me@example.com");
        fake.addListener(a);
        fake.removeListener(a);

        fake.clear();

        assertFalse(fake.isConnected());
        assertNull(fake.ownBareJid());
        assertEquals(0, fake.listenerCount());
        assertTrue(fake.listenersSnapshot().isEmpty());
        assertEquals(0, fake.getAddListenerCalls());
        assertEquals(0, fake.getRemoveListenerCalls());
        assertTrue(fake.getAddedListeners().isEmpty());
        assertTrue(fake.getRemovedListeners().isEmpty());
    }

    @Test
    public void duplicateAdd_matchesRealManagerContract_addsTwice() {
        FakeXmppClient fake = new FakeXmppClient();
        RecordingListener a = new RecordingListener();

        fake.addListener(a);
        fake.addListener(a); // XmppManager использует List.add без дедупликации

        assertEquals(2, fake.listenerCount());
        assertEquals(2, fake.getAddListenerCalls());
        fake.fireSocialChanged();
        // Два регистрационных входа => два вызова (как было бы с реальным списком).
        assertEquals(Arrays.asList("social", "social"), a.events);
    }
}
