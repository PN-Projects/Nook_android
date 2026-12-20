# RISKS AND LIMITATIONS — Nook

Read this before promising anything to yourself or your partner. These are the honest edges of a no-backend design.

## 1. Connectivity

**R1. Carrier-grade NAT and symmetric NAT.** Many mobile networks, including large Indian carriers, put users behind NAT that blocks direct connections. With STUN only, some pairs of networks will simply fail to connect. Mitigations: IPv6 direct paths where available, optional TURN relay (strongly recommended on at least one phone), clear failure messages that explain the cause and the fix, Diagnostics showing candidate types. Residual risk: medium until a TURN server is configured.

**R2. Public broker availability.** Free brokers can throttle, disconnect or disappear. The defaults (ADR-012) are public test brokers whose terms discourage production use and promise no availability. Mitigation: several brokers in parallel, health checks, user-editable list, manual signaling fallback in v1.1.

**R3. No push notifications.** Without a server, the app cannot ring a closed app instantly. Mitigation: Companion Link always-listening mode (LOCATION_SHARING.md section 9) enables ringing and alerts at a battery cost, plus optional content-free wake-up relay in v1.1.

**R4. Android background limits and OEM battery managers.** Some vendors kill background services aggressively. Mitigation: correct foreground service types, in-app guidance per vendor, detection of repeated kills.

## 2. Streaming Quality

**R5. Uplink limits.** Stream mode needs the host's upload speed to exceed the file's average bitrate with margin. Home uplink and mobile uplink are often the bottleneck. Mitigation: Sync mode, bandwidth cap, "too heavy" detection, guidance to choose lower-bitrate files.

**R6. Data channel throughput.** The data channel transport has practical throughput limits and sensitivity to loss and latency. Mitigation: bounded in-flight data, back-pressure, tuned chunk sizes, measurement during M8, ADR if limits force a different approach (for example multiple associations).

**R7. Codec and container support.** Some audio formats (for example AC-3 and DTS) are not decoded on every phone. Mitigation: detect and warn; optional software decoder extension decided in M0; subtitles and other tracks unaffected.

**R8. Speaker echo.** Movie audio from the speaker leaks into the microphone. Mitigation: echo cancellation, ducking, headphone recommendation, mix slider.

## 3. Privacy Limits

**R9. Screenshots and cameras.** A partner can photograph the other screen. The app can only add friction and consent signals.

**R10. IP address exposure.** Direct connections reveal addresses to the partner and to STUN servers. Relay-only mode shifts exposure to the relay operator.

**R11. Metadata.** Public brokers and relays observe timing and volume.

**R12. Device compromise.** Malware or hostile keyboards on either phone can see what the user sees.

**R13. Loss of phone means loss of history** unless an encrypted backup was exported.

**R31. Signaling has no forward secrecy.** Signaling frames are sealed under keys derived from the two identity keys (ADR-039). Someone who records broker traffic and later steals either phone's identity agreement key can read past signaling: network addresses, session descriptions and session nonces. Never call or chat content, which uses ephemeral keys. Mitigations: identity keys stay wrapped by the Keystore; an ephemeral key exchange in signaling is planned for a later protocol minor version.

## 4. Product and Engineering

**R14. Large native dependency** increases build size and complexity. Mitigation: ABI splits, R8, pinned builds.

**R15. Time sync across devices.** Sync quality depends on clock offset estimation under jitter. Mitigation: lowest-RTT sampling, periodic refresh, drift correction with small speed changes.

**R16. Operating system changes** (foreground service rules, permission model) may require maintenance with new Android releases.

**R17. Sideloading.** No store updates; partners must install updates manually and compare signature fingerprints. Mitigation: in-app version display and update reminders via a manually shared signed file in a later release.

**R18. Animated WebP encoding on Android.** The platform decodes animated WebP but has no animation encoder; a small native encoder or a maintained library is needed (ADR-014). Fallback is animated GIF output with larger files and fewer colors.

**R19. Sealed items are playful locks.** A partner can change the phone's clock or inspect the device with enough effort. The app detects obvious clock tampering but never claims secrecy from the recipient; encryption protects against everyone else.

**R20. No instant notifications for pulses, pings and reveals when the app is closed** (same root cause as R3). Items queue and appear on the next connection; scheduled reveals work because the item is already on the receiving phone.

**R21. Sticker storage growth.** Animated stickers are large relative to static ones. Mitigation: hard caps, hash sharing across packs, storage manager.

**R22. On-device background removal** needs a bundled model that adds size and may be imperfect; manual tools remain primary (ADR-016).

**R23. Safety features are best effort.** Non-arrival alerts, SOS and arrival cards depend on both phones being online, on the Companion Link surviving vendor battery managers, and on public brokers. They complement, never replace, emergency services.

**R24. Location sensitivity.** Live location can be misused in a relationship. Mitigations are consent, visibility, time limits and instant stop, but the product cannot judge intent; the couple should treat it as a trust feature.

**R25. Public brokers carrying more traffic.** Mailbox traffic (location, pulses, alerts) increases load and metadata exposure (timing and size). Mitigations: rate limits, padding, multiple brokers, ability to run a private broker later.

**R26. Restore trust.** Partner-assisted restore concentrates sensitive power in the partner's approval. Mitigations: biometric gating, mandatory verification, optional delay, audit lines. It also means history exists on both phones and is only as safe as the weaker phone.

**R27. Marketing claims.** The design aims to be stronger than mainstream messengers on privacy, but a new implementation is not yet audited and lacks global infrastructure. Claims must stay precise (SECURITY_AND_THREAT_MODEL.md section 13) until an external review is done.

**R28. Call quality on weak networks and low-end phones.** Targets assume healthy networks and hardware codecs; results will vary. The Quality Lab and presets exist to make this visible and controllable.

**R29. Library licensing.** The preferred ratchet library is under a strong copyleft license; distributing the APK to the partner may oblige source availability (ADR-020).

**R30. Intimacy Mode misuse and content risk.** The app cannot prevent a partner from misusing content; it supplies consent tools, sealing, detection signals and identity-protection editing, and keeps built-in content non-graphic.

## 5. What To Tell Yourselves

"Nobody who runs a server can read our messages, photos, calls or films, and nothing is stored anywhere but our two phones. Network helpers can see that two IP addresses talk, and either of us could still capture the other's screen with another device."
