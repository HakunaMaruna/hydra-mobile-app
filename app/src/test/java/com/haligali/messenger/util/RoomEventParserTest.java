package com.haligali.messenger.util;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * JVM contract tests for RoomEventParser (P2-X2).
 * Locks parsing behavior before/after listener extraction.
 */
public class RoomEventParserTest {

    @Test
    public void nullOrEmptyOrNonJson_isNotRoomEvent() {
        assertTrue(RoomEventParser.parse(null) instanceof RoomEventParser.ParseResult.NotRoomEvent);
        assertTrue(RoomEventParser.parse("") instanceof RoomEventParser.ParseResult.NotRoomEvent);
        assertTrue(RoomEventParser.parse("hello") instanceof RoomEventParser.ParseResult.NotRoomEvent);
        assertTrue(RoomEventParser.parse("  {\"op\":\"destroy\"}") instanceof RoomEventParser.ParseResult.NotRoomEvent);
    }

    @Test
    public void malformedJson_isMalformed() {
        RoomEventParser.ParseResult r = RoomEventParser.parse("{bad json");
        assertTrue(r instanceof RoomEventParser.ParseResult.Malformed);
    }

    @Test
    public void singleDestroyEvent_returnsOneEvent() {
        RoomEventParser.ParseResult r = RoomEventParser.parse("{\"op\":\"destroy\",\"jid\":\"room@conference.x\",\"ts\":100}");
        assertTrue(r instanceof RoomEventParser.ParseResult.Events);
        RoomEventParser.ParseResult.Events ev = (RoomEventParser.ParseResult.Events) r;
        assertEquals(1, ev.getList().size());
        assertEquals("destroy", ev.getList().get(0).optString("op"));
        assertEquals("room@conference.x", ev.getList().get(0).optString("jid"));
        assertEquals(100L, ev.getList().get(0).optLong("ts"));
    }

    @Test
    public void batchWithEvents_returnsOnlyNonNullEvents() {
        String body = "{\"op\":\"batch\",\"events\":["
                + "{\"op\":\"destroy\",\"jid\":\"a@c\",\"ts\":1},"
                + "null,"
                + "{\"op\":\"ban\",\"jid\":\"b@c\",\"ts\":2}"
                + "]}";
        RoomEventParser.ParseResult r = RoomEventParser.parse(body);
        assertTrue(r instanceof RoomEventParser.ParseResult.Events);
        RoomEventParser.ParseResult.Events ev = (RoomEventParser.ParseResult.Events) r;
        assertEquals(2, ev.getList().size());
        assertEquals("destroy", ev.getList().get(0).optString("op"));
        assertEquals("ban", ev.getList().get(1).optString("op"));
    }

    @Test
    public void batchWithoutEventsArray_isNotRoomEvent() {
        RoomEventParser.ParseResult r = RoomEventParser.parse("{\"op\":\"batch\"}");
        assertTrue(r instanceof RoomEventParser.ParseResult.NotRoomEvent);
    }

    @Test
    public void unknownOp_isReturnedAsSingleEvent() {
        RoomEventParser.ParseResult r = RoomEventParser.parse("{\"op\":\"future_op\",\"jid\":\"r@c\"}");
        assertTrue(r instanceof RoomEventParser.ParseResult.Events);
        assertEquals("future_op", ((RoomEventParser.ParseResult.Events) r).getList().get(0).optString("op"));
    }
}
