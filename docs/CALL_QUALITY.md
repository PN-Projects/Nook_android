# CALL QUALITY ENGINEERING — Audio and Video

Goal: calls that feel like the partner is in the next room. Quality is a measured engineering property with a lab, targets and regression tests, not a hope. This document governs core:rtc tuning, core:media audio routing, feature:call, and the diagnostics "Quality Lab".

## 1. Targets (healthy Wi-Fi or 4G/5G, direct path)

| Metric | Target |
|--------|--------|
| Mouth-to-ear audio latency | Median 250 ms or less, 95th percentile 400 ms or less |
| Glass-to-glass video latency | Median 300 ms or less, 95th percentile 500 ms or less |
| Audio and video sync | Within 80 ms |
| Audio under random packet loss | Fully intelligible at 20 percent loss; no robotic artifacts at 5 percent |
| Video resolution when bandwidth allows | 1080p at 30 frames per second with 4 Mbps or more; 720p at 30 with 1.8 Mbps or more |
| Freeze ratio (video stalls over 300 ms) | Under 1 percent of call time |
| Recovery after a 3-second network outage | Audio back within 2 seconds of the network returning |
| Wi-Fi to mobile handover | Audio gap under 2 seconds |
| Call setup | Median under 6 seconds from tapping Call to hearing the partner |
| Graceful floor | Audio-only remains clean at 40 kbps and the call survives at 100 kbps total |
| Battery and heat | No sustained thermal throttling in a 60-minute 720p call on a mid-range phone with the screen at 50 percent |

These are acceptance targets, measured in the lab and on two real phones. Any shortfall is reported with numbers, never rounded up.

As built (ADR-123): none of these targets has been measured on a phone yet (no physical phones). docs/perf/call-quality-metrics.md holds the offline harness's numbers for the ladder, audio under loss and the chaos matrix, each with its limits.

## 2. Principles

1. Audio has absolute priority over video, and over every bulk transfer (movies, attachments, history restore).
2. Latency beats resolution; when forced to choose, keep conversation real-time.
3. Adapt continuously and smoothly; never oscillate. Use hysteresis on every adaptation decision.
4. Detect device capability at runtime (codecs, hardware acceleration, camera modes, thermal state) instead of assuming.
5. Every tuning choice is tested under the network chaos matrix and recorded.
6. The user can always choose a preset; Auto is the default.

## 3. Audio Pipeline

### 3.1 Capture and playout
- Use the platform's low-latency audio path (AAudio via the library's low-latency option when the chosen WebRTC build offers it, otherwise the highest-priority legacy path) with communication audio mode and proper audio focus.
- Prefer the library's software echo canceller, noise suppressor and gain control (consistent across devices) and use the hardware equivalents only on devices on an allow-list that passed lab testing. Keep a per-device override list.
  As built (ADR-123): the list is `calls/audio_processing.tsv` in core:assets (manufacturer, model or `*`, SDK range, echo, noise, gain, evidence). A phone that is not listed uses the software path for all three; hardware is used only when listed and offered by the platform; gain control is always software, because the pinned library has no hardware gain switch. The list ships empty, because no phone has passed the lab. The Quality Lab shows which path each step uses.
- Always on: echo cancellation, high-pass filter, noise suppression (adjustable level), automatic gain control. Always off in Music mode: noise suppression and gain control.
- Echo behavior while a movie plays: keep echo cancellation, apply movie ducking, recommend headphones; detect speaker-with-no-headphones and show a gentle hint.
- Routing: earpiece, speaker, wired headset, Bluetooth; prefer the newest Bluetooth audio profile available, fall back gracefully; switching must never drop the call; show the active route.

### 3.2 Encoder profiles (Opus)

