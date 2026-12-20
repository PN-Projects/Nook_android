# KICKOFF PROMPTS — paste into Claude Code

## Stage 0 — Orientation and Decisions

Read CLAUDE.md and every document in /docs completely. Then produce a short written summary of the system in your own words, list any contradictions or gaps you found in the documents, and propose concrete resolutions for ADR-011 (library versions) and ADR-012 (default STUN servers and MQTT brokers). Check that each proposed library is actively maintained, compatible with minimum API 26, and does not contact any third-party host. Do not write application code yet. Update docs/DECISIONS.md with the proposed choices marked Proposed and wait for my approval.

## Stage 1 — Foundation

Run /implement-milestone M0. Create the multi-module project exactly as in ARCHITECTURE.md, with strict lint and static analysis, hardened manifest, design tokens, error taxonomy, and one verification task that runs all gates. Show me the verification output and the list of modules created.

## Stage 2 — Security Core

Run /implement-milestone M1. After finishing, invoke the security-reviewer subagent on the diff and fix every high or medium finding before reporting.

## Stage 3 — Protocol and Pairing

Run /implement-milestone M2, then /implement-milestone M3. Use the protocol-engineer subagent to review the codec and the signaling envelope. Report fuzzing results and chaos test outcomes.

## Stage 4 — Calls

Run /implement-milestone M4. Include the diagnostics screen and the MITM rejection test. Tell me exactly what I need to configure (STUN, TURN) to test on two real phones on different networks, and give me a step-by-step manual test script.

## Stage 5 — Chat and Vault

Run /implement-milestone M5 and then M6, treating docs/INTIMATE_MEDIA_PROTECTION.md as the governing document for all media work and running its section 7 acceptance tests. Provide the 500,000-message fixture generator and benchmark numbers for paging and attachment streaming.

## Stage 5A — Shared Engine and Stickers

Run /implement-milestone M5A, then /implement-milestone M6A. Resolve ADR-013 and ADR-014 first with benchmarks on a real phone, and show me sample converted stickers and the size and memory measurements.

## Stage 6 — Watch Together

Run /implement-milestone M7, verify against the harness, then /implement-milestone M8. For M8 report measured sustained data channel throughput in the harness and what bitrate of film is safe at various link speeds. If throughput forces a design change, write an ADR and stop for my approval.

## Stage 6A — Couple Features

Run /implement-milestone M9A, M9B, M9C and M9D in order, reviewing each against COUPLE_FEATURES.md and the quality checklist in COUPLE_UI_AND_ASSETS.md. For each feature, show me the screen and the sharing toggle that controls it.

## Stage 4A — Call Quality

Run /implement-milestone M4A. Report every metric in CALL_QUALITY.md section 1 for each chaos profile and for the real phones I have, list what misses its target and why, and propose fixes. Do not round numbers up.

## Stage 5B — Mailbox and Companion Link

Run /implement-milestone M5B. Measure the 12-hour battery cost of Companion Link and describe vendor battery manager behavior you could and could not test.

## Stage 6B — History and Restore

Run /implement-milestone M6B. Walk me through the restore flow with screenshots or descriptions of each screen, and run the threat tests in HISTORY_AND_RESTORE.md.

## Stage 6C — Location, Activities, Intimacy Mode

Run /implement-milestone M9E, M9F and M9G. For location, show the permission flow, the persistent notification, the expiry behavior and the traffic-capture evidence that nothing is sent after a share ends. For Intimacy Mode, show the isolation test results and confirm that the built-in content is non-graphic.

## Stage 7 — Hardening

Run /implement-milestone M9, then M10. Then run /security-audit and /spec-check and fix all drift.

## Stage 8 — Release

Run /implement-milestone M11 and produce the release report. List everything that could not be verified without physical hardware.

## Utility Prompts

- "Explain the current state of the peer session state machine with a transition table and point to the tests that cover each transition."
- "Find every place where an unbounded collection, unvalidated length, or swallowed exception exists and fix it."
- "Review the last commit as the security-reviewer subagent would and list findings by severity."
- "Measure and report the algorithmic complexity of each hot path listed in ENGINEERING_STANDARDS.md against the actual implementation."
