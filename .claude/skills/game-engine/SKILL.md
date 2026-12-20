---
name: game-engine
description: Build or extend the game and activity engine for Nook: module contract, deterministic reducers, shared move log, commit-reveal, decks, specific games, virtual dates and challenges. Use for core:games and feature:play.
---

# Game Engine Playbook

## Read first
docs/FUN_ACTIVITIES.md, docs/PROTOCOL.md section 18, the shared-collections-sync skill.

## Procedure
1. Implement each game as a registered module with a deterministic reducer, move validation, serialization and capability flags; no game touches transport directly.
2. Store moves in a shared collection move log; both phones derive state by replay; exchange state hashes after each move and repair divergence by replaying the log.
3. Use commit-reveal for hidden information and dice; verify reveals against commits; treat mismatches as cheating and surface them kindly.
4. Real-time games use the overlay channel for ephemeral events and persist only results.
5. Decks are data with a schema, level and origin; support custom and imported cards; validate imports; cap sizes.
6. Scores and streaks are optional and local; no pressure mechanics by default.
7. Asynchronous play must work: handle long gaps, time zones and app restarts gracefully.

## Checklist
- Determinism tests, fuzzed move sequences, convergence under offline play.
- Accessibility of boards and cards; reduced motion alternatives.
- Content bundled locally; no network content.

## Pitfalls
Trusting the partner's reported state; using wall-clock time in reducers; large payloads in moves; leaking hidden information before both commits.