| Profile | Use | Bitrate | Bandwidth and channels | Packet time | Resilience |
|---------|-----|---------|------------------------|-------------|------------|
| Speech Standard (Auto default) | Everyday calls | 32 to 40 kbps | Fullband mono | 20 ms | In-band FEC on; redundancy on when loss detected |
| Speech HD | Wi-Fi calls | 64 kbps | Fullband mono | 20 ms | Same |
| High Fidelity | Shared music, singing, ASMR-style calls | 96 to 128 kbps | Fullband stereo (when both ends support) | 20 ms | Redundancy on; processing minimal |
| Quiet Voice (Sleep and night calls) | Whispers and low volume | 40 kbps | Fullband mono | 20 ms | Gain control tuned to lift quiet speech; no comfort-noise artifacts (DTX off) |
| Data Saver | Weak networks | 16 to 24 kbps | Wideband mono | 40 ms | DTX on, FEC on |

Privacy (ADR-063, ADR-062): every profile uses constant bitrate with DTX off, Data Saver included, because silence suppression shows when someone speaks; Data Saver keeps 20 ms frames. Stereo and wideband limits are set in the description at call start, and the bitrate range applies at once.

Rules: constant adaptation only within the active profile's range; Auto escalates a profile only after 20 seconds of healthy statistics and drops immediately on sustained loss.

### 3.3 Receive path
- Adaptive jitter buffer tuned for the lowest stable delay; minimum playout delay lowered for interactive calls; packet loss concealment enabled; sample-accurate time stretching for delay recovery without audible pitch change.
- Voice activity display (talking indicators) from audio levels, not from extra signaling.
- Comfort noise only in Data Saver.

## 4. Video Pipeline

### 4.1 Capture
- Camera2 pipeline with continuous autofocus and exposure, the platform's video stabilization where available, a frame-rate range locked to 30 (24 in low light), and exposure compensation help in low light.
- Switching front and back cameras must not renegotiate or flash; orientation changes must not restart the stream.
- Optional "Ring light" (P1): a soft white border around the user's own tile and screen brightening to light the face on the front camera.
  As built (ADR-123): off at the start of every call; a "Ring light" chip is offered only while the front camera's picture is dim (mean luma under 60 for three readings a second apart, bright again over 90) or the light is on. Lit, it sets the window's brightness to full and draws a soft white frame along the screen's edges and a ring around the self bubble; with reduce motion the frame appears without fading. Never in a Private or Sleep call (the scene is not even metered there), for the back camera, while covered or in picture in picture. Thresholds are unmeasured on phones.
- Optional portrait background blur (P2) using an on-device model.

### 4.2 Codec selection
At call start each phone reports (inside the signed capabilities) its encode and decode support with hardware flags for H.264, VP8, VP9, AV1 (and others the library offers). Selection rule: choose the best codec that both can encode and decode in hardware; priority by quality-per-bit and power: AV1 if both have hardware encode and decode, otherwise VP9 where both have hardware support, otherwise H.264 High profile with hardware, otherwise VP8 software. Record the choice in diagnostics. Never select a software-only codec for 1080p.

Implementation (ADR-063, ADR-062): Nook offers VP9 (when both phones run it in hardware) and VP8 only. H.264 and AV1 are refused, because frame encryption does not carry them cleanly in the current library; AV1 returns only after it passes the frame-encryption loopback test.

### 4.3 Encoder configuration
- Low-latency rate control with tight bitrate adherence, no B-frames, short group of pictures, key frames only on request or on recovery, no periodic key frame storms.
- Temporal layers (scalability) when the codec offers them so frame-rate drops are instant and smooth.
- Degradation policy by content: for faces and static scenes prefer keeping resolution and lower frame rate slightly; for motion (cooking, walking, dancing) prefer keeping frame rate; a manual switch overrides.
  As built (ADR-078): not built; the library's default policy applies. A camera-based choice was rejected after review (the default balanced tiers do not match Nook's rungs); it needs real-phone measurement. Temporal layers are not enabled (unmeasured on hardware encoders).
- Resolution and frame-rate ladder with bitrate bands:

