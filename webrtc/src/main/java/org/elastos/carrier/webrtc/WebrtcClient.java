/*
 * Copyright (c) 2018 Elastos Foundation
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.elastos.carrier.webrtc;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.elastos.carrier.Carrier;
import org.elastos.carrier.CarrierExtension;
import org.elastos.carrier.FriendInviteResponseHandler;
import org.elastos.carrier.exceptions.CarrierException;
import org.elastos.carrier.webrtc.call.CallHandler;
import org.elastos.carrier.webrtc.call.CallReason;
import org.elastos.carrier.webrtc.call.CallState;
import org.elastos.carrier.webrtc.exception.WebrtcException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.webrtc.Camera1Enumerator;
import org.webrtc.Camera2Enumerator;
import org.webrtc.CameraEnumerator;
import org.webrtc.DataChannel;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.Logging;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.SessionDescription;
import org.webrtc.StatsReport;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoCapturer;
import org.webrtc.VideoSink;
import org.webrtc.RendererCommon;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * Initial the Carrier Webrtc Client instance for webrtc call using carrier network.
 * <p>To use: create an instance of this object (registering a message handler) and
 * then invite the peer to join the call (inviteCall), if the peer accept (acceptCallInvite()), then
 * then peers can prepare the peerConnection by call initialCall(), after that,
 * the peers can exchange offer/answer.
 * <p>
 * Once the call is invited, the onCallInvited() callback with webrtc parameters is invoked,
 * Messages to other party (with local Ice candidates and answer SDP) can
 * be sent after Carrier connection is established.
 */
public class WebrtcClient extends CarrierExtension {
    private static final String TAG = "WebrtcClient";

    private static WebrtcClient INSTANCE;

    /**
     * Extra STUN/TURN entries merged after Carrier {@link #getTurnServerInfo()} (e.g. from app config).
     * Thread-safe; safe to call before {@link #createInstance(Context, Carrier, CallHandler, PeerConnectionParameters)}.
     */
    private static volatile List<PeerConnection.IceServer> supplementalIceServers = Collections.emptyList();
    private final Handler handler;
    private boolean initiator;
    private ConnectionState connectionState;
    private String remoteUserId;
    private String currentUserId;
    private Carrier carrier;
    private FriendInviteResponseHandler friendInviteResponseHandler;
    private CallHandler callHandler;
    private CallState callState;
    private Context context;
    private EglBase eglBase;
    private CarrierPeerConnectionClient carrierPeerConnectionClient;
    private final CarrierPeerConnectionClient.PeerConnectionParameters defaultPeerConnectionParameters;
    private CarrierPeerConnectionClient.PeerConnectionParameters peerConnectionParameters;
    private SignalingParameters signalingParameters;
    private ProxyVideoSink localProxyVideoSink = new ProxyVideoSink();
    private ProxyVideoSink remoteProxyVideoSink = new ProxyVideoSink();
    private List<VideoSink> remoteSinks = Arrays.asList(new ProxyVideoSink[]{remoteProxyVideoSink});
    private SurfaceViewRenderer localVideoRenderer;
    private SurfaceViewRenderer remoteVideoRenderer;
    private SessionDescription remoteSdp;
    private boolean callInitialed = false;
    private List<IceCandidate> remoteIceList;
    private boolean offerAudioEnabled = true;
    private boolean pendingOfferAudioEnabled = true;
    private boolean pendingOfferVideoEnabled = true;
    private boolean pendingOfferDataEnabled = false;
    // Per-call signalling identifier. For outgoing calls we generate a UUID at makeCall();
    // for incoming calls we capture it from the remote offer in handleOffer(). It is then
    // echoed on every signalling message (offer/answer/candidate/bye) so peers — notably
    // the iOS CallKit-based client — can match each message to the correct call session.
    private String currentCallId;
    /** Set by the app so the Carrier offer, push, and socket room share one id. */
    private String preparedOutgoingCallId;
    private String ringingSentForCallId;
    /** Counts peer connections, so a late event of a closed one never ends the next call. */
    private volatile int connectionSerial;
    /** When the incoming call began to ring (elapsedRealtime); 0 when nothing rings. */
    private volatile long ringStartedAtMs;
    /** The connection reported an error; the app may already have closed its screen. */
    private volatile boolean connectionFailed;
    /** The ringing call's offer, for an app that is closed and started again meanwhile. */
    private final KeptOffer keptOffer;

    /** App-owned authenticated transport for one call; media stays in this SDK. */
    public interface SignalingTransport {
        void send(String peer, String message) throws CarrierException;
    }
    private static final class ExternalSignaling {
        final String callId;
        final String peer;
        final SignalingTransport transport;

        ExternalSignaling(String callId, String peer, SignalingTransport transport) {
            this.callId = callId;
            this.peer = peer;
            this.transport = transport;
        }
    }
    private volatile ExternalSignaling externalSignaling;
    private final ArrayDeque<String> carrierOfferSignals = new ArrayDeque<>();

    public synchronized void setExternalSignaling(String callId, String peer, SignalingTransport transport) {
        if (TextUtils.isEmpty(callId) || TextUtils.isEmpty(peer) || transport == null)
            throw new IllegalArgumentException("A call binding and transport are required");
        externalSignaling = new ExternalSignaling(callId, peer, transport);
    }

    public synchronized void clearExternalSignaling(String callId) {
        if (externalSignaling != null && externalSignaling.callId.equals(callId)) externalSignaling = null;
    }

    /** Reuse the existing peer connection when the Carrier attempt never rang. */
    public void moveOutgoingSignaling(String callId, String peer, SignalingTransport transport) throws CarrierException {
        synchronized (sendLock) {
            setExternalSignaling(callId, peer, transport);
            if (callId.equals(currentCallId)) {
                for (String message : carrierOfferSignals) transport.send(peer, message);
            }
            carrierOfferSignals.clear();
        }
    }

    /** The app verifies the RSP envelope before calling this. Never accepts another peer/call. */
    public void receiveExternalSignal(String from, String message) {
        if (message == null || message.length() > 65536) return;
        handler.post(() -> {
            try {
                JSONObject json = new JSONObject(message);
                ExternalSignaling binding = externalSignaling;
                if (binding == null || !binding.peer.equals(from)
                        || !binding.callId.equals(json.optString("callId"))) return;
                remoteUserId = from;
                onCarrierMessage(message, from);
            } catch (JSONException ignored) { }
        });
    }

    private void sendSignaling(String peer, String message) throws CarrierException {
        ExternalSignaling binding = externalSignaling;
        if (binding != null && binding.peer.equals(peer)) {
            try {
                if (new JSONObject(message).optString("callId").equals(binding.callId)) {
                    binding.transport.send(peer, message);
                    return;
                }
            } catch (JSONException ignored) { }
        }
        if (initiator && currentCallId != null) {
            try {
                JSONObject signal = new JSONObject(message);
                String type = signal.optString("type");
                if (currentCallId.equals(signal.optString("callId"))) {
                    synchronized (sendLock) {
                        if ("offer".equals(type)) carrierOfferSignals.clear();
                        if (("offer".equals(type) || "candidate".equals(type)) && carrierOfferSignals.size() < 256)
                            carrierOfferSignals.addLast(message);
                    }
                }
            } catch (JSONException ignored) { }
        }
        inviteFriend(peer, message, friendInviteResponseHandler);
    }

