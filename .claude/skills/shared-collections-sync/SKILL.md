---
name: shared-collections-sync
description: Implement or use the shared collections replication engine (operations, logical clocks, registers, add-wins sets, ordered lists, summaries, compaction) and build collaborative features on it such as lists, countdowns, planner, journal, packs and games. Use for core:shared and every feature that both partners edit.
---

# Shared Collections Sync Playbook

## Read first
docs/PROTOCOL.md section 12, docs/DATA_MODEL.md (SharedOp, SharedItem), docs/COUPLE_FEATURES.md section 2.

## Procedure
1. Define the feature's collection type and choose a conflict rule per field: register, add-wins set, or ordered list with fractional position keys.
2. Express every user action as an operation with payload sealed at rest; keep payloads small and put large content behind hashes fetched over the transfer channel.
3. Maintain the logical clock on send and receive; operation identity is (author, counter); apply idempotently.
4. Sync on connect by exchanging per-author contiguous summaries and sending only missing operations in bounded batches; stream live operations during a session.
5. Materialize current state into SharedItem rows in the same transaction as operation insertion; make materialization rebuildable from the log.
6. Garbage collect tombstones only after the partner acknowledges; compact registers into snapshots safely.
7. Rate limit and size limit incoming operations; reject unknown collections and unauthorized kinds with typed errors.

## Checklist
- Property tests: random interleavings with duplication, reordering and partitions always converge; applying operations twice changes nothing.
- Sync cost proportional to missed operations.
- Feature degrades gracefully when the partner's version lacks the collection (capability gating).
- No feature-specific sync code outside core:shared.

## Pitfalls
Using wall-clock time for ordering; rewriting whole lists on reorder; storing large blobs inside operations; deleting tombstones early; trusting incoming counters without validation.
