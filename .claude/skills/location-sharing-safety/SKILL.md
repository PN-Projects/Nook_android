---
name: location-sharing-safety
description: Implement or modify live location sharing, share-once, requests, find each other, places, safe walk, SOS, the location channel and mailbox path, offline maps, and the Companion Link service in Nook. Use for core:location, feature:location and Companion Link.
---

# Location Sharing and Safety Playbook

## Read first
docs/LOCATION_SHARING.md, docs/SECURITY_AND_THREAT_MODEL.md sections 11 and 12, docs/PROTOCOL.md sections 15 and 17.

## Procedure
1. Model each share as a state machine (Requested, Active, Paused, Ended, Expired) persisted so it survives process death; expiry is enforced independently on both phones from the signed start and expiry.
2. Use platform location APIs only; run a location-type foreground service started while the user is in the app; request permissions progressively with explanations; background location only on explicit opt-in.
3. Sample adaptively (motion, speed, battery); filter jitter; never claim accuracy beyond the platform value; fuzz coordinates for Approximate and City precision on the sender before sealing so exact values never leave the phone.
4. Send over the live path when a session exists and over the mailbox path otherwise, sealed with the mailbox ratchet; retain only the latest update on brokers and clear it at stop or expiry.
5. Receivers validate share identity, sequence, expiry and rate; keep only the latest point and a bounded in-memory trail; wipe everything at end.
6. Always show the persistent notification and in-app banner; implement daily re-confirmation for long shares; make Stop one tap and final.
7. Safe walk, SOS and alerts: implement with explicit timers, cancel countdowns and clear copy about best-effort delivery.
8. Maps: bundled coarse world map, radar fallback, imported regions; no network client in the map module; the optional region download is the single user-initiated exception.
9. Companion Link: low-power multi-broker subscription, health and battery reporting, vendor guidance; never owns the PeerConnection.

## Checklist
- No coordinates in logs, crash records, diagnostics, notifications or analytics (there is none).
- No silent mode, no stealth, no remote enabling.
- Tests: duration to the second, reboot continuity, permission loss, precision leaks, replay and old sequence, traffic capture after end.

## Pitfalls
Letting a share outlive its expiry on either side; storing a trail on disk; leaving retained broker messages; requesting background permission up front; using a proprietary location library.
