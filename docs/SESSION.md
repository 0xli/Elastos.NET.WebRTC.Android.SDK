# Session memory (read me)

Last updated: 2026-08-29

## Current pins

- BeagleChat ships **`org.elastos.carrier:webrtc:0.0.4-beagle6`** from local-maven.
- Native WebRTC: **`io.github.webrtc-sdk:android:137.7151.03`** (16 KB aligned). Old `org.webrtc:google-webrtc:1.0.30039` retired for Play 16 KB.
- `RTCConfiguration.enableDtlsSrtp` removed (always on) — fixed in `CarrierPeerConnectionClient`.

## Do / Don’t

- After API/native changes: `./gradlew :webrtc:assembleRelease` then install AAR into beaglechat `local-maven` as a new `-beagleN` version.

## Open follow-ups

- Upstream `publishToBeagleLocal` still documents old google-webrtc POM — update when next publishing.

2026-11-19: codex/rsp-signaling from webrtc-0.0.4-beagle7 adds an
app-owned signaling callback bound to one peer and call. Beagle's
0.0.4-beagle8 local AAR uses it for RSP. Android Java SDK build passed.
Native Beagle on a Nexus 6P connected to the Mac JS endpoint for voice
and video. No Carrier native or libwebrtc change.
