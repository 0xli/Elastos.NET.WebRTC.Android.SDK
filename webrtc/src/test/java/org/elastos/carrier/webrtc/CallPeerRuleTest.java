package org.elastos.carrier.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.elastos.carrier.webrtc.CallPeerRule.Action;
import org.junit.Test;

public class CallPeerRuleTest {
    @Test
    public void withoutACallEveryFriendIsHandled() {
        assertEquals(Action.HANDLE, CallPeerRule.decide(false, "b", "c", true));
        assertEquals(Action.HANDLE, CallPeerRule.decide(false, null, "c", false));
        assertEquals(Action.HANDLE, CallPeerRule.decide(true, null, "c", true));
    }

    @Test
    public void thePeerOfTheCallIsHandled() {
        // Screen sharing sends a new offer in the middle of a call.
        assertEquals(Action.HANDLE, CallPeerRule.decide(true, "b", "b", true));
        assertEquals(Action.HANDLE, CallPeerRule.decide(true, "b", "b", false));
    }

    @Test
    public void anotherFriendGetsBusyAndNothingElse() {
        assertEquals(Action.REPLY_BUSY, CallPeerRule.decide(true, "b", "c", true));
        assertEquals(Action.IGNORE, CallPeerRule.decide(true, "b", "c", false));
    }

    @Test
    public void aRingCountsForItsWindowOnly() {
        assertFalse(CallPeerRule.ringing(0, 5_000));
        assertTrue(CallPeerRule.ringing(1_000, 60_999));
        assertFalse(CallPeerRule.ringing(1_000, 61_000));
    }
}
