---
name: wire-protocol
description: Implement or change message formats, framing, versioning, validation, fuzz and property tests in core:protocol, and register new message types for control, chat, transfer, stream, overlay, or signaling. Use whenever a byte crosses a boundary between peers or helpers.
---

# Wire Protocol Playbook

## Read first
docs/PROTOCOL.md in full.

## Procedure
1. Define the message in PROTOCOL.md first (purpose, fields, bounds, channel, reliability, version). Update the doc in the same change.
2. Add the type to the registry; dispatch is registry-based so adding a type never edits unrelated code.
3. Implement encode and decode as total functions: validate lengths against constants before allocating, reject nested length overflow, reject trailing garbage where forbidden, return a typed parse result.
4. Associate authenticated data with version, type, channel and counter.
5. Tests: round-trip property test, golden frame added to the corpus, truncated and mutated frame cases, oversize and negative-length cases, fuzz target.
6. Compatibility: unknown optional types are ignored and counted; major version mismatch ends the session with a clear message; gate new features through capability exchange.

## Checklist
- Maximum sizes defined once as constants.
- No allocation from unvalidated lengths.
- Counters strictly monotonic with documented reorder window for signaling.
- New message handled idempotently if duplicated.

## Pitfalls
Signed integer parsing of lengths; using platform serialization; forgetting replay protection; logging payloads.
