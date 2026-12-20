---
name: security-review
description: Perform a structured security review of Nook changes or the whole codebase against the threat model: manifest, network egress, crypto use, storage, logging, secure window, dependencies, and protocol validation. Use before finishing any milestone touching sensitive areas and before release.
---

# Security Review Playbook

## Read first
docs/SECURITY_AND_THREAT_MODEL.md, docs/ENGINEERING_STANDARDS.md section 7.

## Procedure
1. **Scope:** list changed files; classify them (crypto, signaling, storage, manifest, UI with private content, logging, dependencies).
2. **Manifest and build:** permissions minimal; no exported component beyond the allowed list; backups disabled in both legacy and current configurations; cleartext disabled; debuggable false in release; minification on.
3. **Egress:** search for any network client or URL not in the allowlist; confirm no analytics, tracking, or Play Services dependency in the merged dependency list.
4. **Crypto:** every derivation domain-separated with frozen vectors; counters monotonic and epoch-reset on connect; constant-time comparisons; no plaintext fallback; failures fail closed.
5. **Signaling:** signature verified before parse of payload; timestamp window; replay window; fingerprint binding checked before applying descriptions.
6. **Storage:** database and files encrypted; no plaintext temp files; wipe complete; secure delete used.
7. **UI:** secure flag on private screens, dialogs and the player; recents hidden; notifications neutral; keyboard learning disabled on composers; clipboard handled.
8. **Logging and errors:** no secrets, content, file names, or full addresses; error messages safe.
9. **Input handling:** all lengths validated; no unbounded allocations; fuzz results current.
10. **Dependencies:** match the allow-list; versions pinned and verified.

## Output format
Findings grouped as Critical, High, Medium, Low, each with location, impact, and a concrete fix. End with a pass or fail against the release checklist in section 10 of the threat model.
