# ENGINEERING STANDARDS — Nook

These rules apply to every line written for this project. They encode the product owner's requirements: robust, best-performing in algorithmic terms, exceptionally good exception handling, scalable, and modular code that fully accomplishes the required functionality.

## 1. Definition of Done (for any task)

A task is done only when all of these hold:

1. The functionality works end to end against the acceptance criteria in ROADMAP.md.
2. All inputs from outside the module are validated; all failure modes enumerated and handled with typed errors.
3. Algorithmic complexity of hot paths is stated in a comment or doc and meets the targets here.
4. Unit tests cover normal, boundary, and failure cases; protocol and crypto code also has property and known-answer tests.
5. No new lint, static analysis, or compiler warnings; no suppressed warnings without a written reason.
6. No secrets, message content, or full addresses in logs.
7. Module boundaries respected; no cyclic dependencies; no feature-to-feature imports.
8. Documentation updated: the relevant doc in /docs and a DECISIONS.md entry if a rule was bent.
9. The security checklist items touched by the change are re-verified.

## 2. Exception and Error Handling Policy

1. **Typed errors, not strings.** Use the closed taxonomy from ARCHITECTURE.md. Each error has a stable code, a category, a retryability flag, an optional cause, and safe context fields.
2. **Values across boundaries.** Public functions of modules return a result type. Exceptions are for programmer errors only (violated invariants) and are caught at the process edge.
3. **Catch narrowly, at the right layer.** Never catch the broadest exception type except in the single outermost handler of a coroutine scope, and never swallow cancellation.
4. **No silent failures.** Every error path either recovers deterministically, retries with policy, or surfaces to the user via the Error Presenter. A bare log line is not handling.
5. **Retries:** only for errors flagged retryable; exponential back-off with jitter (full jitter by default; the call reconnect uses equal jitter, ADR-060); maximum attempts and maximum elapsed time; cancellable; idempotent operations only (or guarded by idempotency identifiers).
6. **Timeouts everywhere.** Every network, disk-wait, and peer-wait operation has an explicit timeout with a distinct error code.
7. **Resource safety.** Everything closable is closed in all paths using structured resource patterns; native objects (peer connection, factories, codecs, players) have a single owner and a documented disposal order.
8. **Fail safe.** On any cryptographic, signature, replay, or fingerprint failure the session is torn down and an explicit security event is shown; never fall back to an insecure mode.
9. **Poison inputs.** A malformed message from the peer increments a counter and is dropped; after a threshold in a window the session is closed with a protocol error. Exception: on an authenticated session channel the first frame that fails authentication, replay or decoding closes the session (ADR-060).
10. **Global handlers.** An uncaught-exception handler records a redacted local crash record and restarts into a safe screen; background coroutine scopes use supervised handlers that map failures to taxonomy errors.
11. **Invariants.** Use explicit precondition checks for internal assumptions with messages that identify the broken invariant; never use them to validate external input.

## 3. Performance and Algorithmic Rules

| Concern | Required approach | Bound |
|---------|-------------------|-------|
| Chat history paging | Keyset on indexed columns | Page cost independent of history size |
| De-duplication of messages and signaling frames | Hash set with bounded size plus time-ordered eviction | O(1) expected |
| Block cache for Stream mode | Fixed-capacity LRU keyed by block index | O(1) get and put |
| Tracking received byte ranges | Balanced interval structure (sorted map of non-overlapping ranges, merged on insert) | O(log r) per operation, r = ranges |
| Pending request tracking and cancellation | Hash map by identifier plus priority queues | O(1) cancel, O(log p) enqueue |
| Overlay events | Fixed-size ring buffer | O(1) |
| Stats history | Fixed-size ring buffer | O(1) |
| File fingerprint | Constant number of sampled blocks | O(1) in file size |
| Attachment hashing and encryption | Streaming with fixed buffer | O(n) time, O(1) memory |
| Vault listing | Keyset paging with thumbnails only | Page cost independent of vault size |
| Expiry sweeper | Ordered index scan in bounded batches | O(k + log n) |
| Crypto per message | One AEAD operation, no per-message key derivation beyond ratchet step (signaling frames excepted: two HKDFs per frame for unlinkability, rate-limited, ADR-039 item 11) | O(message size) |
| Restored file key (ADR-073) | One HKDF per restored item in a page, and one per Request served (with a vault open of the sealed secret); Requests per item are limited, and all of it only while the visible, stoppable grant lives | O(1) per item |
| SmallChat (ADR-086) | Send: at most 3 mailbox sends per message, O(1) bounds; receive: O(1) amortized join per part, then one X25519 agreement and one rewrite of a box of at most 64 entries; move-in: O(n) opens and inserts in one transaction, plus O(k), k ≤ 128, for the withdrawn ids (also per partner Delete) | O(1) per part; at most 16 × 681 bytes joining and 64 sealed messages kept |
| Together signal (ADR-087) | Decode O(n) in at most 258 bytes; apply O(k) over lists bounded at 16 waiting, 12 cards and 64 seen ids; one state row write of at most about 3.5 KiB; token buckets O(1) | O(1) per signal; state at most about 5 KiB |
| Mailbox frame (ADR-067) | Tag lookup (at most two HKDFs), one Ed25519 verification, then the ratchet step; a day's first frame derives its seed (at most 32 HKDFs); a gap above 64 indices is crossed only within a per-minute budget | O(1) per frame, at most 2,048 HKDFs for a budgeted fast-forward |

Additional rules:
- No quadratic loops over message history, vault, or buffers.
- Never load whole attachments or whole files into memory; always stream with bounded buffers.
- Never allocate based on an unvalidated length from the network.
- Avoid object churn in per-frame and per-chunk paths; reuse buffers through pools with strict bounds.
- UI lists use stable keys, immutable models, and avoid recomposition storms; high-frequency state is conflated.
- Measure before optimizing beyond these rules; record benchmark results in /docs/perf when a bound is claimed.