| Step | Resolution and fps | Typical bitrate |
|------|--------------------|-----------------|
| 1 | 1920 by 1080 at 30 | 3.5 to 6 Mbps |
| 2 | 1280 by 720 at 30 | 1.5 to 3 Mbps |
| 3 | 960 by 540 at 30 | 0.9 to 1.6 Mbps |
| 4 | 640 by 360 at 30 | 0.5 to 0.9 Mbps |
| 5 | 640 by 360 at 15 | 0.3 to 0.5 Mbps |
| 6 | 320 by 180 at 15 | 0.12 to 0.3 Mbps |
| 7 | Video paused, audio only, avatar shown | under 0.05 Mbps |

Implementation note (ADR-063): while a higher step is allowed, the encoder limit of a step is raised to 125 percent of the next step's minimum (720p up to about 4.4 Mbps, 540p up to about 1.9 Mbps), because the library's estimate cannot prove more than what is sent. Low-data mode caps video at step 6. 1080p is used only when this phone encodes and the partner decodes the codec in use in hardware; VP8 has no capability bit, so a VP8 call never uses 1080p.

- Presets: Max quality (up to step 1, high bitrate ceiling, requires Wi-Fi or strong 5G), Balanced (default; step 2 ceiling on mobile data, step 1 on Wi-Fi), Data saver (step 4 ceiling).
- Receiving side: hardware decoding, low-latency decode flag where the platform supports it, render with hardware scaling; if frames arrive late, show the last frame softened and a small indicator instead of freezing the UI.

### 4.4 Multiple simultaneous streams
When a movie plays alongside a call, the call video is capped at step 4 by default on the host during Stream mode (adjustable), because the movie consumes most uplink; the call audio is never reduced.

