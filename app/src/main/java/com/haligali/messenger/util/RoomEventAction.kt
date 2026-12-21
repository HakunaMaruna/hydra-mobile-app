package com.haligali.messenger.util

import org.json.JSONObject

/**
 * Pure representation of a room lifecycle event (P2-X2).
 *
 * Parsing is separated from side effects so it can be unit-tested on JVM.
 * Behavior matches XmppManager.applyRoomEvent: invalid/missing jid/op => [Invalid].
 */
sealed class RoomEventAction {
    data class Destroy(val jid: String, val ts: Long) : RoomEventAction()
    data class Ban(val jid: String, val ts: Long) : RoomEventAction()
    data class Settings(val jid: String, val ts: Long, val fields: JSONObject?) : RoomEventAction()
    data class MemberJoined(val jid: String, val ts: Long, val count: Int) : RoomEventAction()
    data class MemberLeft(val jid: String, val ts: Long, val count: Int) : RoomEventAction()
    data class RoleChanged(
        val jid: String,
        val ts: Long,
        val user: String,
        val affiliation: String
    ) : RoomEventAction()

    data class Unknown(val jid: String, val ts: Long, val op: String) : RoomEventAction()
    data object Invalid : RoomEventAction()
}

/**
 * Mapper from raw JSON to [RoomEventAction]. Kept as `object` for stable Java interop.
 */
object RoomEventActionMapper {
    /**
     * Maps raw JSON event to action. No side effects.
     */
    @JvmStatic
    fun fromJson(evt: JSONObject?): RoomEventAction {
        if (evt == null) return RoomEventAction.Invalid
        val op = evt.optString("op", "")
        val jid = evt.optString("jid", "")
        val ts = evt.optLong("ts", 0L)
        if (jid.isEmpty() || op.isEmpty()) return RoomEventAction.Invalid
        return when (op) {
            "destroy" -> RoomEventAction.Destroy(jid, ts)
            "ban" -> RoomEventAction.Ban(jid, ts)
            "settings" -> RoomEventAction.Settings(jid, ts, evt.optJSONObject("fields"))
            "member_joined" -> RoomEventAction.MemberJoined(jid, ts, evt.optInt("count", -1))
            "member_left" -> RoomEventAction.MemberLeft(jid, ts, evt.optInt("count", -1))
            "role_changed" -> RoomEventAction.RoleChanged(
                jid = jid,
                ts = ts,
                user = evt.optString("user", ""),
                affiliation = evt.optString("affiliation", evt.optString("role", ""))
            )
            else -> RoomEventAction.Unknown(jid, ts, op)
        }
    }
}
