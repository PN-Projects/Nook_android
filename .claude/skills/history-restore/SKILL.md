---
name: history-restore
description: Implement or modify the history mirror, daily digests and repair, partner-assisted restore (source and requester), buddy backup and encrypted export and import in Nook. Use for core:history and feature:restore.
---

# History Mirror and Restore Playbook

## Read first
docs/HISTORY_AND_RESTORE.md, docs/PROTOCOL.md section 16, docs/DATA_MODEL.md.

## Procedure
1. Persist-both-sides rule: Delivered is set only when the partner acknowledges that it stored the message or attachment; implement through one use case used everywhere.
2. Digests: compute per-day digests incrementally and cheaply; repair only differing days; bound batch sizes.
3. Restore source: create the biometric-gated invitation with a one-time token and expiry; require SAS confirmation before any data moves; replace and revoke the requester's old identity; add the permanent audit line; offer scope and optional delay with a cancel button.
4. Restore transfer: stream pages newest first, then attachments and collections; transform direction and read state; hash-verify every item; commit cursors durably; resume after any interruption; never mark partial items complete.
5. Requester import: idempotent, new keys, bounded memory, merge-only into a non-empty install.
6. Exclusions: view-once, expired disappearing, deleted for both; disclose what cannot be restored.
7. Buddy backup: opaque authenticated blobs, recovery code with memory-hard derivation, atomic replace, partner can see only size and can delete.
8. Export and import: authenticated container with a version header; validate fully before replacing anything; atomic swap.

## Checklist
- No path restores without source approval and verification.
- Intimacy items are handled under the intimacy key rules.
- Tests: randomized interruption, wrong SAS, old identity rejected, large history performance, corrupted export files.

## Pitfalls
Resurrecting deleted-for-both items; trusting counts instead of hashes; long single transactions that block the UI; leaving restore tokens alive after completion.
