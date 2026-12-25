package org.elastos.carrier.webrtc;

/**
 * Which friend's call messages belong to the call in progress. Pure rules, no Android.
 * One call has one peer, from the first offer until the call ends.
 */
final class CallPeerRule {
    /** A caller gives up 60 s after its offer, so an older ring no longer counts. */
    static final long RING_WINDOW_MS = 60_000L;

    enum Action {
        /** No call in progress, or a message of the call's own peer. */
        HANDLE,
        /** An offer from another friend during a call: answer "busy" to that friend. */
        REPLY_BUSY,
        /** Any other message from another friend during a call. */
        IGNORE
    }

    private CallPeerRule() {}

    static Action decide(boolean inCall, String callPeer, String from, boolean offer) {
        if (!inCall || callPeer == null || callPeer.isEmpty() || callPeer.equals(from)) {
            return Action.HANDLE;
        }
        return offer ? Action.REPLY_BUSY : Action.IGNORE;
    }

    /** Still ringing: not declined, and inside the caller's window. */
    static boolean ringing(long ringStartedAtMs, long nowMs) {
        return ringStartedAtMs > 0 && nowMs - ringStartedAtMs < RING_WINDOW_MS;
    }
}