    /**
     * Pace Carrier inviteFriend sends. A new invite to the same peer can replace an
     * in-flight one — so answer/offer SDP must be alone on the wire before candidates.
     */
    private final Object sendLock = new Object();
    private final ArrayDeque<String> sendQueue = new ArrayDeque<>();
    private boolean sendPumpScheduled = false;
    private long lastInviteSendAtMs = 0L;
    /** Candidates must not send before this time (lets SDP invite finish delivering). */
    private long candidatesAllowedAtMs = 0L;
    private static final long MIN_INVITE_SEND_GAP_MS = 350L;
    private static final long POST_SDP_BEFORE_CANDIDATES_MS = 1600L;
    private static final long CANDIDATE_BATCH_DELAY_MS = 200L;
    private static final long ANSWER_RETRY_MS = 1000L;
    private final List<IceCandidate> pendingLocalCandidates = new ArrayList<>();
    private final Runnable flushCandidatesRunnable = this::flushPendingLocalCandidates;
    private final Runnable sendPumpRunnable = () -> {
        synchronized (sendLock) {
            sendPumpScheduled = false;
            pumpSendQueueLocked();
        }
    };

    private WebrtcClient(Context context,
                         Carrier carrier,
                         CallHandler callHandler,
                         CarrierPeerConnectionClient.PeerConnectionParameters peerConnectionParameters)
            throws WebrtcException {
        super(carrier);
        try {
            registerExtension();
            this.currentUserId = carrier.getUserId();
        } catch (CarrierException e) {
            throw new WebrtcException("Carrier extension registered error.");
        }
        this.carrier = carrier;
        this.context = context;
        this.callHandler = callHandler;
        this.friendInviteResponseHandler = new CarrierMessageObserver();
        this.keptOffer = new KeptOffer(context.getNoBackupFilesDir());
        // Drops a kept call whose ring window is over.
        keptOffer.load(null, System.currentTimeMillis());
        this.callState = CallState.INIT;
        this.defaultPeerConnectionParameters = peerConnectionParameters != null
                ? peerConnectionParameters
                : PeerConnectionParametersBuilder.builder().build();
        this.peerConnectionParameters = this.defaultPeerConnectionParameters;
        final HandlerThread handlerThread = new HandlerThread(TAG);
        handlerThread.start();
        this.handler = new Handler(handlerThread.getLooper());
    }

    public static WebrtcClient createInstance(@NonNull Context context,
                                              @NonNull Carrier carrier,
                                              @Nullable CallHandler callHandler,
                                              @Nullable CarrierPeerConnectionClient.PeerConnectionParameters peerConnectionParameters) {
        synchronized (WebrtcClient.class) {
            try {
                if (INSTANCE == null) {
                    INSTANCE = new WebrtcClient(context, carrier, callHandler, peerConnectionParameters);
                    Log.d(TAG, "initialize: success");
                }
            } catch (WebrtcException e) {
                Log.e(TAG, "Create webrtc client error " + e.getMessage());
            }
        }
        return INSTANCE;
    }

    public static WebrtcClient getInstance() {
        return INSTANCE;
    }

    /**
     * Sets ICE servers merged after those from the Carrier network on each call to {@link #getIceServers()}.
     *
     * @param servers may be null or empty to clear; entries are copied and held until replaced.
     */
    public static void setSupplementalIceServers(@Nullable List<PeerConnection.IceServer> servers) {
        synchronized (WebrtcClient.class) {
            if (servers == null || servers.isEmpty()) {
                supplementalIceServers = Collections.emptyList();
            } else {
                supplementalIceServers = Collections.unmodifiableList(new ArrayList<>(servers));
            }
        }
    }

    /**
     * if this is a passive call
     * @return
     */
    public boolean isInitiator() {
        return initiator;
    }

    /**
     * Make call to remote peer. And remote peer could choose to accept this
     * call inviation, or hangup (reject) the calll invatation.
     *
     * @param peerAddress The remote peer to which the call is going to make with.
     */
    public void makeCall(String peerAddress) throws WebrtcException {
        makeCall(peerAddress, defaultPeerConnectionParameters.videoCallEnabled);
    }

    /**
     * Make call to remote peer with explicit video intent.
     *
     * @param peerAddress The remote peer to call.
     * @param videoEnabled true for video call, false for audio-only call.
     */
    public void makeCall(String peerAddress, boolean videoEnabled) throws WebrtcException {
        makeCall(peerAddress, true, videoEnabled,
                defaultPeerConnectionParameters.dataChannelParameters != null);
    }

    /**
     * Make call to remote peer with explicit media intent.
     *
     * @param peerAddress The remote peer to call.
     * @param audioEnabled true to advertise audio.
     * @param videoEnabled true to capture/send/receive video.
     * @param dataEnabled true to enable the data channel.
     */
    public void makeCall(String peerAddress, boolean audioEnabled, boolean videoEnabled, boolean dataEnabled)
            throws WebrtcException {
        if (peerAddress == null) {
            throw new IllegalArgumentException("Invalid remote address");
        }
        if (peerAddress.equals(currentUserId)) {
            throw new IllegalArgumentException("PeerAddress is current node address");
        }

        this.initiator = true;
        this.remoteUserId = peerAddress;
        this.offerAudioEnabled = audioEnabled;
        this.peerConnectionParameters = copyPeerConnectionParameters(
                defaultPeerConnectionParameters, videoEnabled, dataEnabled);
        // Fresh UUID identifies this call on the wire. Uppercase + hyphens matches the
        // format the iOS CallKit-based client uses for its own callIds.
        // A prepared id keeps the push payload and the socket room on the same call.
        if (!TextUtils.isEmpty(preparedOutgoingCallId)) {
            this.currentCallId = preparedOutgoingCallId;
        } else {
            this.currentCallId = UUID.randomUUID().toString().toUpperCase();
        }

        // make call, just send offer to remote peer
        this.setCallState(CallState.CONNECTING);
        initialCall();
        // create offer
        carrierPeerConnectionClient.createOffer();
    }

    /**
     * Take up a call that rang before the app was closed and started again, so that
     * {@link #answerCall()} works. The app shows the call; no callback is made.
     *
     * @return true if this call is ready to be answered
     */
    public synchronized boolean restoreIncomingCall(String callId) {
        if (TextUtils.isEmpty(callId) || externalSignaling != null) return false;
        if (isInCall()) {
            return callState == CallState.RINGING && callId.equalsIgnoreCase(currentCallId) && remoteSdp != null;
        }
        long now = System.currentTimeMillis();
        KeptOffer.Call kept = keptOffer.load(callId, now);
        if (kept == null) return false;
        try {
            JSONObject offer = new JSONObject(kept.messages.get(0));
            remoteUserId = kept.peer;
            currentCallId = kept.callId;
            // The caller already knows that this phone rang.
            ringingSentForCallId = kept.callId;
            ringStartedAtMs = SystemClock.elapsedRealtime() - (now - kept.receivedAtMs);
            takeOffer(offer);
            setCallState(CallState.RINGING);
            remoteIceList = null;
            for (int i = 1; i < kept.messages.size(); i++) {
                handleCandidate(new JSONObject(kept.messages.get(i)));
            }
            Log.d(TAG, "restoreIncomingCall: " + callId + ", " + kept.messages.size() + " messages");
            return true;
        } catch (JSONException e) {
            Log.e(TAG, "restoreIncomingCall: invalid signal");
            keptOffer.clear();
            return false;
        }
    }

    /** The offer's description and media, for {@link #answerCall()}. */
    private void takeOffer(JSONObject json) {
        remoteSdp = new SessionDescription(SessionDescription.Type.fromCanonicalForm("offer"),
                json.optString(MessageKey.sdp.name(), ""));
        pendingOfferAudioEnabled = hasOption(json, "audio");
        pendingOfferVideoEnabled = hasOption(json, "video");
        pendingOfferDataEnabled = hasOption(json, "data");
    }

