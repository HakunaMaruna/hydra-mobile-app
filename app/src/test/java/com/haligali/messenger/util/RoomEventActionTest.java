package com.haligali.messenger.util;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * JVM contract tests for RoomEventAction mapping (P2-X2).
 * Pure mapping only; side effects remain in XmppManager.applyRoomEvent.
 */
public class RoomEventActionTest {

    @Test
    public void nullOrMissingFields_invalid() {
        assertTrue(RoomEventActionMapper.fromJson(null) instanceof RoomEventAction.Invalid);
        assertTrue(RoomEventActionMapper.fromJson(new JSONObject()) instanceof RoomEventAction.Invalid);
        assertTrue(RoomEventActionMapper.fromJson(new JSONObject().put("op", "destroy")) instanceof RoomEventAction.Invalid);
        assertTrue(RoomEventActionMapper.fromJson(new JSONObject().put("jid", "r@c")) instanceof RoomEventAction.Invalid);
    }

    @Test
    public void destroy_mapsFields() {
        RoomEventAction a = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "destroy").put("jid", "room@conf").put("ts", 123L));
        assertTrue(a instanceof RoomEventAction.Destroy);
        RoomEventAction.Destroy d = (RoomEventAction.Destroy) a;
        assertEquals("room@conf", d.getJid());
        assertEquals(123L, d.getTs());
    }

    @Test
    public void ban_mapsFields() {
        RoomEventAction a = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "ban").put("jid", "room@conf").put("ts", 5L));
        assertTrue(a instanceof RoomEventAction.Ban);
        assertEquals(5L, ((RoomEventAction.Ban) a).getTs());
    }

    @Test
    public void settings_keepsFieldsObject() {
        JSONObject fields = new JSONObject().put("title", "T");
        RoomEventAction a = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "settings").put("jid", "r@c").put("ts", 7L).put("fields", fields));
        assertTrue(a instanceof RoomEventAction.Settings);
        RoomEventAction.Settings s = (RoomEventAction.Settings) a;
        assertNotNull(s.getFields());
        assertEquals("T", s.getFields().optString("title"));
    }

    @Test
    public void memberJoinedLeft_mapCount() {
        RoomEventAction j = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "member_joined").put("jid", "r@c").put("ts", 1L).put("count", 42));
        assertTrue(j instanceof RoomEventAction.MemberJoined);
        assertEquals(42, ((RoomEventAction.MemberJoined) j).getCount());

        RoomEventAction l = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "member_left").put("jid", "r@c").put("ts", 2L).put("count", 41));
        assertTrue(l instanceof RoomEventAction.MemberLeft);
        assertEquals(41, ((RoomEventAction.MemberLeft) l).getCount());
    }

    @Test
    public void roleChanged_prefersAffiliationFallsBackToRole() {
        RoomEventAction a = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "role_changed").put("jid", "r@c").put("ts", 9L)
                .put("user", "u@x").put("affiliation", "admin"));
        RoomEventAction.RoleChanged r = (RoomEventAction.RoleChanged) a;
        assertEquals("u@x", r.getUser());
        assertEquals("admin", r.getAffiliation());

        RoomEventAction b = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "role_changed").put("jid", "r@c").put("ts", 9L)
                .put("user", "u@x").put("role", "member"));
        assertEquals("member", ((RoomEventAction.RoleChanged) b).getAffiliation());
    }

    @Test
    public void unknownOp_isUnknownNotInvalid() {
        RoomEventAction a = RoomEventActionMapper.fromJson(new JSONObject()
                .put("op", "future").put("jid", "r@c").put("ts", 1L));
        assertTrue(a instanceof RoomEventAction.Unknown);
        assertEquals("future", ((RoomEventAction.Unknown) a).getOp());
    }
}
