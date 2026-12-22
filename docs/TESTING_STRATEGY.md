# TESTING STRATEGY — Nook

Goal: confidence that the app is correct, robust against hostile or broken input, and stable on real networks, with most verification automated and runnable locally without any cloud service.

## 1. Test Pyramid

1. **JVM unit tests (bulk):** protocol codec, crypto wrappers, state machines (peer session, watch coordinator, message state), cache and interval structures, retry policies, error mapping, view models with fake dependencies.
2. **Property-based tests:** codec round trip for every message type; interval set invariants (non-overlapping, merged, sorted); LRU invariants; counter monotonicity; outbox idempotency.
3. **Fuzz tests:** mutate and truncate frames and invitations; assert no crash, no unbounded allocation, typed errors only. Run for a fixed budget in CI-equivalent local runs and longer before release.
4. **Known-answer tests:** published test vectors for each primitive used; derived-key test vectors for the app's own derivations frozen in the repository so accidental changes are caught.
5. **Integration tests (JVM with fakes):** two in-process peers connected through the in-memory signaling hub and a loopback link implementing the peer link interface. Covers pairing, session handshake, chat, transfer resume, watch sync, reconnect.
6. **Instrumented tests (Android):** database encryption and migrations, vault file operations, Keystore wrapping, secure-flag presence, permission flows, foreground service start and stop, player data source against a local fake range server.
7. **Two-device end-to-end tests:** scripted manual-plus-automated runs on two physical phones or two emulators with controlled network profiles.

## 2. Fakes and Test Harness (core:testing)

- In-memory signaling hub with controllable latency, loss, reordering, duplication, and partition.
- Loopback peer link with controllable bandwidth, delay, jitter, loss, and abrupt close.
- Deterministic clock and scheduler for coroutines.
- Fake keystore and fake secure random with seeded sequences.
- Fake file source for range reads, with adjustable throughput and error injection.
- Golden frame corpus of valid protocol messages for compatibility tests.

## 3. Network Chaos Matrix

Run the integration and end-to-end suites under these conditions: normal; 150 ms delay with 30 ms jitter; 5 percent loss; 10 percent loss; 1 Mbps and 3 Mbps caps; asymmetric uplink; complete outage for 20 seconds then recovery; switch between Wi-Fi and mobile; broker unreachable (fall back to others); all brokers unreachable (manual signaling path, v1.1); symmetric NAT without TURN (expect a clear failure message); with TURN configured (expect relay success).

## 4. Domain Specific Suites

### Pairing and Identity
Invitation expiry; single-use enforcement; tampered invitation; replayed pair messages; SAS equality on both sides and divergence under attack; identity change detection; revoke and re-pair; wipe completeness.

### Signaling and Session
Glare resolution determinism; replay rejection; signature failure; fingerprint mismatch rejection; timestamp window; counter reorder window; multi-broker de-duplication; ICE restart on network change; state machine illegal transition rejection.

### Chat and Transfer
Exactly-once visible delivery under duplicates; message state monotonicity; queue persistence across process death; resume after disconnect at arbitrary offsets; hash verification failure handling; view-once consumed exactly once; disappearing expiry accuracy; large history pagination timing.

### Watch Together
Sync drift stays within bounds under simulated jitter; seek storms and simultaneous commands converge deterministically; buffering coordination; Stream mode range correctness for random access patterns (including reading the end of the file first, as MP4 files often need); cancellation under rapid seeking; cache eviction correctness; track selection independence; recovery from a 20-second outage with no duplicate or missing bytes; host file revoked mid-session; bitrate cap enforcement; overlay flood protection.

### Intimate Media
Implement every acceptance test in INTIMATE_MEDIA_PROTECTION.md section 7, plus storage scans (app-visible storage, media index, cache directories) after capture, send, receive, view-once and delete flows; metadata sample corpus with location and device tags; crypto-shredding verification; capture-pipeline temporary file sweeps.

### Stickers
Conversion property tests across a corpus of GIFs (many frames, odd timings, transparency, huge dimensions, corrupted files); memory-growth test proving O(1) memory in frame count; size-fitting convergence; cancellation at every stage; hash dedupe; pack operations invariants (membership uniqueness, ordering stability); locked-pack visibility; animation budget enforcement; storage scans.

### Shared Collections and Couple Features
Convergence property tests (random operation interleavings across two replicas with duplication, reordering and partitions always converge); tombstone GC safety; commit-reveal tests; time zone and DST table tests for the overlap finder and reveal times; clock rewind detection; sharing-toggle tests asserting that no field is transmitted when its toggle is off; sealed item persistence across process death and reboot.

### Call Quality
Chaos-matrix runs with recorded expected ranges; objective audio and video metrics per profile and ladder step; latency measurement on real phones; adaptation stability tests (no oscillation); handover tests; thermal simulation; soak runs. Reports saved in docs/perf.

### Location
Duration enforcement to the second on both phones; process death and reboot continuity; permission revocation mid-share; precision fuzz verification; mailbox retained-message clearing; replay and old-sequence rejection; adaptive sampling and battery behavior; non-arrival alert timing; payload inspection for coordinate leaks; log scans for coordinates.

### History and Restore
Mirror consistency under duplication, reordering and partitions; digest repair correctness; restore interruption at random points; identity replacement and old-identity rejection; exclusion rules; merge into non-empty install; restore of shared collections and sealed items; buddy backup with correct and wrong recovery codes; export and import validation including corrupted files.

### Ratchets
Known-answer vectors; no message key reuse; forward secrecy and post-compromise recovery demonstrations; skip window limits; out-of-order and duplicate delivery; epoch reseeding.

### Games and Intimacy Mode
Reducer determinism for every game; fuzzed move sequences; commit-reveal fairness and cheating detection; isolation tests proving intimacy data never appears in notifications, search, statistics, widgets, logs or caches; pause and stop latency; lock behavior under backgrounding, tab switch and cover gesture; destroy-on-disable verification.

### Security
Egress allowlist test; manifest assertions (no backup, no cleartext, exported components); secure flag assertions on every protected screen and for the screenshot setting (ADR-059); log redaction test scanning release logs for forbidden patterns; encrypted storage inspection; MITM and replay simulations.

## 5. Performance and Soak Tests

- Macrobenchmarks for cold start and chat scroll with the 500,000-message fixture.
- Microbenchmarks for codec, AEAD throughput, cache operations, and interval set operations; results stored in /docs/perf with the device model.
- Soak: two-hour call plus movie with random disconnects; track memory, thread count, file descriptors and native memory for leaks; fail if any grows monotonically.
- Battery measurement protocol: fixed brightness, headphones, same network, one hour call plus playback, record percent drop.

## 6. Quality Gates

- Line coverage target 85 percent for core modules and 70 percent for features, with branch coverage tracked for protocol, crypto and state machines (target 90 percent).
- Mutation testing on core:protocol and core:crypto wrappers before release.
- No test may depend on the public internet. Real-network tests are marked manual and live under a separate source set.

## 7. Release Test Plan (manual, two real phones)

Follow the Release Acceptance Criteria in PRD.md section 13 and the security checklist in SECURITY_AND_THREAT_MODEL.md section 10. Record results in a dated file under /docs/release-reports.