### 3.1 UI and start-up performance (ADR-111)

Nook must feel instant: no lag on launch, while scrolling the conversation, on the call screen or in the player. The rules follow Android's published guidance: "App startup time" and "Baseline Profiles overview" (developer.android.com/topic/performance), "Jetpack Compose performance" and "Stability in Compose" (developer.android.com/develop/ui/compose/performance), and "JankStats" (developer.android.com/topic/performance/jankstats).

| Concern | Required approach |
|---------|-------------------|
| Interpreted code on first launch | Ship a baseline profile (app/src/main/baseline-prof.txt, plus the generated one in app/src/main/generated/baselineProfiles); profileinstaller installs it on sideloaded APKs. Regenerate it on a device with `./gradlew :app:generateBaselineProfile` after a change to a hot path. |
| Start-up work | Application.onCreate keeps only what must exist before the first window (crash policy, secure window and screenshot choice, discreet mode, the lock and its lifecycle observer, receivers). Engines that only react to stored state are created after it, off the main thread. Never defer anything security-critical. |
| Start-up marker | The activity reports fully drawn (FullyDrawnReporter: `ReportDrawn`, `ReportDrawnWhen`) when the lock screen shows or the conversation's first window is on screen, so time to full display measures real content. |
| UI models | Immutable values compared by value: `@Immutable` data classes, byte arrays compared by content in `equals`; library value types the compiler cannot infer are listed in config/compose/stability.conf. A model whose `equals` is identity defeats skipping. |
| Re-read lists | Keep the instance of every unchanged row between reads (structural sharing, O(n)); a StateFlow then drops an equal window, and Compose skips unchanged rows by reference. |
| Lazy lists | Every `items` call has a stable `key` and a `contentType`. |
| Derived values | `remember(keys)` for values computed from parameters; `derivedStateOf` for values computed from state that changes more often than the result (scroll position to a Boolean, an alpha to "visible"). |
| High-frequency state | Read it in the narrowest scope: a lambda read in a small composable, `Modifier.offset { }`, `graphicsLayer { }` or a draw block, never at the top of a screen. Poll only while something is shown, and format text once per shown unit (a second), not per tick. Clocks wake on the unit boundary. |
| Composition | No I/O, no regex, no `String.format` per frame and no large allocations while composing; decode images off the composition path or once, at display size. |
| Images | Decoded at the size they are shown. Rendering caches are memory-only, bounded (entries and bytes), scoped to a screen or cleared on lock (INTIMATE_MEDIA_PROTECTION.md row 7); never a disk cache. |
| Main thread | No disk or network access. Debug builds run StrictMode (penalty log) to catch violations. |
| Measurement | Debug builds log JankStats frame summaries (counts only, never content). Device numbers come from :baselineprofile's StartupBenchmark (cold start and journey frame timing, with and without the profile) and go to docs/perf with the device named; no number is claimed without a run. `-Pnook.composeReports` writes the Compose compiler's stability report per module (build/reports/compose) for debug compiles. |

## 4. Scalability Rules

- All unbounded growth is forbidden: every list, queue, cache, log, and table has a cap or retention policy.
- Back-pressure is mandatory on every producer–consumer boundary (data channel buffers, file reads, decode).
- The design must hold at 500,000 messages, 50,000 vault items, and files of 20 GiB or more.
- Features are additive modules; adding a new message type or feature must not require editing unrelated modules (registry-based dispatch for protocol types and feature entry points).

## 5. Modularity and Code Structure

- One responsibility per class; small functions; dependency inversion through interfaces defined in the consumer's module.
- Public API surface of each module is minimal; everything else is internal.
- Construction through dependency injection; no global mutable singletons except the injection graph.
- Pure logic is isolated from the Android framework to be tested on the JVM.
- Every external service (clock, random, keystore, brokers, peer connection, file system) is behind an interface with a fake in core:testing.
- Naming reveals intent; no abbreviations other than universally known ones; comment why, not what.

## 6. Concurrency Rules

- Structured concurrency only; every coroutine has an owning scope with a lifecycle.
- Shared mutable state is confined to a single-threaded dispatcher or an actor-style owner; avoid locks; where unavoidable use the narrowest possible critical section and document lock order.
- Flows: cold by default; hot state flows only for state; shared flows only for events with explicit replay and buffer policy; never an unbounded buffer.
- No blocking calls on the main thread or inside coroutine contexts not meant for blocking.

## 7. Security Coding Rules

- Secrets live in dedicated types that zero themselves on close, are excluded from string conversion, and are not serialized.
- Constant-time comparison for any secret or authenticator comparison.
- Random values only from the secure random source.
- No custom cryptography primitives; compose vetted libraries according to SECURITY_AND_THREAT_MODEL.md.
- Every parser is total: any byte sequence yields a value or a typed error.
- Principle of least privilege for permissions, exported components, and file access.

## 8. Code Review Checklist (self-review before declaring done)

1. Could any input make this crash, hang, or allocate without bound?
2. What happens if the network drops right here? If the process dies right here?
3. What is the complexity, and does it grow with history, file size, or time?
4. Is every error either handled, retried by policy, or shown?
5. Could any log line or error message leak content or addresses?
6. Is the code testable without Android? Is it tested?
7. Is anything duplicated that belongs in core?

## 9. Tooling Gates

Static analysis (Detekt plus Android Lint with warnings as errors), formatting check, dependency verification, unit tests, and the instrumentation smoke test must all pass in the local verification command before any milestone is declared complete.
