package org.elastos.carrier.webrtc;

/** How often a decline is sent again. Pure rules, no Android. */
final class DeclineRule {
    static final long RETRY_MS = 1_000L;
    static final long CONFIRM_WAIT_MS = 2_000L;
    static final int MAX_SENT = 4;

    private DeclineRule() {}

    /**
     * @param sent       how many times the decline went out so far
     * @param lastFailed the last try could not be sent (the friend is not connected yet)
     * @return wait before the next try, or -1 to stop
     */
    static long nextDelayMs(boolean confirmed, int sent, boolean lastFailed, long nowMs, long ringEndsAtMs) {
        if (confirmed || sent >= MAX_SENT) return -1;
        long delay = lastFailed ? RETRY_MS : CONFIRM_WAIT_MS;
        return nowMs + delay < ringEndsAtMs ? delay : -1;
    }
}
