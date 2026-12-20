---
name: call-quality-tuning
description: Tune and verify audio and video call quality in Nook: Opus profiles, audio processing, codec selection by capability, video ladder and presets, adaptation controller, handover, thermal behavior, Quality Lab and the measurement harness. Use for core:rtc tuning, core:media audio routing and feature:qualitylab.
---

# Call Quality Tuning Playbook

## Read first
docs/CALL_QUALITY.md, docs/ARCHITECTURE.md sections 5 and 13.

## Procedure
1. Establish the baseline first: run the chaos matrix and record every metric in CALL_QUALITY.md section 1 before changing anything.
2. Change one knob at a time through the adaptation controller; never set encoder or audio parameters from feature code.
3. Audio: implement the profiles, keep redundancy and FEC behavior as specified, tune jitter buffer delay, keep echo cancellation and noise suppression consistent, maintain the per-device allow-list for hardware processing based on lab results.
4. Video: probe capabilities, choose the codec by the stated rule, configure low-latency rate control and temporal layers, implement the ladder with hysteresis, content-aware degradation and presets, seamless camera switch and orientation change.
5. Network: connection probe, start bitrate from the probe, TLS relay fallback, ICE restart on handover, wake and Wi-Fi locks scoped to the call and always released.
6. Thermal and battery: subscribe to thermal status and battery band; apply the documented steps.
7. Quality Lab: expose the metrics with addresses redacted; add the connection test.
8. Verify: objective audio and video metrics, latency measurement on real phones, soak runs; record results in docs/perf with device models.

## Checklist
- Audio never starves under bulk transfers or movie streaming.
- No oscillation in adaptation; thresholds have hysteresis and minimum dwell times.
- Resources (camera, microphone, wake locks) released on every exit.

## Pitfalls
Tuning on one device only; trusting hardware echo cancellation blindly; raising resolution before stability is proven; ignoring thermal state; reporting rounded numbers.
