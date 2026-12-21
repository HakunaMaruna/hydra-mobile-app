package com.haligali.messenger.util

/**
 * Pure decision model for friend-presence branches in XmppManager.presenceListener (P2-X6).
 *
 * Why: subscribe/subscribed/unsubscribed handling is currently inline in XmppManager with
 * side effects interleaved. This helper isolates the decision (which actions are needed)
 * from Smack/Android/store calls so behavior can be unit-tested and extracted safely.
 *
 * Contract: mirrors XmppManager.presenceListener friend-flow exactly (behavior-preserving).
 * - SUBSCRIBE + (alreadyFriends || iAsked): auto-approve mutual subscription.
 * - SUBSCRIBE + otherwise: record incoming request only.
 * - SUBSCRIBED: peer approved our outgoing request.
 * - UNSUBSCRIBED: peer declined/revoked our outgoing request.
 *
 * Notes:
 * - "emitSocialChanged" is true for every handled event (matches all current branches).
 * - Diag logging remains at call site (observability, not state mutation).
 * - Call site still owns actual side effects and the early return after handling.
 */
object PresenceFriendFlow {

    /** Presence types handled by the friend-flow seam (Smack Presence.Type names). */
    enum class Event {
        SUBSCRIBE,
        SUBSCRIBED,
        UNSUBSCRIBED
    }

    /** Human-readable outcome for tests/debugging; maps 1:1 to XmppManager branches. */
    enum class Outcome {
        /** subscribe where peer is already friend or we already asked -> mutual accept. */
        MUTUAL_SUBSCRIBE_ACCEPTED,
        /** subscribe from unknown peer -> pending incoming request. */
        INCOMING_REQUEST,
        /** subscribed -> our outgoing request was approved by peer. */
        OUTGOING_APPROVED,
        /** unsubscribed -> our outgoing request was declined/revoked. */
        OUTGOING_DECLINED_OR_REVOKED
    }

    /**
     * Pure description of side effects required by one friend-presence event.
     *
     * Fields are explicit booleans (not a generic action list) so tests read like the
     * original XmppManager code and accidental action loss is obvious in review.
     */
    data class Decision(
        val outcome: Outcome,
        /** Send presence type=subscribed to sender (mutual auto-accept path only). */
        val sendSubscribedPresence: Boolean,
        /** FriendsStore.add(fromBare). */
        val addFriend: Boolean,
        /** FriendsStore.removeOutgoing(fromBare). */
        val removeOutgoing: Boolean,
        /** FriendsStore.removeIncoming(fromBare). */
        val removeIncoming: Boolean,
        /** FriendsStore.addIncoming(fromBare). */
        val addIncoming: Boolean,
        /** announceKey(fromBare, true) so peer can encrypt immediately. */
        val announceKey: Boolean,
        /** emitSocialChanged() — all handled friend-flow branches do this. */
        val emitSocialChanged: Boolean
    )

    /**
     * Decide actions for a friend-presence event.
     *
     * @param event handled presence type (subscribe/subscribed/unsubscribed)
     * @param alreadyFriends FriendsStore.isFriend(fromBare) at event time (subscribe only)
     * @param iAsked FriendsStore.hasOutgoing(fromBare) at event time (subscribe only)
     */
    @JvmStatic
    @JvmOverloads
    fun decide(event: Event, alreadyFriends: Boolean = false, iAsked: Boolean = false): Decision {
        return when (event) {
            Event.SUBSCRIBE -> if (alreadyFriends || iAsked) {
                // Mutual case: both sides asked, or peer is already known friend.
                // Mirrors XmppManager: send subscribed, add friend, clear both pending flags,
                // announce key, emit social changed.
                Decision(
                    outcome = Outcome.MUTUAL_SUBSCRIBE_ACCEPTED,
                    sendSubscribedPresence = true,
                    addFriend = true,
                    removeOutgoing = true,
                    removeIncoming = true,
                    addIncoming = false,
                    announceKey = true,
                    emitSocialChanged = true
                )
            } else {
                // New incoming request: do NOT auto-accept; only record pending incoming.
                Decision(
                    outcome = Outcome.INCOMING_REQUEST,
                    sendSubscribedPresence = false,
                    addFriend = false,
                    removeOutgoing = false,
                    removeIncoming = false,
                    addIncoming = true,
                    announceKey = false,
                    emitSocialChanged = true
                )
            }

            Event.SUBSCRIBED -> {
                // Peer approved request we sent: mark friend, clear outgoing, announce key.
                Decision(
                    outcome = Outcome.OUTGOING_APPROVED,
                    sendSubscribedPresence = false,
                    addFriend = true,
                    removeOutgoing = true,
                    removeIncoming = false,
                    addIncoming = false,
                    announceKey = true,
                    emitSocialChanged = true
                )
            }

            Event.UNSUBSCRIBED -> {
                // Peer declined/revoked: clear outgoing pending only (matches current code).
                Decision(
                    outcome = Outcome.OUTGOING_DECLINED_OR_REVOKED,
                    sendSubscribedPresence = false,
                    addFriend = false,
                    removeOutgoing = true,
                    removeIncoming = false,
                    addIncoming = false,
                    announceKey = false,
                    emitSocialChanged = true
                )
            }
        }
    }
}
