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

**R32. Pairing needs both phones open at once, and can be left half-done.** The pairing listener runs only while Nook is unlocked (ADR-043), so the inviter must keep Nook open until the partner joins; with the default "lock immediately", switching to a messenger to send the invitation pauses it until the person returns. The final confirmation crosses the network like any message, so one phone can reach Verified while the other times out (the two-generals residue, ADR-043 item 10). A proven abort that arrives during the 60-second linger rolls the Verified phone back (ADR-047 item 10); only when every abort copy is lost, or arrives after the linger, do the phones stay split. The phone that timed out discards the unverified pairing and has no partner; the other phone shows its partner as Verified. To recover, the person on the Verified phone removes the partner in Settings ("Remove", not "Remove and block", which would refuse that phone for good) and they pair again. Automatic healing waits for the peer session (M4).

**R33. Whoever holds the invitation can disrupt pairing.** Anyone who sees the invitation in transit can race the partner to join it, or send aborts on its topic before the safety words appear. Once the words are on screen, an abort must carry a proof bound to its reason that only the two phones can make, so forged ones are dropped and counted. The same holds for frames with forged counters, a flood of frames, and messages the partner's role never sends. Eight such events end the pairing with a warning that someone else may have tried to interfere (ADR-047). They cannot pass the safety-word comparison without being noticed, and nothing is saved when it fails. The worst outcome is a failed pairing and a new invitation. Mitigations: the invitation works once and lives 30 minutes; sending it a different way after a failure is the advice on screen.

**R34. Pairing residuals accepted in M3 (ADR-047).**
- **Process death after a failed discard.** A discard that failed is retried before anything resumes, but only from memory. If the process dies at that moment, a rejected comparison could resume after unlock until its deadline.
- **Wall-clock deadlines.** The verification window and the linger use the wall clock, so changing the time stretches or shortens them. An Unverified partner is limited to text chat throughout. The pairing replay guard also ages entries by the wall clock, so a clock stepped back (by the person, or by spoofed network time) can let an exact replay through once more. Every pairing message is idempotent and replies are rate-limited, so the replay changes nothing.
- **Skew pulling.** Fresh frames forged by someone holding the invitation can move the learned clock skew by up to 60 seconds. A partner whose clock is far off in the other direction may then fall outside the window until the pairing is retried. If that happens after one phone has tapped "It matches", its partner's token can be lost and the phones can end split as in R32, healed the same way.
- **Failed rollback.** If the database write that rolls back a Verified partner after a proven abort fails, the partner stays Verified until the retry succeeds, which happens before anything resumes. Until then the screen shows the failure, not Verified.
- **Secrets in immutable strings.** The invitation text sits in strings (the screen state, the share text) until the garbage collector reclaims them.
- **Clipboard.** A clip from an earlier process is cleared at the next start. The share sheet's own Copy action is outside Nook's control.
- **No proactive linger.** A Verified phone only answers its partner's repeats during the linger and stops when locked. With "lock immediately", leaving the app right after "It matches" makes the R32 split more likely.

**R35. Call media relies on a third-party frame encryptor.** Post-quantum call protection (ADR-062) uses the FrameCryptor in stream-webrtc-android 1.3.10. Its media cipher is AES-128-GCM (NIST post-quantum category 1, not AES-256); it keeps frame keys in native memory for the whole call and frees them at teardown without zeroing them; it has upstream-fixed receiver bugs only the authenticated partner (or someone who broke DTLS) could trigger; and its IVs force a 12-hour call limit. Each is mitigated in Nook's code where possible and listed in ADR-062. Mitigations planned: a newer library build with the upstream fixes, and later Nook's own AES-256 frame encryptor.

**R36. Stickers reach the platform image decoder without a tap (ADR-070).** A received sticker is fetched automatically, checked as a WebP container (sizes, frames, no metadata chunks) and then decoded by Android's own WebP decoder when it scrolls into view. Our check does not parse the compressed bitstream, so a bug in the platform decoder (the class of CVE-2023-4863) could be reached by bytes the verified partner's phone sends. Only that phone can send them: every frame is sealed to the session. Keep both phones on current security patches; I am not certain of the patch level any given device needs.

**R37. Voice notes reach the platform audio decoder without a tap (ADR-091).** To draw its waveform, a held voice note is decoded by Android's MediaExtractor and MediaCodec as soon as its bubble scrolls into view, including notes accepted automatically. A bug in those platform parsers could be reached by bytes the verified partner's phone sends; as with R36, only that phone can send them, since every frame is sealed to the session. View-once notes are never decoded this way. The 20-second decode bound cannot interrupt a blocking call inside the platform extractor, so a hostile file could stall later waveforms (not playback) until the conversation is closed. Keep both phones on current security patches.

## 4. Product and Engineering

**R14. Large native dependency** increases build size and complexity. Mitigation: ABI splits, R8, pinned builds.

**R15. Time sync across devices.** Sync quality depends on clock offset estimation under jitter. Mitigation: lowest-RTT sampling, periodic refresh, drift correction with small speed changes.

**R16. Operating system changes** (foreground service rules, permission model) may require maintenance with new Android releases.

**R17. Sideloading.** No store updates. Mitigation (ADR-056, ADR-057): CI publishes every release to GitHub Releases, and official builds check at most daily for a newer one, verify it (size, SHA-256, package, version and signer must match the installed app) and ask the person to confirm the install. Residual risks: GitHub sees the IP and version of each install that checks; the channel's security rests on the custody of the signing key and on who can merge to `main`; people who turn off automatic checks must check by hand; the first install is still a manual download, verified with SHA256SUMS.txt.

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