    private static boolean hasOption(JSONObject json, String option) {
        JSONArray options = json.optJSONArray(MessageKey.options.name());
        for (int i = 0; options != null && i < options.length(); i++) {
            if (option.equalsIgnoreCase(options.optString(i, ""))) return true;
        }
        return false;
    }

    /**
     * Answer the call.
     */
    public void answerCall() {
        if (remoteSdp == null) {
            Log.e(TAG, "answerCall: no remote offer SDP (stale bye may have cleared it) — abort");
            throw new IllegalStateException("answerCall: no remote offer SDP");
        }
        keptOffer.clear();
        this.initiator = false;
        this.setCallState(CallState.CONNECTING);
        this.peerConnectionParameters = copyPeerConnectionParameters(
                defaultPeerConnectionParameters, pendingOfferVideoEnabled, pendingOfferDataEnabled);

        initialCall();
        // set remote sdp
        carrierPeerConnectionClient.setRemoteDescription(remoteSdp);
        // create answer
        carrierPeerConnectionClient.createAnswer();
    }

    /**
     * Hangup/reject the call invitation.
     */
    public void rejectCall() throws WebrtcException {
        ringStartedAtMs = 0L;
        keptOffer.clear();
        clearSendQueue();
        sendByeImmediate(CallReason.REJECT);
    }

    /**
     * Decline a call this client holds no state for: the app was closed while it rang and
     * has just started again. The same message as {@link #rejectCall()}, sent again until the
     * caller's side confirms it, and only while the call can still be ringing.
     *
     * @param ringLeftMs how long the caller still waits
     */
    public void declineCall(String peer, String callId, long ringLeftMs) {
        if (keptOffer.load(callId, System.currentTimeMillis()) != null) keptOffer.clear();
        if (TextUtils.isEmpty(peer) || TextUtils.isEmpty(callId) || ringLeftMs <= 0) return;
        JSONObject json = new JSONObject();
        jsonPut(json, MessageKey.type.name(), MessageType.BYE.getValue());
        jsonPut(json, MessageKey.callId.name(), callId);
        jsonPut(json, MessageKey.reason.name(), CallReason.REJECT.getValue());
        new Decline(peer, json.toString(), SystemClock.elapsedRealtime() + ringLeftMs).run();
    }

    private final class Decline implements Runnable, FriendInviteResponseHandler {
        private final String peer;
        private final String message;
        private final long ringEndsAtMs;
        private volatile boolean confirmed;
        private int sent;

        Decline(String peer, String message, long ringEndsAtMs) {
            this.peer = peer;
            this.message = message;
            this.ringEndsAtMs = ringEndsAtMs;
        }

        @Override
        public void run() {
            if (confirmed) return;
            boolean failed = false;
            try {
                inviteFriend(peer, message, this);
                sent++;
                Log.d(TAG, "decline sent, " + sent);
            } catch (CarrierException e) {
                failed = true;
                Log.d(TAG, "decline not sent yet: " + e.getMessage());
            }
            long delay = DeclineRule.nextDelayMs(confirmed, sent, failed,
                    SystemClock.elapsedRealtime(), ringEndsAtMs);
            if (delay >= 0) handler.postDelayed(this, delay);
        }

        @Override
        public void onReceived(String from, int status, String reason, String data) {
            confirmed = true;
            Log.d(TAG, "decline confirmed");
        }
    }

    public CallState getCallState() {
        return this.callState;
    }

    /**
     * Get remote peer address
     *
     * @return {@link String} remote peer address.
     */
    public String getPeerAddress() {
        return this.remoteUserId;
    }

    /**
     * Call before {@link #makeCall} so every retry reuses the same id.
     */
    public void prepareOutgoingCallId(String callId) {
        this.preparedOutgoingCallId = callId;
    }

    public String getCurrentCallId() {
        return currentCallId;
    }

    public void hangupCall() {
        this.setCallState(CallState.INIT);
        // Drop queued answer/candidates; bye must not sit behind them or be cleared.
        clearSendQueue();
        sendByeImmediate(CallReason.NORMAL_HANGUP);
        disconnectFromCallInternal();
        // Keep the singleton HandlerThread alive. quit() used to break every
        // subsequent makeCall/answerCall until process restart.
    }

    public void renderVideo(SurfaceViewRenderer localRenderer, SurfaceViewRenderer remoteRenderer) {
        renderVideo(localRenderer, remoteRenderer, null);
    }

    /**
     * @param remoteEvents optional; used to adapt layout for landscape screen-share
     *                     frames (width &gt; height) on a portrait phone.
     */
    public void renderVideo(SurfaceViewRenderer localRenderer, SurfaceViewRenderer remoteRenderer,
                            RendererCommon.RendererEvents remoteEvents) {
        if (localRenderer == null || remoteRenderer == null)
            throw new IllegalArgumentException("Invalid video render");

        this.localVideoRenderer = localRenderer;
        this.remoteVideoRenderer = remoteRenderer;
        if (this.eglBase == null) {
            this.eglBase = EglBase.create();
        }
        try {
            this.localVideoRenderer.init(eglBase.getEglBaseContext(), null);
        } catch (IllegalStateException e) {
            Log.w(TAG, "renderVideo: local renderer already initialized, skipping init", e);
        }
        try {
            this.remoteVideoRenderer.init(eglBase.getEglBaseContext(), remoteEvents);
        } catch (IllegalStateException e) {
            Log.w(TAG, "renderVideo: remote renderer already initialized, skipping init", e);
        }
        swapVideoRenderer(false);
    }

    public void swapVideoRenderer(boolean isSwap) {
        localProxyVideoSink.setTarget(isSwap ? remoteVideoRenderer : localVideoRenderer);
        remoteProxyVideoSink.setTarget(isSwap ? localVideoRenderer : remoteVideoRenderer);
        remoteVideoRenderer.setMirror(isSwap);
        localVideoRenderer.setMirror(!isSwap);
    }

    public void switchCamera() {
        if (carrierPeerConnectionClient != null)
            carrierPeerConnectionClient.switchCamera();
    }

    public void setResolution(int width, int height, int fps) {
        if (carrierPeerConnectionClient != null)
            carrierPeerConnectionClient.changeCaptureFormat(width, height, fps);
    }

    public void setAudioEnable(boolean enable) {
        if (carrierPeerConnectionClient != null)
            carrierPeerConnectionClient.setAudioEnabled(enable);
    }

    public void setVideoEnable(boolean enable) {
        if (carrierPeerConnectionClient != null)
            carrierPeerConnectionClient.setVideoEnabled(enable);
    }

    public void setDataEnable(boolean enable) {
        if (carrierPeerConnectionClient != null) {
            carrierPeerConnectionClient.setDataChannelEnabled(enable);
        }
    }

    public void setMediaEnable(boolean video, boolean audio, boolean data) {
        setVideoEnable(video);
        setAudioEnable(audio);
        setDataEnable(data);
    }

    /**
     * send data
     * @param byteBuffer message content
     * @param binary binary file or plain text
     */
    public void sendMessage(ByteBuffer byteBuffer, boolean binary) throws WebrtcException {
        if (byteBuffer == null) {
            throw new IllegalArgumentException("byteBuffer can not be null");
        }
        if (carrierPeerConnectionClient == null) {
            throw new IllegalArgumentException("carrierPeerConnectionClient is null");
        }
        if (carrierPeerConnectionClient != null) {
            carrierPeerConnectionClient.sendMessage(new DataChannel.Buffer(byteBuffer, binary));
        }
    }

