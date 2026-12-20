---
name: watch-together-sync
description: Implement or modify the Watch Together feature: Media3 player integration, Sync mode, Stream mode range data source, clock sync, drift correction, buffering coordination, track selection and overlays. Use for core:media, feature:watch, and the stream channel.
---

# Watch Together Playbook

## Read first
docs/ARCHITECTURE.md section 6, docs/PROTOCOL.md sections 5, 8 and 9, docs/UX_SPEC.md section 3.5.

## Sync Mode
1. Pick files through the document picker with persisted read access; handle permission loss.
2. Compute the constant-cost fingerprint in the background; compare with the partner's before allowing Ready.
3. Run the watch coordinator state machine independent of the transport.
4. Estimate clock offset with bursts of timestamped pings; pick the lowest round-trip sample; refresh periodically.
5. Every command carries sequence, target position, and target instant on the shared timeline; schedule locally for that instant.
6. Drift control: small speed nudges within the soft band, seek beyond the hard threshold; hysteresis to avoid oscillation.
7. Simultaneous commands resolve by the documented tuple ordering; both sides converge deterministically.

## Stream Mode
1. Host: range server over a random-access file channel with bounded concurrency, priority queues (Urgent, Normal, Background), constant-time cancellation, bitrate cap, and advisory throttle replies.
2. Guest: a custom data source for the player that maps reads to range requests; maintain a block cache with fixed capacity and an interval structure of received ranges; suppress duplicate requests; cancel stale requests on seek.
3. Support the access patterns players use: header at the end of the file, many small reads at the start, random seeks.
4. Pace read-ahead from the player's buffer level and the measured throughput; never let streaming starve call audio.
5. Detect "link too heavy" when sustained throughput stays under the average bitrate; show guidance and offer Sync mode.
6. All guest-side cached bytes are ephemeral: encrypted spill with an ephemeral key, destroyed at session end.

## Tracks, Subtitles, Overlays
- Track choice is local; "match partner" only sends a language hint.
- Overlay events pass through a rate limiter and a fixed ring buffer; rendering is a lightweight layer above the video surface.

## Checklist
- Player released on every exit path; no leaks of data sources or file handles.
- Seek storms never grow queues; cancellations verified by test.
- Memory stays under the target during 2-hour playback (soak test).
- All timing logic uses the injected clock so it is testable.

## Pitfalls
Using wall-clock time directly; resending identical range requests; blocking the player thread on network waits without timeouts; applying remote commands without sequence checks; transcoding (out of scope).
