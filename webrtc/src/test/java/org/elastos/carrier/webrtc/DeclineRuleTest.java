package org.elastos.carrier.webrtc;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DeclineRuleTest {
    @Test
    public void triesEverySecondUntilTheFriendIsConnected() {
        assertEquals(1_000, DeclineRule.nextDelayMs(false, 0, true, 10_000, 60_000));
        assertEquals(-1, DeclineRule.nextDelayMs(false, 0, true, 59_000, 60_000));
    }

    @Test
    public void sendsAgainUntilConfirmedFourTimesAtMost() {
        assertEquals(2_000, DeclineRule.nextDelayMs(false, 1, false, 10_000, 60_000));
        assertEquals(2_000, DeclineRule.nextDelayMs(false, 3, false, 10_000, 60_000));
        assertEquals(-1, DeclineRule.nextDelayMs(false, 4, false, 10_000, 60_000));
        assertEquals(-1, DeclineRule.nextDelayMs(true, 1, false, 10_000, 60_000));
    }

    @Test
    public void neverAfterTheRing() {
        assertEquals(-1, DeclineRule.nextDelayMs(false, 1, false, 58_500, 60_000));
    }
}
