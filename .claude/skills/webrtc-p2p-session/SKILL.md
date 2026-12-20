---
name: webrtc-p2p-session
description: Implement or modify the WebRTC peer session, signaling-driven connection setup, ICE configuration and restart, data channels, media tracks and the application handshake for Nook. Use for anything in core:rtc or session-related code.
---

# WebRTC Peer Session Playbook

## Read first
docs/ARCHITECTURE.md section 5, docs/PROTOCOL.md sections 2 to 4, docs/SECURITY_AND_THREAT_MODEL.md section 4.

## Procedure
1. Model the session as an explicit state machine (Idle, Preparing, Signaling, Connecting, Connected, Degraded, Reconnecting, Closing, Failed). Reject illegal transitions and test every transition.
2. Own the single PeerConnection and factory in one class with a documented disposal order: close data channels, close the connection, dispose tracks and sources, dispose the factory last.
3. Build ICE servers from settings: multiple public STUN entries, optional TURN, relay-only mode when requested. Never embed credentials in the APK.
4. Offer/answer: wrap descriptions with the DTLS fingerprint signed by the identity key; the receiver verifies signature and that the fingerprint in the description equals the signed one before applying it.
5. Glare: the lower identity hash is the offerer; the other side backs off and waits.
6. Trickle candidates in small batches; handle the end-of-candidates marker; cap the number of buffered remote candidates.
7. After data channels open, run the application handshake on the control channel before accepting any other traffic. Tear down on any failure with a typed security error.
8. Network change: ICE restart first, then full renegotiation, with exponential back-off and jitter; surface state changes to the UI.
9. Statistics: sample once per second into a fixed-size ring buffer; derive quality score and the candidate pair type (host, server reflexive, relay) without storing addresses.
10. Data channels: respect buffered-amount low thresholds; never queue bulk data ahead of control and chat messages; limit message size per PROTOCOL.md.
11. Run inside a foreground service with the correct types for the active features.

## Checklist
- Every await on the network has a timeout with a distinct error code.
- No audio or video track leaks after hang-up (verify with a leak test or counters).
- Camera and microphone released on cover or end call.
- Native callbacks are marshalled onto the session's single dispatcher; no shared mutable state across threads.

## Pitfalls
Applying a remote description before signature verification; forgetting to dispose native objects; reconnect loops without back-off; assuming a direct path always exists; letting a bulk transfer starve call audio.
