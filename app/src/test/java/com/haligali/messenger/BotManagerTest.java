package com.haligali.messenger;

import androidx.annotation.NonNull;

import com.haligali.messenger.model.Msg;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Pure-JVM checks for BotManager stanza construction and guards (3.1.5). */
public class BotManagerTest {

    private static final class FakeTransport implements BotManager.Transport {
        final List<String[]> controls = new ArrayList<>();
        final List<String[]> messages = new ArrayList<>();
        boolean messageResult = true;

        @Override public void sendControlReliableAsync(@NonNull String peer, @NonNull String body, @NonNull String tag) {
            controls.add(new String[]{peer, body, tag});
        }

        @Override public boolean sendMessage(@NonNull String toBareJid, @NonNull String text) {
            messages.add(new String[]{toBareJid, text});
            return messageResult;
        }
    }

    @Test public void callbackRejectsNullsAndBuildsControlStanza() {
        FakeTransport t = new FakeTransport();
        BotManager b = new BotManager(t);

        b.sendCallbackTo(null, "m1", "data");
        b.sendCallbackTo("bot@localhost", null, "data");
        b.sendCallbackTo("bot@localhost", "m1", null);
        assertTrue(t.controls.isEmpty());

        b.sendCallbackTo("bot@localhost", "m1", "{\"x\":1}");
        assertEquals(1, t.controls.size());
        assertEquals("bot@localhost", t.controls.get(0)[0]);
        assertEquals("HGCB1:m1:{\"x\":1}", t.controls.get(0)[1]);
        assertEquals("BOTBTN", t.controls.get(0)[2]);
    }

    @Test public void botFatherCommandTrimsValidationAndForwardsResult() {
        FakeTransport t = new FakeTransport();
        BotManager b = new BotManager(t);

        assertFalse(b.sendBotFatherCommand(null));
        assertFalse(b.sendBotFatherCommand("   "));
        assertTrue(t.messages.isEmpty());

        assertTrue(b.sendBotFatherCommand("/newbot Demo"));
        assertEquals(1, t.messages.size());
        assertEquals("botfather_bot@localhost", t.messages.get(0)[0]);
        assertEquals("/newbot Demo", t.messages.get(0)[1]);

        t.messageResult = false;
        assertFalse(b.sendBotFatherCommand("/list"));
    }

    @Test public void ratingValidatesRangeAndNormalizesBotJid() {
        FakeTransport t = new FakeTransport();
        BotManager b = new BotManager(t);

        b.sendBotRating(null, 5);
        b.sendBotRating("news_bot", 0);
        b.sendBotRating("news_bot", 6);
        b.sendBotRating("  ", 5);
        assertTrue(t.controls.isEmpty());

        b.sendBotRating("  News_Bot@localhost ", 4);
        assertEquals(1, t.controls.size());
        assertEquals("botfather_bot@localhost", t.controls.get(0)[0]);
        assertEquals("HGRATE1:news_bot:4", t.controls.get(0)[1]);
        assertEquals("RATE", t.controls.get(0)[2]);
    }

    @Test public void reportTargetBuildsJsonReportAndRejectsEmptyTarget() throws Exception {
        FakeTransport t = new FakeTransport();
        BotManager b = new BotManager(t);

        assertFalse(b.reportTarget(null, null, "spam", ""));
        assertFalse(b.reportTarget("", "room@conference.localhost", "spam", ""));
        assertTrue(t.controls.isEmpty());

        assertTrue(b.reportTarget("user@localhost", "room@conference.localhost", "spam", "ads"));
        assertEquals(1, t.controls.size());
        assertEquals("botfather_bot@localhost", t.controls.get(0)[0]);
        assertEquals("REPORT", t.controls.get(0)[2]);
        String body = t.controls.get(0)[1];
        assertTrue(body.startsWith("HGREPORT1:"));
        JSONObject json = new JSONObject(body.substring("HGREPORT1:".length()));
        assertEquals("user@localhost", json.getString("targetJid"));
        assertEquals("room@conference.localhost", json.getString("roomJid"));
        assertEquals("spam", json.getString("reason"));
        assertEquals("ads", json.getString("comment"));
        assertEquals("", json.getString("messageId"));
    }

    @Test public void reportMessageUsesPeerAndRoomContext() throws Exception {
        FakeTransport t = new FakeTransport();
        BotManager b = new BotManager(t);

        b.reportMessage(null, "spam", "");
        Msg noPeer = new Msg();
        b.reportMessage(noPeer, "spam", "");
        assertTrue(t.controls.isEmpty());

        Msg m = new Msg("room@conference.localhost", false, "hello", false);
        m.id = "m-7";
        b.reportMessage(m, "abuse", "check");
        assertEquals(1, t.controls.size());
        JSONObject json = new JSONObject(t.controls.get(0)[1].substring("HGREPORT1:".length()));
        assertEquals("room@conference.localhost", json.getString("targetJid"));
        assertEquals("room@conference.localhost", json.getString("roomJid"));
        assertEquals("m-7", json.getString("messageId"));
        assertEquals("hello", json.getString("preview"));
        assertEquals("abuse", json.getString("reason"));
        assertEquals("check", json.getString("comment"));
    }
}