    @Override
    protected void finalize() throws Throwable {
        super.finalize();
    }

    /**
     * override CarrierExtension.onFriendInvite
     *
     * @param carrier
     * @param from
     * @param data
     */
    @Override
    protected void onFriendInvite(Carrier carrier, String from, String data) {
        try {
            replyFriendInvite(from, 0, "", "");
        } catch (Exception e) {
            Log.e(TAG, "onFriendInvite: ", e);
        }
        if (data != null && (data.contains("msg") ||  data.contains("type"))) {
            if (externalSignaling != null) return;
            if (isForCurrentPeer(from, data)) onCarrierMessage(data, from);
        }
    }

    /** A call has one peer. Another friend's offer gets "busy"; the call in progress goes on. */
    private boolean isForCurrentPeer(String from, String data) {
        JSONObject json;
        try {
            json = new JSONObject(data);
        } catch (JSONException e) {
            Log.e(TAG, "onFriendInvite: invalid signal");
            return false;
        }
        boolean offer = MessageType.OFFER == MessageType.getType(json.optString(MessageKey.type.name(), ""));
        switch (CallPeerRule.decide(isInCall(), remoteUserId, from, offer)) {
            case HANDLE:
                return true;
            case REPLY_BUSY:
                Log.d(TAG, "offer from another friend during a call: busy");
                sendBusy(from, json.optString(MessageKey.callId.name(), ""));
                return false;
            default:
                Log.d(TAG, "message from another friend during a call: ignored");
                return false;
        }
    }

    private boolean isInCall() {
        switch (callState) {
            case CONNECTING:
            case ACTIVE:
                return !connectionFailed;
            case RINGING:
                return CallPeerRule.ringing(ringStartedAtMs, SystemClock.elapsedRealtime());
            default:
                return false;
        }
    }

    private void sendBusy(String peer, String callId) {
        JSONObject json = new JSONObject();
        jsonPut(json, MessageKey.type.name(), MessageType.BYE.getValue());
        if (!TextUtils.isEmpty(callId)) jsonPut(json, MessageKey.callId.name(), callId);
        jsonPut(json, MessageKey.reason.name(), "busy");
        try {
            inviteFriend(peer, json.toString(), friendInviteResponseHandler);
        } catch (CarrierException e) {
            Log.e(TAG, "sendBusy: " + e.getMessage());
        }
    }

    // Put a |key|->|value| mapping in |json|.
    private static void jsonPut(JSONObject json, String key, Object value) {
        try {
            json.put(key, value);
        } catch (JSONException e) {
            throw new RuntimeException(e);
        }
    }

    private void setCallState(CallState callState) {
        this.callState = callState;
    }

    // accept the call invite and then send the offer.
    private void initialCall() {
        callInitialed = true;
        connectionFailed = false;
        connectionState = ConnectionState.NEW;
        List<PeerConnection.IceServer> iceServers = getIceServers();
        signalingParameters = new SignalingParameters(
                iceServers, initiator, remoteUserId, null, null);
        if (!signalingParameters.initiator
                && signalingParameters.offerSdp == null) {
            Log.w(TAG, "No offer SDP from the caller.");
        }
        connectionState = ConnectionState.CONNECTED;
        // init PeerConnection
        initialWebrtc();
        // Fire connection and signaling parameters events.
        initialCallInternal();
    }

    private List<PeerConnection.IceServer> getIceServers() {
        if (externalSignaling != null) return new ArrayList<>(supplementalIceServers);
        TurnServerInfo turnServerInfo = null;
        try {
            turnServerInfo = getTurnServerInfo();
        } catch (CarrierException e) {
            Log.e(TAG, "Get Turn server from carrier network error.");
        }
        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        if (turnServerInfo != null) {
            iceServers.add(PeerConnection.IceServer.builder("stun:" + turnServerInfo.getServer() + ":" + turnServerInfo.getPort()).setUsername(turnServerInfo.getUsername()).setPassword(turnServerInfo.getPassword()).createIceServer());
            iceServers.add(PeerConnection.IceServer.builder("turn:" + turnServerInfo.getServer() + ":" + turnServerInfo.getPort()).setUsername(turnServerInfo.getUsername()).setPassword(turnServerInfo.getPassword()).createIceServer());
        }
        List<PeerConnection.IceServer> extra = supplementalIceServers;
        if (extra != null && !extra.isEmpty()) {
            iceServers.addAll(extra);
        }
        return iceServers;
    }

    // Disconnect from call and send bye messages - runs on a local looper thread.
    private void disconnectFromCallInternal() {
        callInitialed = false;
        connectionFailed = false;
        ringStartedAtMs = 0L;
        keptOffer.clear();
        Log.d(TAG, "Disconnect. Connection state: " + connectionState);
        if (connectionState == ConnectionState.CONNECTED) {
            Log.d(TAG, "Closing call.");
        }
        this.setCallState(CallState.INIT);
        connectionState = ConnectionState.CLOSED;
        clearSendQueue();
        release();
        // Fresh sinks for the next call — previous targets/EGL may be released.
        localProxyVideoSink = new ProxyVideoSink();
        remoteProxyVideoSink = new ProxyVideoSink();
        remoteSinks = Arrays.asList(new VideoSink[]{remoteProxyVideoSink});
        peerConnectionParameters = defaultPeerConnectionParameters;
        currentCallId = null;
        synchronized (sendLock) { carrierOfferSignals.clear(); }
        preparedOutgoingCallId = null;
        ringingSentForCallId = null;
        remoteSdp = null;
        remoteIceList = null;
    }

    private void release() {
        try {
            remoteProxyVideoSink.setTarget(null);
            localProxyVideoSink.setTarget(null);
            if (localVideoRenderer != null) {
                localVideoRenderer.release();
                localVideoRenderer = null;
            }
            if (remoteVideoRenderer != null) {
                remoteVideoRenderer.release();
                remoteVideoRenderer = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "release video renderer error: ", e);
        }
        try {
            if (carrierPeerConnectionClient != null) {
                carrierPeerConnectionClient.close();
                carrierPeerConnectionClient = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "release carrier peer connection error: ", e);
        }
        try {
            if (eglBase != null) {
                eglBase.release();
                eglBase = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "release: Eglbase error", e);
        }
    }

    // Send local offer SDP to the other participant.
    private void sendOfferSdp(final SessionDescription sdp) {
        if (connectionState != ConnectionState.CONNECTED && connectionState != ConnectionState.NEW) {
            Log.e(TAG, "sendOfferSdp: Sending offer SDP in non connected state.");
            return;
        }

        sendOffer(sdp, offerAudioEnabled, peerConnectionParameters.videoCallEnabled, peerConnectionParameters.dataChannelParameters != null);
    }

    // Send local answer SDP to the other participant.
    private void sendAnswerSdp(final SessionDescription sdp) {
        sendAnswer(sdp);
    }

    // Send Ice candidate to the other participant.
    private void sendLocalIceCandidate(final IceCandidate candidate) {
        if (initiator) {
            // Call initiator sends ice candidates to peer.
            if (connectionState != ConnectionState.CONNECTED && connectionState != ConnectionState.NEW) {
                Log.e(TAG, "sendLocalIceCandidate: Sending ICE candidate in non connected state.");
                return;
            }
            sendCandidate(candidate);
        } else {
            // Call receiver sends ice candidates to peer.
            sendCandidate(candidate);
        }
    }

