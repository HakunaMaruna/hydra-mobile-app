package com.haligali.messenger.util

import org.json.JSONObject

/**
 * Pure parser for room lifecycle headline bodies (P2-X2/P2-X4 support).
 *
 * Keeps parsing rules identical to the inline logic previously in XmppManager.roomEventsListener:
 * - not JSON object / empty / null => [NotRoomEvent]
 * - malformed JSON => [Malformed]
 * - op=="batch" with missing/null "events" array => [NotRoomEvent] (ignore, no notify)
 * - op=="batch" with array => [Events] (null elements skipped)
 * - otherwise => [Events] with single event
 */
object RoomEventParser {

    sealed class ParseResult {
        /** Body is not a room-event payload; listener should ignore. */
        data object NotRoomEvent : ParseResult()
        /** One or more events to apply; caller should notify listeners after applying. */
        data class Events(val list: List<JSONObject>) : ParseResult()
        /** JSON was present but malformed; caller should log and ignore. */
        data class Malformed(val error: String) : ParseResult()
    }

    @JvmStatic
    fun parse(body: String?): ParseResult {
        if (body.isNullOrEmpty() || !body.startsWith("{")) return ParseResult.NotRoomEvent
        val evt = try {
            JSONObject(body)
        } catch (e: org.json.JSONException) {
            return ParseResult.Malformed(e.toString())
        } catch (e: Throwable) {
            // Preserve defensive behavior: parsing must not crash listener.
            return ParseResult.Malformed(e.toString())
        }
        val op = evt.optString("op", "")
        if ("batch" == op) {
            val events = evt.optJSONArray("events") ?: return ParseResult.NotRoomEvent
            val out = ArrayList<JSONObject>(events.length())
            for (i in 0 until events.length()) {
                val one = events.optJSONObject(i)
                if (one != null) out.add(one)
            }
            return ParseResult.Events(out)
        }
        return ParseResult.Events(listOf(evt))
    }
}