As built (M8, ADR-076): the cap applies while this phone serves a film (not yet adjustable). The film's bytes are paced at twice its average bitrate by the host and, during a call, by core:rtc at the call's bulk budget: a background flow in the manner of LEDBAT (RFC 6817), re-read every second from the call statistics: it starts at 256 kbit/s, grows by a quarter each healthy second up to 12 Mbit/s, halves when the round trip rises more than 50 ms above its lowest of the last 30 seconds (the call's packets are queuing), and drops to the floor when this phone's packets are lost (over 5 percent), the round trip passes 300 ms, or any measure is missing or older than 2.5 seconds. The library's congestion estimate is not used, because it sees only the call's own media and never the data channel's bytes. Bursts are about 100 ms at the current rate. Outside a call, a film streamed in a quiet session is paced by the same rule with a Quiet profile fed by the ICE candidate pair's round trip (ADR-080: starts at 1 Mbit/s, floor 512 kbit/s, LEDBAT's 100 ms queuing target, no absolute round-trip limit), so the film never fills the path ahead of the watch messages and ICE consent checks. Not yet measured on real phones.

## 5. Network Behavior

- Use the library's transport-wide congestion control with a start bitrate estimate from the pre-call probe, so quality starts high instead of ramping from zero.
  As built (ADR-078): on unmetered Wi-Fi only, the estimate is seeded before the transport connects at the level where the chosen rung fits the video budget, not from a probe; cellular and hotspots keep the library's default, and a handover restarts from the acknowledged rate (field trial). Not yet measured on real phones.
- Pre-call and in-call **Connection Probe**: a short burst on the data channel estimates available bandwidth and round-trip time to pick the starting profile.
- Loss recovery: retransmission requests for video, audio redundancy, forward error correction for video when loss exceeds 2 percent and the library build supports it.
- Prefer direct paths, IPv6 where both have it, UDP relay first and TLS on port 443 as the fallback relay transport for restrictive networks.
- Handover: monitor connectivity changes; on change perform ICE restart immediately while keeping the media pipelines alive; show "Switching network" instead of ending the call.
- Keep the radio awake: acquire the low-latency Wi-Fi lock and a partial CPU wake lock only for the duration of the call; release in every exit path.
- Thermal and battery: read the platform thermal status; at Moderate lower the video ladder one step, at Severe cap at step 4 and offer audio-only; below 10 percent battery offer Data Saver.

As built (ADR-123), oscillation review: `AdaptationChaosTest` runs the controller over the chaos matrix (24 seeds, 15 minutes each, a link model of the library) and asserts at most 7 rung changes and 4 reversals of direction in any minute and at most 10 reversals in any ten settled minutes; none of the profiles comes near. It found one fault, now fixed: after a 20-second outage, video stayed paused, because a resume that was only tried gave the estimate 6 seconds to climb from the audio's echo at the library's documented ramp (about 8 percent a second). A tried resume now waits as long as that ramp needs, 6 to 30 seconds, while loss or a long round trip still pause it at once. Not changed, pending real phones: steady random loss of 5 percent sends video to 180p and 10 percent pauses it.

## 6. Quality Lab (in-app diagnostics, local only)

Implementation (ADR-063): a panel over the call in feature:qualitylab. Samples stay in memory only and are kept until the next call starts, which serves as the replay. "Test our connection" judges ten seconds of the call's own statistics instead of sending a probe burst. ADR-123 adds a "Voice clean-up" section: whether echo cancelling, noise reduction and level control run on the phone's own hardware or in the built-in software (section 3.1's list).

Live view during a call (swipe-up panel) and a replay of the last call: round-trip time, jitter, packet loss per direction, bitrate sent and received, frame rate, resolution, quantizer, encode and decode times, freeze count and duration, audio level, concealment ratio, jitter buffer delay, A/V sync estimate, candidate pair type, codec chosen, thermal state, battery. A "Test our connection" button runs a 10-second probe with the partner and gives a plain-language verdict and a recommended preset. All data stays on the device and is redacted of addresses.

## 7. Verification Plan

As built (ADR-123): items 2 and 3 run offline in `./gradlew :core:rtc:callQualityMetrics` (PSNR and SSIM of the ladder's scaling on a synthetic scene; segmental SNR and an ITU-T G.107 E-model MOS for a synthetic speech signal under frame loss; the chaos matrix over the controller), written to docs/perf/call-quality-metrics.md. No codec runs and no perceptual metric (POLQA, PESQ, ViSQOL, VMAF) is used; recordings from two phones can be compared with `-Pnook.qualityRecordings`. Items 4 to 6 need real phones and are open.

1. **Network chaos:** the profiles in TESTING_STRATEGY.md applied with a network emulation tool between two emulators or devices; each profile has a recorded expected range for every metric in section 1.
2. **Objective audio:** open-source perceptual audio metrics on recorded loopback samples before and after loss, jitter and bandwidth limits; regression threshold stored per profile.
3. **Objective video:** a perceptual video quality metric on reference clips transmitted through the pipeline at each ladder step.
4. **Latency measurement:** a timestamp overlay or audible click method run on real phones to measure glass-to-glass and mouth-to-ear latency.
5. **Soak:** 2-hour calls with random network drops; memory, thread, thermal and battery tracked.
6. **Device matrix:** at least three phone classes (budget, mid-range, flagship) recorded in docs/perf; each codec and audio route exercised.

## 8. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-QUAL-1 | Audio profiles Speech Standard, Speech HD, High Fidelity, Quiet Voice and Data Saver with Auto | P0 (Standard, HD, Data Saver), P1 (High Fidelity, Quiet Voice) |
| FR-QUAL-2 | Capability-based codec selection with hardware preference and recorded diagnostics | P0 |
| FR-QUAL-3 | Resolution and frame-rate ladder with presets and content-aware degradation | P0 |
| FR-QUAL-4 | Pre-call connection probe and in-call adaptation with hysteresis | P0 |
| FR-QUAL-5 | Seamless network handover and camera switching | P0 |
| FR-QUAL-6 | Thermal and battery aware adaptation | P1 |
| FR-QUAL-7 | Quality Lab live panel, last-call replay and connection test | P0 (live panel and test), P1 (replay) |
| FR-QUAL-8 | TLS relay fallback on port 443 | P0 |
| FR-QUAL-9 | Ring light and low-light assist | P1 |
| FR-QUAL-10 | Per-device audio processing override list from lab results | P1 |
| FR-QUAL-11 | Meeting every target in section 1 on the reference device matrix, with a published report | P0 for release |
