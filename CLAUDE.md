# CLAUDE.md — Project Memory for Nook

You are building **Nook**, a private two-person Android app: calls, chat, encrypted media vault, and synchronized movie watching from local files. There is **no application backend**. Phones connect directly using WebRTC; public STUN servers, public MQTT brokers and an optional user-configured TURN relay are interchangeable helpers that only ever see encrypted bytes and network addresses.

## Read First (in this order)

1. docs/PRD.md — what and why, requirement identifiers, acceptance criteria.
2. docs/ARCHITECTURE.md — modules, layers, peer session, data channels, watch architecture.
3. docs/SECURITY_AND_THREAT_MODEL.md — crypto design and hardening checklist.
4. docs/PROTOCOL.md — every wire message.
5. docs/DATA_MODEL.md — entities, indexes, complexity targets.
6. docs/ENGINEERING_STANDARDS.md — mandatory quality rules.
7. docs/UX_SPEC.md — screens, design tokens, copy tone.
8. docs/INTIMATE_MEDIA_PROTECTION.md — highest priority rules for private photos, videos and chat.
9. docs/STICKERS.md, docs/COUPLE_FEATURES.md and docs/COUPLE_UI_AND_ASSETS.md — sticker system, long-distance couple features, couple visual identity and assets.
10. docs/ROADMAP.md — milestones; work on one at a time.
11. docs/CALL_QUALITY.md, docs/LOCATION_SHARING.md, docs/HISTORY_AND_RESTORE.md, docs/FUN_ACTIVITIES.md, docs/INTIMACY_MODE.md — call quality engineering, live location and safety, history mirror and restore, activities, and the separate Intimacy Mode.
12. docs/TESTING_STRATEGY.md, docs/RISKS_AND_LIMITATIONS.md, docs/DECISIONS.md.

## Non-Negotiable Rules

1. **Privacy first.** No analytics, crash reporters, Firebase, Play Services, ads, attribution, or any library that contacts a host outside the egress allowlist. Cleartext traffic is forbidden. Backups are disabled. Screenshots follow the per-phone setting, but view-once media, sender-protected media, Intimacy Mode, Private call and secret screens always use the secure window flag (ADR-059).
2. **No secrets or content in logs, errors, notifications, or diagnostics.** Addresses are redacted.
3. **Never weaken security to make something work.** Fail closed on any signature, fingerprint, replay, or authentication failure. Record an ADR before any security-relevant deviation.
4. **Quality bar (owner's requirement):** every piece of code must be robust, algorithmically efficient with stated complexity, exceptionally well handled for errors (typed taxonomy, timeouts, retries by policy, resource safety), scalable (everything bounded, back-pressured, streaming), and modular (module boundaries as in ARCHITECTURE.md). See ENGINEERING_STANDARDS.md for the full checklist and Definition of Done.
5. **No unbounded anything:** queues, caches, buffers, logs, tables, allocations from network lengths.
6. **Parsers are total.** Any input yields a value or a typed error; never a crash.
7. **Stay in the module layout.** Features never import other features. Core modules never import features.
8. **Keep the app runnable** on the main branch at the end of every milestone.
9. **Docs are the source of truth.** If you must deviate, add an ADR to docs/DECISIONS.md first and update the affected document in the same change.

10. **Intimate media is the highest-sensitivity data.** docs/INTIMATE_MEDIA_PROTECTION.md has priority over every other document. Never write private media to shared storage, the media index, caches, logs or temporary plaintext files that outlive their use; never launch the system camera; strip metadata; delete by crypto-shredding.

11. **Couple features are asynchronous-first and opt-in.** (Live location is the one consent-based exception handled under rule 15.) Anything shared about a person's state (time zone, sleep window, mood, battery, city, activity) must have its own off-by-default or clearly explained toggle and must verifiably not be transmitted when off. No third-party services of any kind (GIF search, weather, maps, music, translation); content is local or bundled.
12. **Shared state uses core:shared only.** Every collaborative feature (lists, countdowns, planner, packs, journal) is a typed layer over the shared collections engine; never invent per-feature sync.
13. **Stickers are intimate media.** Sticker files, thumbnails and decoded frames follow the vault rules; locked packs and sensitive stickers must never appear in notifications, recents or caches.
14. **Assets are generated and licensed.** Use the asset pipeline; every asset has a license entry; the build fails otherwise. The UI must meet the couple quality checklist in COUPLE_UI_AND_ASSETS.md section 7.

15. **Location is the most dangerous feature after intimate media.** No silent sharing, no stealth mode, always a persistent indicator, always time-boxed, instant stop, coordinates never logged or written beyond what LOCATION_SHARING.md allows. Maps are bundled or user-imported offline data; the only network exception is a user-started region download.
16. **Call quality is measured, not assumed.** Every tuning change is checked against the targets in CALL_QUALITY.md with the harness; audio always has priority over video and bulk data.
17. **History is mirrored on both phones.** Delivered means persisted on the partner's phone. Restore follows HISTORY_AND_RESTORE.md exactly; never add a restore path without approval and verification from the source phone.
18. **Intimacy Mode is isolated by key tier.** No code outside feature:intimacy may read its data; nothing from it reaches notifications, search, statistics, widgets, logs or caches. Built-in content stays non-graphic.
19. **Chat uses the ratchet; async messages use the mailbox ratchet.** Never send application data under a static key.
20. **Honest claims.** Never write copy or docs claiming the app is "unhackable" or "more secure than" a named product; use the precise statements in SECURITY_AND_THREAT_MODEL.md section 13.

## How to Work

- Pick the next unfinished milestone in docs/ROADMAP.md. Restate its acceptance criteria, make a short plan, then implement in small verified steps.
- Write tests alongside code. Protocol and crypto code needs property, fuzz, and known-answer tests.
- Before declaring a milestone done, run the full verification: build debug and release variants, unit tests, lint, static analysis, dependency verification, and the instrumented smoke test where applicable. Summarize results honestly, including anything not verified (for example, no physical device available).
- Use the skills in .claude/skills when their descriptions match the task. Use the subagents in .claude/agents for independent review: run the security-reviewer after any change touching crypto, signaling, storage, manifest, or logging.
- Prefer boring, proven libraries; pin versions; check that each new dependency is allow-listed in docs/DECISIONS.md (add it with justification if not).
- When something is ambiguous, choose the option that is more private, then more robust, then simpler; record the choice in DECISIONS.md.

## Commands (names only; confirm exact tasks in the Gradle build once created in M0)

Build debug and release variants, run JVM unit tests, run instrumented tests on a connected device or emulator, run lint and Detekt, verify dependency checksums, run the egress allowlist test, run the fuzz suite. Wrap them in one documented "verify" task so a milestone gate is one command.

## Slash Commands

- /implement-milestone — implement a milestone from the roadmap end to end.
- /security-audit — run the full security checklist review.
- /spec-check — compare the code against the docs and report drift.

## Glossary

Partner, Room, Session, Host and Guest (Stream mode), Sync mode, Stream mode, SAS (Short Authentication String), Rendezvous broker, Connectivity ladder, Cover, Vault, Outbox.
