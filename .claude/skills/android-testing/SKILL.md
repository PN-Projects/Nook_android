---
name: android-testing
description: Write and run tests for Nook: JVM unit, property, fuzz, known-answer, integration with fakes, instrumented tests, chaos network profiles, soak and benchmark tests. Use when adding tests or diagnosing test failures.
---

# Android Testing Playbook

## Read first
docs/TESTING_STRATEGY.md.

## Procedure
1. Start with the failure modes: list boundary, error, and adversarial cases before writing the happy path test.
2. Use fakes from core:testing: in-memory signaling hub, loopback peer link with controllable bandwidth, delay, loss and close, deterministic clock, fake keystore, seeded random, fake range source.
3. For pure logic add property-based tests (round trips, invariants of caches and interval structures, monotonic state).
4. For parsers add fuzz targets with mutation and truncation; assert typed errors and bounded allocation.
5. For crypto add known-answer vectors and frozen derivation vectors.
6. For two-peer behavior write integration tests on the loopback link and run them across the chaos matrix.
7. For Android specifics write instrumented tests (encrypted storage inspection, secure flag, manifest assertions, service lifecycle).
8. Record benchmark results with device model in docs/perf when claiming a bound.

## Rules
- Tests are deterministic: no sleeping, no real time, no public internet.
- Each bug fix adds a regression test first.
- Flaky tests are fixed or deleted, never retried into green.

## Pitfalls
Asserting on logs; sharing state between tests; testing implementation details instead of behavior; skipping the failure-path tests.
