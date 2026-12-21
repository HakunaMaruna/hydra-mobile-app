package com.haligali.messenger.util;

import org.junit.Test;
import static org.junit.Assert.*;

import com.haligali.messenger.util.PresenceFriendFlow.Decision;
import com.haligali.messenger.util.PresenceFriendFlow.Event;
import com.haligali.messenger.util.PresenceFriendFlow.Outcome;

/**
 * JVM contract tests for PresenceFriendFlow (P2-X6).
 *
 * Why: locks friend-presence decision logic to the current XmppManager.presenceListener
 * behavior so extraction to a pure helper does not change side effects/order choices.
 */
public class PresenceFriendFlowTest {

    @Test
    public void subscribe_mutual_whenAlreadyFriends_autoAccepts() {
        Decision d = PresenceFriendFlow.decide(Event.SUBSCRIBE, true, false);

        assertEquals(Outcome.MUTUAL_SUBSCRIBE_ACCEPTED, d.getOutcome());
        assertTrue("must reply subscribed for mutual flow", d.getSendSubscribedPresence());
        assertTrue(d.getAddFriend());
        assertTrue(d.getRemoveOutgoing());
        assertTrue(d.getRemoveIncoming());
        assertFalse("must not add incoming pending in mutual flow", d.getAddIncoming());
        assertTrue("announce key so peer can encrypt immediately", d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void subscribe_mutual_whenIAsked_autoAccepts() {
        // Mirrors XmppManager: hasOutgoing means we asked first; reciprocal subscribe means mutual.
        Decision d = PresenceFriendFlow.decide(Event.SUBSCRIBE, false, true);

        assertEquals(Outcome.MUTUAL_SUBSCRIBE_ACCEPTED, d.getOutcome());
        assertTrue(d.getSendSubscribedPresence());
        assertTrue(d.getAddFriend());
        assertTrue(d.getRemoveOutgoing());
        assertTrue(d.getRemoveIncoming());
        assertFalse(d.getAddIncoming());
        assertTrue(d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void subscribe_mutual_whenBothFlagsTrue_autoAccepts() {
        // Defensive: both states true should still take the same mutual branch.
        Decision d = PresenceFriendFlow.decide(Event.SUBSCRIBE, true, true);

        assertEquals(Outcome.MUTUAL_SUBSCRIBE_ACCEPTED, d.getOutcome());
        assertTrue(d.getSendSubscribedPresence());
        assertTrue(d.getAddFriend());
        assertTrue(d.getRemoveOutgoing());
        assertTrue(d.getRemoveIncoming());
        assertFalse(d.getAddIncoming());
        assertTrue(d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void subscribe_incoming_whenUnknown_recordsPendingOnly() {
        Decision d = PresenceFriendFlow.decide(Event.SUBSCRIBE, false, false);

        assertEquals(Outcome.INCOMING_REQUEST, d.getOutcome());
        assertFalse("must NOT auto-accept unknown incoming request", d.getSendSubscribedPresence());
        assertFalse(d.getAddFriend());
        assertFalse(d.getRemoveOutgoing());
        assertFalse(d.getRemoveIncoming());
        assertTrue("record pending incoming request", d.getAddIncoming());
        assertFalse("no key announce before acceptance", d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void subscribed_marksFriendClearsOutgoingAnnouncesKey() {
        Decision d = PresenceFriendFlow.decide(Event.SUBSCRIBED);

        assertEquals(Outcome.OUTGOING_APPROVED, d.getOutcome());
        assertFalse(d.getSendSubscribedPresence());
        assertTrue(d.getAddFriend());
        assertTrue(d.getRemoveOutgoing());
        assertFalse("subscribed branch does not touch incoming in current code", d.getRemoveIncoming());
        assertFalse(d.getAddIncoming());
        assertTrue(d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void unsubscribed_clearsOutgoingOnly() {
        Decision d = PresenceFriendFlow.decide(Event.UNSUBSCRIBED);

        assertEquals(Outcome.OUTGOING_DECLINED_OR_REVOKED, d.getOutcome());
        assertFalse(d.getSendSubscribedPresence());
        assertFalse(d.getAddFriend());
        assertTrue("remove outgoing pending request/revoked subscription", d.getRemoveOutgoing());
        assertFalse(d.getRemoveIncoming());
        assertFalse(d.getAddIncoming());
        assertFalse(d.getAnnounceKey());
        assertTrue(d.getEmitSocialChanged());
    }

    @Test
    public void allHandledEvents_emitSocialChanged() {
        // Safety net: every handled friend-flow branch in XmppManager emits social changed.
        assertTrue(PresenceFriendFlow.decide(Event.SUBSCRIBE, true, false).getEmitSocialChanged());
        assertTrue(PresenceFriendFlow.decide(Event.SUBSCRIBE, false, true).getEmitSocialChanged());
        assertTrue(PresenceFriendFlow.decide(Event.SUBSCRIBE, false, false).getEmitSocialChanged());
        assertTrue(PresenceFriendFlow.decide(Event.SUBSCRIBED).getEmitSocialChanged());
        assertTrue(PresenceFriendFlow.decide(Event.UNSUBSCRIBED).getEmitSocialChanged());
    }

    @Test
    public void subscribedAndUnsubscribed_ignoreSubscribeStateFlags() {
        // State flags are meaningful only for SUBSCRIBE; other events must not depend on them.
        Decision subA = PresenceFriendFlow.decide(Event.SUBSCRIBED, true, true);
        Decision subB = PresenceFriendFlow.decide(Event.SUBSCRIBED, false, false);
        assertEquals(subA, subB);

        Decision unsubA = PresenceFriendFlow.decide(Event.UNSUBSCRIBED, true, true);
        Decision unsubB = PresenceFriendFlow.decide(Event.UNSUBSCRIBED, false, false);
        assertEquals(unsubA, unsubB);
    }
}