    // Send removed Ice candidates to the other participant.
    private void sendLocalIceCandidateRemovals(final IceCandidate[] candidates) {
        if (initiator) {
            // Call initiator sends ice candidates to peer.
            if (connectionState != ConnectionState.CONNECTED && connectionState != ConnectionState.NEW) {
                Log.e(TAG, "sendLocalIceCandidateRemovals: Sending ICE candidate removals in non connected state.");
                return;
            }
            sendRemovalCandidates(candidates);
        } else {
            // Call receiver sends ice candidates to peer.
            sendRemovalCandidates(candidates);
        }
    }

    private void initialWebrtc() {
        if (eglBase == null) {
            eglBase = EglBase.create();
        }
        connectionSerial++;
        // Create peer connection client.
        carrierPeerConnectionClient = new CarrierPeerConnectionClient(
                context, getIceServers(), eglBase, peerConnectionParameters, new PCEvents(), callHandler);
        PeerConnectionFactory.Options options = new PeerConnectionFactory.Options();
        carrierPeerConnectionClient.createPeerConnectionFactory(options);
    }

    private void handleOffer(JSONObject json, String from) {
        Log.d(TAG, "handleOffer: ");
        if (json == null) {
            Log.e(TAG, "handleOffer: error, json message is null");
            return;
        }
        String sdpStr = json.optString(MessageKey.sdp.name(), "");
        SessionDescription sdp = new SessionDescription(
                SessionDescription.Type.fromCanonicalForm("offer"), sdpStr
        );
        String offerCallId = json.optString(MessageKey.callId.name(), "");

        boolean audio = hasOption(json, "audio");
        boolean video = hasOption(json, "video");
        boolean data = hasOption(json, "data");

        // Mid-call renegotiation (JS peer screen-share start/stop). ANY offer
        // while our PC is live must answer in place — falling through to
        // onInvite re-arms ringing and never binds the share (seen 2026-08-21:
        // share toggle arrived as offer + onInvite, video still recvonly → black).
        boolean sameCall = !TextUtils.isEmpty(offerCallId)
                && !TextUtils.isEmpty(currentCallId)
                && offerCallId.equalsIgnoreCase(currentCallId);
        boolean live = callState == CallState.ACTIVE || callState == CallState.CONNECTING;
        boolean livePc = live && callInitialed && carrierPeerConnectionClient != null;
        if (livePc && !from.equals(remoteUserId)) {
            // Only a failed connection gets here (see isInCall): close it, then ring.
            disconnectFromCallInternal();
            sameCall = false;
            livePc = false;
        }
        if (livePc) {
            Log.d(TAG, "handleOffer: renegotiation for live call offerId=" + offerCallId
                    + " currentId=" + currentCallId + " sameCall=" + sameCall
                    + " audio=" + audio + " video=" + video
                    + " sdpHasVideo=" + sdpStr.contains("m=video")
                    + " sdpVideoRecvOnly=" + sdpLooksVideoRecvOnly(sdpStr));
            if (!TextUtils.isEmpty(offerCallId) && !sameCall) {
                currentCallId = offerCallId;
            }
            remoteSdp = sdp;
            if (video || sdpStr.contains("m=video")) {
                pendingOfferVideoEnabled = true;
            }
            carrierPeerConnectionClient.applyRenegotiationOffer(sdp);
            try {
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                for (int delayMs : new int[]{300, 800, 1500}) {
                    h.postDelayed(() -> {
                        try {
                            if (carrierPeerConnectionClient != null) {
                                carrierPeerConnectionClient.bindRemoteVideoTrack();
                            }
                        } catch (Exception e) {
                            Log.w(TAG, "handleOffer: rebind remote video after renegotiation", e);
                        }
                    }, delayMs);
                }
            } catch (Exception ignored) {
            }
            return;
        }

        // Duplicate offer for a still-ringing call (store-and-forward replay).
        if (sameCall && callState == CallState.RINGING) {
            Log.d(TAG, "handleOffer: duplicate offer for pending call " + offerCallId + "; dropping");
            return;
        }

        // New incoming call.
        synchronized (this) {
            remoteUserId = from;
            ringStartedAtMs = SystemClock.elapsedRealtime();
            this.currentCallId = TextUtils.isEmpty(offerCallId) ? null : offerCallId;
            takeOffer(json);
            keptOffer.keep(from, currentCallId, System.currentTimeMillis(), json.toString());
            this.setCallState(CallState.RINGING);
            signalingParameters = new SignalingParameters(getIceServers(), false, remoteUserId, null, null);
        }
        sendRingingOnce(this.currentCallId);
        callHandler.onInvite(remoteUserId, audio, video, data);
    }

    /** Once per callId, on the Carrier channel, before the call UI is shown. */
    private void sendRingingOnce(String callId) {
        if (TextUtils.isEmpty(callId) || TextUtils.isEmpty(remoteUserId)) {
            return;
        }
        if (callId.equalsIgnoreCase(ringingSentForCallId)) {
            return;
        }
        ringingSentForCallId = callId;
        JSONObject json = new JSONObject();
        jsonPut(json, MessageKey.type.name(), MessageType.EVENT.getValue());
        jsonPut(json, "event", "ringing");
        jsonPut(json, MessageKey.callId.name(), callId);
        try {
            sendSignaling(remoteUserId, json.toString());
            Log.d(TAG, "sendRinging " + callId);
        } catch (CarrierException e) {
            Log.e(TAG, "sendRinging failed", e);
        }
    }

    private void handleEvent(JSONObject json) {
        if (!isCurrentCallMessage(json)) {
            return;
        }
        String event = json.optString("event", "");
        if ("ringing".equalsIgnoreCase(event) && callHandler != null) {
            callHandler.onRemoteRinging(json.optString(MessageKey.callId.name(), currentCallId));
        }
    }

    private static boolean sdpLooksVideoRecvOnly(String sdp) {
        if (sdp == null || !sdp.contains("m=video")) {
            return false;
        }
        int v = sdp.indexOf("m=video");
        int next = sdp.indexOf("\nm=", v + 1);
        if (next < 0) {
            next = sdp.indexOf("\r\nm=", v + 1);
        }
        String block = next < 0 ? sdp.substring(v) : sdp.substring(v, next);
        return block.contains("a=recvonly")
                && !block.contains("a=sendrecv")
                && !block.contains("a=sendonly");
    }

    private void handleAnswer(JSONObject json) {
        Log.d(TAG, "handleAnswer: ");
        if (json == null) {
            Log.e(TAG, "handleAnswer: error, json message is null");
            return;
        }
        if (carrierPeerConnectionClient == null) {
            Log.w(TAG, "handleAnswer: no call to answer");
            return;
        }
        String sdpStr = json.optString(MessageKey.sdp.name(), "");
        SessionDescription sdp = new SessionDescription(
                SessionDescription.Type.fromCanonicalForm("answer"), sdpStr
        );
        remoteSdp = sdp;
        // set remote sdp
        carrierPeerConnectionClient.setRemoteDescription(sdp);
        callHandler.onAnswer();
    }

