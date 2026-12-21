package com.haligali.messenger.util

/**
 * Pure helpers for presence/roster status mapping (P2-X6).
 *
 * Why: XmppManager.presenceListener currently maps Smack Presence type/mode to
 * ChatStore status inline. This helper extracts that decision as pure logic with
 * no Smack/Android types so it can be unit-tested and reused during P2-X6 extraction.
 *
 * Contract (must mirror XmppManager.presenceListener):
 * - type=unavailable -> "offline"
 * - type=available + mode in {away, xa, dnd} -> "away"
 * - type=available + any other mode (chat/null/unknown) -> "online"
 * - any other type (subscribe/subscribed/unsubscribe/error/...) -> null (no status change)
 *
 * Returned values match ChatStore.STATUS_ONLINE/STATUS_OFFLINE/STATUS_AWAY.
 */
object PresenceRosterHelper {

    /** Presence type names (Smack Presence.Type) we normalize as strings. */
    private const val TYPE_AVAILABLE = "available"
    private const val TYPE_UNAVAILABLE = "unavailable"

    /** Presence modes treated as "away" in current XmppManager logic. */
    private val AWAY_MODES = setOf("away", "xa", "dnd")

    // Keep in sync with ChatStore status constants (no Android dependency here).
    const val STATUS_ONLINE: String = "online"
    const val STATUS_OFFLINE: String = "offline"
    const val STATUS_AWAY: String = "away"

    /**
     * Maps presence type+mode to a ChatStore status, or null when this presence type
     * must not change contact status (subscribe/subscribed/unsubscribed/etc).
     *
     * @param type presence type name (e.g. "available", "unavailable"); case-insensitive; null -> null
     * @param mode presence mode name (e.g. "away", "xa", "dnd", "chat"); case-insensitive; null treated as default
     */
    @JvmStatic
    fun statusForPresence(type: String?, mode: String?): String? {
        val t = type?.trim()?.lowercase() ?: return null
        return when (t) {
            TYPE_UNAVAILABLE -> STATUS_OFFLINE
            TYPE_AVAILABLE -> if (isAwayMode(mode)) STATUS_AWAY else STATUS_ONLINE
            else -> null
        }
    }

    /**
     * True for modes that XmppManager currently maps to STATUS_AWAY.
     * Pure/defensive: null or unknown mode is NOT away (matches "else -> online" branch).
     */
    @JvmStatic
    fun isAwayMode(mode: String?): Boolean {
        val m = mode?.trim()?.lowercase() ?: return false
        return m in AWAY_MODES
    }
}