    private void handleCandidate(JSONObject json) {
        if (json == null) {
            Log.e(TAG, "handleCandidate: handle candidate error, json message is null");
            return;
        }

        try {
            // handle candidate from json message
            JSONArray array = json.optJSONArray(MessageKey.candidates.name());
            if (array != null && array.length() > 0) {
                for (int i = 0; i < array.length(); i++) {
                    JSONObject cJson = array.optJSONObject(i);
                    if (callInitialed) {
                        carrierPeerConnectionClient.addRemoteIceCandidate(toJavaCandidate(cJson));
                    } else {
                        if (remoteIceList == null) {
                            remoteIceList = new ArrayList<>();
                        }
                        Log.e(TAG, "handleCandidate: cache ice candidate");
                        remoteIceList.add(toJavaCandidate(cJson));
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "handleCandidate: ", e);
        }
    }

    private void handleCandidateRemoval(JSONObject json) {
        if (json == null) {
            Log.e(TAG, "handleCandidateRemoval: handle candidate-removal error, json message is null");
            return;
        }

        try {
            // handle candidate removal from json message
            JSONArray array = json.optJSONArray(MessageKey.candidates.name());
            if (array != null && array.length() > 0) {
                IceCandidate[] candidates = new IceCandidate[array.length()];
                for (int i = 0; i < array.length(); i++) {
                    JSONObject cJson = array.optJSONObject(i);
                    candidates[i] = toJavaCandidate(cJson);
                }
                carrierPeerConnectionClient.removeRemoteIceCandidates(candidates);
            }
        } catch (Exception e) {
            Log.e(TAG, "handleCandidate: ", e);
        }
    }

    private void handleBye(JSONObject json) {
        // Late bye from a previous call must not tear down a new ringing/connecting call —
        // that cleared remoteSdp and made answerCall produce candidates with no answer SDP.
        if (!isCurrentCallMessage(json)) {
            String byeId = json != null ? json.optString(MessageKey.callId.name(), "") : "";
            Log.w(TAG, "handleBye: ignore stale bye callId=" + byeId + " current=" + currentCallId);
            return;
        }
        CallReason callReason = null;
        if (json != null) {
            int reason = json.optInt(MessageKey.reason.name());
            callReason = CallReason.valueOf(reason);
            Log.d(TAG, "handleBye: reason -> " + callReason);
        }
        if (callReason == null) {
            callReason = CallReason.NORMAL_HANGUP;
        }
        Log.d(TAG, "handleBye: " + callReason);
        this.setCallState(CallState.INIT);
        disconnectFromCallInternal();
        callHandler.onEndCall(callReason);
    }

    /** True if message has no callId, we have no current call, or callIds match. */
    private boolean isCurrentCallMessage(JSONObject json) {
        if (json == null) {
            return true;
        }
        String msgCallId = json.optString(MessageKey.callId.name(), "");
        if (TextUtils.isEmpty(msgCallId) || TextUtils.isEmpty(currentCallId)) {
            return true;
        }
        return msgCallId.equalsIgnoreCase(currentCallId);
    }

    private void handleReject() {
        Log.d(TAG, "handleReject: ");
        this.setCallState(CallState.INIT);
        callHandler.onEndCall(CallReason.REJECT);
    }

    // --------------------------------------------------------------------
    // CarrierChannelEvents interface implementation.
    // All events are called by CarrierChannelClient on a local looper thread
    // (passed to Carrier client constructor).
    private void onCarrierMessage(final String msg, String from) {
        try {
            JSONObject json = new JSONObject(msg);
            String type = json.optString(MessageKey.type.name(), "");
            MessageType messageType = MessageType.getType(type);
            if (messageType == null) {
                Log.e(TAG, "onCarrierMessage: handle call message error, type is invalid");
                return;
            }
            Log.d(TAG, "onCarrierMessage: handle message -> " + messageType);
            switch (messageType) {
                case OFFER:
                    handleOffer(json, from);
                    break;
                case ANSWER:
                    if (!isCurrentCallMessage(json)) {
                        Log.w(TAG, "onCarrierMessage: ignore stale answer for callId="
                                + json.optString(MessageKey.callId.name(), ""));
                        break;
                    }
                    handleAnswer(json);
                    break;
                case CANDIDATE:
                    if (!isCurrentCallMessage(json)) {
                        Log.w(TAG, "onCarrierMessage: ignore stale candidates for callId="
                                + json.optString(MessageKey.callId.name(), ""));
                        break;
                    }
                    handleCandidate(json);
                    if (callState == CallState.RINGING) {
                        keptOffer.add(from, json.optString(MessageKey.callId.name(), ""), json.toString());
                    }
                    break;
                case REMOVAL_CANDIDATES:
                    if (!isCurrentCallMessage(json)) {
                        break;
                    }
                    handleCandidateRemoval(json);
                    break;
                case BYE:
                    handleBye(json);
                    break;
                case EVENT:
                    handleEvent(json);
                    break;
            }
        } catch (JSONException e) {
            Log.e(TAG, "onCarrierMessage: invalid signal");
        }
    }

    private void initialCallInternal() {
        VideoCapturer videoCapturer = null;
        if (peerConnectionParameters.videoCallEnabled) {
            videoCapturer = createVideoCapturer();
        }
        carrierPeerConnectionClient.createPeerConnection(context,
                localProxyVideoSink, remoteSinks, videoCapturer);
        if (signalingParameters.offerSdp != null) {
            carrierPeerConnectionClient.setRemoteDescription(signalingParameters.offerSdp);
            Log.d(TAG, "initialCallInternal: creating answer");
            // Create answer. Answer SDP will be sent to offering client in
            // PeerConnectionEvents.onLocalDescription event.
            carrierPeerConnectionClient.createAnswer();
        }
        if (remoteIceList != null && !remoteIceList.isEmpty()) {
            for (IceCandidate iceCandidate : remoteIceList) {
                carrierPeerConnectionClient.addRemoteIceCandidate(iceCandidate);
            }
            remoteIceList.clear();
        }
    }

    private @Nullable
    VideoCapturer createVideoCapturer() {
        final VideoCapturer videoCapturer;
        if (useCamera2()) {
            Logging.d(TAG, "Creating capturer using camera2 API.");
            videoCapturer = createCameraCapturer(new Camera2Enumerator(context));
        } else {
            Logging.d(TAG, "Creating capturer using camera1 API.");
            videoCapturer = createCameraCapturer(new Camera1Enumerator(false));
        }
        if (videoCapturer == null) {
            reportError("Failed to open camera");
            return null;
        }
        return videoCapturer;
    }

    private boolean useCamera2() {
        return Camera2Enumerator.isSupported(context);
    }

    private @Nullable
    VideoCapturer createCameraCapturer(CameraEnumerator enumerator) {
        final String[] deviceNames = enumerator.getDeviceNames();
        // First, try to find front facing camera
        Logging.d(TAG, "Looking for front facing cameras.");
        for (String deviceName : deviceNames) {
            if (enumerator.isFrontFacing(deviceName)) {
                Logging.d(TAG, "Creating front facing camera capturer.");
                VideoCapturer videoCapturer = enumerator.createCapturer(deviceName, null);
                if (videoCapturer != null) {
                    return videoCapturer;
                }
            }
        }
        // Front facing camera not found, try something else
        Logging.d(TAG, "Looking for other cameras.");
        for (String deviceName : deviceNames) {
            if (!enumerator.isFrontFacing(deviceName)) {
                Logging.d(TAG, "Creating other camera capturer.");
                VideoCapturer videoCapturer = enumerator.createCapturer(deviceName, null);
                if (videoCapturer != null) {
                    return videoCapturer;
                }
            }
        }
        return null;
    }

    private CarrierPeerConnectionClient.PeerConnectionParameters copyPeerConnectionParameters(
            CarrierPeerConnectionClient.PeerConnectionParameters source,
            boolean videoEnabled,
            boolean dataEnabled) {
        CarrierPeerConnectionClient.DataChannelParameters dataChannelParameters =
                dataEnabled ? source.dataChannelParameters : null;
        if (dataEnabled && dataChannelParameters == null) {
            dataChannelParameters = new CarrierPeerConnectionClient.DataChannelParameters(
                    true, -1, -1, "", false, 3);
        }
        return new CarrierPeerConnectionClient.PeerConnectionParameters(
                videoEnabled,
                source.tracing,
                source.videoWidth,
                source.videoHeight,
                source.videoFps,
                source.videoMaxBitrate,
                source.videoCodec,
                source.videoCodecHwAcceleration,
                source.videoFlexfecEnabled,
                source.audioStartBitrate,
                source.audioCodec,
                source.noAudioProcessing,
                source.aecDump,
                source.saveInputAudioToFile,
                source.useOpenSLES,
                source.disableBuiltInAEC,
                source.disableBuiltInAGC,
                source.disableBuiltInNS,
                source.disableWebRtcAGCAndHPF,
                source.enableRtcEventLog,
                dataChannelParameters);
    }

    // --------------------------------------------------------------------
    // Helper functions.
    private void reportError(final String errorMessage) {
        Log.e(TAG, errorMessage);
        if (connectionState != ConnectionState.ERROR) {
            connectionState = ConnectionState.ERROR;
            // events.onChannelError(errorMessage);
            callHandler.onConnectionError(errorMessage);
        }
    }

    // Converts a Java candidate to a JSONObject.
    private JSONObject toJsonCandidate(final IceCandidate candidate) {
        JSONObject json = new JSONObject();
        jsonPut(json, "sdpMLineIndex", candidate.sdpMLineIndex);
        jsonPut(json, "sdpMid", candidate.sdpMid);
        jsonPut(json, "sdp", candidate.sdp);
        return json;
    }

    // Converts a JSON candidate to a Java object.
    private IceCandidate toJavaCandidate(JSONObject json) throws JSONException {
        return new IceCandidate(
                json.getString("sdpMid"), json.getInt("sdpMLineIndex"), json.getString("sdp"));
    }

    // Helper method for debugging purposes. Ensures that Carrier method is
    // called on a looper thread.
    private void checkIfCalledOnValidThread() {
        if (Thread.currentThread() != handler.getLooper().getThread()) {
            throw new IllegalStateException("Carrier method is not called on valid thread");
        }
    }

    private void send(String message) {
        if (TextUtils.isEmpty(message) || TextUtils.isEmpty(remoteUserId)) {
            Log.e(TAG, "send: drop empty message or remoteUserId");
            return;
        }
        synchronized (sendLock) {
            sendQueue.addLast(message);
            Log.d(TAG, "send: queued (" + sendQueue.size() + " pending)");
            pumpSendQueueLocked();
        }
    }

    private void pumpSendQueueLocked() {
        if (sendQueue.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        String peek = sendQueue.peekFirst();
        boolean peekIsCandidate = peek != null && peek.contains("\"type\":\"candidate\"");
        if (peekIsCandidate && now < candidatesAllowedAtMs) {
            long waitCand = candidatesAllowedAtMs - now;
            Log.d(TAG, "send: holding candidates for " + waitCand + "ms (SDP invite settle)");
            if (!sendPumpScheduled) {
                sendPumpScheduled = true;
                handler.postDelayed(sendPumpRunnable, waitCand);
            }
            return;
        }
        long waitMs = MIN_INVITE_SEND_GAP_MS - (now - lastInviteSendAtMs);
        if (waitMs > 0) {
            if (!sendPumpScheduled) {
                sendPumpScheduled = true;
                handler.postDelayed(sendPumpRunnable, waitMs);
            }
            return;
        }
        final String message = sendQueue.pollFirst();
        if (message == null) {
            return;
        }
        boolean isSdp = message.contains("\"type\":\"offer\"") || message.contains("\"type\":\"answer\"");
        try {
            sendSignaling(remoteUserId, message);
            lastInviteSendAtMs = System.currentTimeMillis();
            if (isSdp) {
                candidatesAllowedAtMs = lastInviteSendAtMs + POST_SDP_BEFORE_CANDIDATES_MS;
                Log.d(TAG, "send: SDP invite sent — candidates blocked until +"
                        + POST_SDP_BEFORE_CANDIDATES_MS + "ms");
            }
            if (message.contains("\"type\":\"offer\"") && callHandler != null) {
                callHandler.onCarrierOfferSent(currentCallId);
            }
        } catch (CarrierException e) {
            e.printStackTrace();
            Log.e(TAG, "send: carrier send message error: " + e.getMessage());
            if (message.contains("\"type\":\"offer\"") && callHandler != null) {
                callHandler.onCarrierInviteFailed(currentCallId, e.getMessage());
            } else if (!initiator && callState == CallState.CONNECTING
                    && CallPeerRule.ringing(ringStartedAtMs, SystemClock.elapsedRealtime())) {
                // Answered right after a start, before the friend is connected: keep the order, try again.
                sendQueue.addFirst(message);
                if (!sendPumpScheduled) {
                    sendPumpScheduled = true;
                    handler.postDelayed(sendPumpRunnable, ANSWER_RETRY_MS);
                }
                return;
            }
        }
        if (!sendQueue.isEmpty() && !sendPumpScheduled) {
            long nextDelay = MIN_INVITE_SEND_GAP_MS;
            String next = sendQueue.peekFirst();
            if (next != null && next.contains("\"type\":\"candidate\"")
                    && System.currentTimeMillis() < candidatesAllowedAtMs) {
                nextDelay = Math.max(nextDelay, candidatesAllowedAtMs - System.currentTimeMillis());
            }
            sendPumpScheduled = true;
            handler.postDelayed(sendPumpRunnable, nextDelay);
        }
    }

    private void clearSendQueue() {
        synchronized (sendLock) {
            handler.removeCallbacks(sendPumpRunnable);
            handler.removeCallbacks(flushCandidatesRunnable);
            sendPumpScheduled = false;
            sendQueue.clear();
            pendingLocalCandidates.clear();
            candidatesAllowedAtMs = 0L;
        }
    }

    /**
     * send offer sdp to remote peer
     * @param sdp offer sdp
     * @param audio enable audio
     * @param video enable video
     */
    private void sendOffer(SessionDescription sdp, boolean audio, boolean video, boolean data) {
        if (sdp == null) {
            Log.e(TAG, "send offer error, offer sdp is null");
            return;
        }
        JSONObject json = new JSONObject();
        // offer type
        jsonPut(json, MessageKey.type.name(), MessageType.OFFER.getValue());
        putCallIdIfPresent(json);
        // offer sdp
        jsonPut(json, MessageKey.sdp.name(), sdp.description);
        // offer options
        jsonPut(json, MessageKey.options.name(), buildOptions(audio, video, data));

        // send json message
        send(json.toString());
    }

    /**
     * send answer sdp to remote peer
     * @param sdp answer sdp
     */
    private void sendAnswer(SessionDescription sdp) {
        if (sdp == null) {
            Log.e(TAG, "send answer error, answer sdp is null");
            return;
        }
        JSONObject json = new JSONObject();
        // answer type
        jsonPut(json, MessageKey.type.name(), MessageType.ANSWER.getValue());
        putCallIdIfPresent(json);
        // answer sdp
        jsonPut(json, MessageKey.sdp.name(), sdp.description);
        // Mirror the modalities the caller advertised. The iOS client gates its audio/video
        // pipeline on this array, so an answer without it can be silently dropped.
        jsonPut(json, MessageKey.options.name(),
                buildOptions(pendingOfferAudioEnabled, pendingOfferVideoEnabled, pendingOfferDataEnabled));

        // send json message
        send(json.toString());
    }

    /**
     * send candidate to remote peer
     * @param candidate ice candidate
     */
    private void sendCandidate(IceCandidate candidate) {
        if (candidate == null) {
            Log.e(TAG, "send IceCandidate error, candidate is null");
            return;
        }
        // Batch trickle candidates — one inviteFriend per candidate saturates Carrier.
        synchronized (sendLock) {
            pendingLocalCandidates.add(candidate);
        }
        handler.removeCallbacks(flushCandidatesRunnable);
        handler.postDelayed(flushCandidatesRunnable, CANDIDATE_BATCH_DELAY_MS);
    }

    private void flushPendingLocalCandidates() {
        IceCandidate[] batch;
        synchronized (sendLock) {
            if (pendingLocalCandidates.isEmpty()) {
                return;
            }
            batch = pendingLocalCandidates.toArray(new IceCandidate[0]);
            pendingLocalCandidates.clear();
        }
        Log.d(TAG, "flushPendingLocalCandidates: " + batch.length);
        sendCandidates(batch);
    }

    /**
     * send candidates to remote peer
     * @param candidates ice candidates
     */
    private void sendCandidates(IceCandidate[] candidates) {
        if (candidates == null || candidates.length <= 0) {
            Log.e(TAG, "send IceCandidates error, candidates is empty");
            return;
        }
        JSONObject json = new JSONObject();
        // candidate type
        jsonPut(json, MessageKey.type.name(), MessageType.CANDIDATE.getValue());
        putCallIdIfPresent(json);
        // candidate array
        JSONArray array = new JSONArray();
        for (IceCandidate candidate : candidates) {
            array.put(toJsonCandidate(candidate));
        }
        jsonPut(json, MessageKey.candidates.name(), array);

        // send json message
        send(json.toString());
    }

    /**
     * send ice candidates removal message to remote peer
     * @param candidates removal ice candidates
     */
    private void sendRemovalCandidates(IceCandidate[] candidates) {
        if (candidates == null || candidates.length <= 0) {
            Log.e(TAG, "send removal IceCandidates error, candidates is empty");
            return;
        }

        JSONObject json = new JSONObject();
        // candidate type
        jsonPut(json, MessageKey.type.name(), MessageType.REMOVAL_CANDIDATES.getValue());
        putCallIdIfPresent(json);
        // candidate array
        JSONArray array = new JSONArray();
        for (IceCandidate candidate : candidates) {
            array.put(toJsonCandidate(candidate));
        }
        jsonPut(json, MessageKey.candidates.name(), array);

        // send json message
        send(json.toString());
    }

    /**
     * send bye message to remote peer
     * @param reason bye reason
     */
    private void sendBye(CallReason reason) {
        sendByeImmediate(reason);
    }

    /** Best-effort bye that bypasses the invite queue (hangup must not wait on ICE). */
    private void sendByeImmediate(CallReason reason) {
        if (TextUtils.isEmpty(remoteUserId)) {
            return;
        }
        JSONObject json = new JSONObject();
        jsonPut(json, MessageKey.type.name(), MessageType.BYE.getValue());
        putCallIdIfPresent(json);
        jsonPut(json, MessageKey.reason.name(), reason.getValue());
        String message = json.toString();
        try {
            sendSignaling(remoteUserId, message);
        } catch (CarrierException e) {
            Log.e(TAG, "sendByeImmediate: " + e.getMessage());
        }
    }

    // Attach the active callId to every outbound signalling message so peers (notably
    // the iOS CallKit client) can match the message to the originating session.
    private void putCallIdIfPresent(JSONObject json) {
        if (!TextUtils.isEmpty(currentCallId)) {
            jsonPut(json, MessageKey.callId.name(), currentCallId);
        }
    }

    private JSONArray buildOptions(boolean audio, boolean video, boolean data) {
        JSONArray options = new JSONArray();
        if (audio) {
            options.put("audio");
        }
        if (video) {
            options.put("video");
        }
        if (data) {
            options.put("data");
        }
        return options;
    }

    private enum ConnectionState {NEW, CONNECTED, CLOSED, ERROR}

    /**
     * call message keys
     */
    private enum MessageKey {type, sdp, candidates, options, reason, callId}

    /**
     * call message types
     */
    private enum MessageType {
        OFFER("offer"),
        ANSWER("answer"),
        CANDIDATE("candidate"),
        REMOVAL_CANDIDATES("removal-candidates"),
        BYE("bye"),
        EVENT("event"),
        ;

        private String value;

        MessageType(String value) {
            this.value = value;
        }

        public String getValue() {
            return value;
        }

        public static MessageType getType(String value) {
            for (MessageType type : values()) {
                if (type.getValue().equalsIgnoreCase(value)) {
                    return type;
                }
            }
            return null;
        }
    }

    /**
     * Struct holding the signaling parameters of an webrtc communication.
     */
    private static class SignalingParameters {
        final List<PeerConnection.IceServer> iceServers;
        final String remoteUserId;
        final SessionDescription offerSdp;
        final List<IceCandidate> iceCandidates;
        boolean initiator;

        SignalingParameters(List<PeerConnection.IceServer> iceServers, boolean initiator,
                            String remoteUserId, SessionDescription offerSdp,
                            List<IceCandidate> iceCandidates) {
            this.iceServers = iceServers;
            this.initiator = initiator;
            this.remoteUserId = remoteUserId;
            this.offerSdp = offerSdp;
            this.iceCandidates = iceCandidates;
        }
    }

    private class CarrierMessageObserver implements FriendInviteResponseHandler {

        @Override
        public void onReceived(String from, int status, String reason, String data) {
            Log.d(TAG, "Carrier friend invite response status=" + status);
        }
    }

    /**
     * PeerConnectionEvents implement
     */
    private class PCEvents implements PeerConnectionEvents {
        private final int serial = connectionSerial;

        @Override
        public void onLocalDescription(SessionDescription sdp) {
            // Always follow the SDP type. Using the call-setup `initiator` flag
            // here broke screen-share renegotiation: when Android originated the
            // call, the mid-call ANSWER was wrapped and sent as type=offer, so
            // the JS peer never applied it and the share stayed black.
            if (sdp != null && sdp.type == SessionDescription.Type.ANSWER) {
                sendAnswerSdp(sdp);
            } else {
                sendOfferSdp(sdp);
            }
        }

        @Override
        public void onIceCandidate(IceCandidate candidate) {
            sendLocalIceCandidate(candidate);
        }

        @Override
        public void onIceCandidatesRemoved(IceCandidate[] candidates) {
            sendLocalIceCandidateRemovals(candidates);
        }

        @Override
        public void onIceConnected() {
            callHandler.onIceConnected();
        }

        @Override
        public void onIceDisconnected() {
            callHandler.onIceDisConnected();
        }

        @Override
        public void onConnected() {
            setCallState(CallState.ACTIVE);
            callHandler.onActive();
        }

        @Override
        public void onDisconnected() {
            // The app closes its call screen on this event, so the call ends here too:
            // tell the other side, close the connection, go back to INIT (as handleBye does).
            if (callState == CallState.INIT || serial != connectionSerial) return;
            Log.d(TAG, "onDisconnected: connection lost, ending the call");
            clearSendQueue();
            sendByeImmediate(CallReason.NORMAL_HANGUP);
            disconnectFromCallInternal();
            callHandler.onEndCall(CallReason.NORMAL_HANGUP);
        }

        @Override
        public void onPeerConnectionClosed() {
            callHandler.onConnectionClosed();
        }

        @Override
        public void onPeerConnectionStatsReady(StatsReport[] reports) {
        }

        @Override
        public void onPeerConnectionError(String description) {
            if (serial == connectionSerial) connectionFailed = true;
            callHandler.onConnectionError(description);
        }

    }
}
