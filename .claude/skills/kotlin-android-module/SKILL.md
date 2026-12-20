---
name: kotlin-android-module
description: Create or extend a Gradle module, feature, or layer in the Nook Android project following the module layout, layering, error handling and standards. Use when adding a new module, feature screen, use case, repository, or view model.
---

# Kotlin Android Module Playbook

## When to use
Adding or changing any module, feature, use case, repository, or view model.

## Procedure
1. Read docs/ARCHITECTURE.md sections 3 and 4 and docs/ENGINEERING_STANDARDS.md.
2. Decide the owning module. Features go in feature modules; shared logic in core modules; never import one feature from another. If two features need the same thing, move an interface into a core module.
3. Define the public surface first: interfaces and result types in the consumer's module; keep everything else internal.
4. Build the domain layer: one use case per operation, returning typed results from the error taxonomy; no Android classes in domain code where avoidable.
5. Build the data layer: repositories coordinate storage and the peer session; every external collaborator is injected through an interface that has a fake in core:testing.
6. Build the presentation layer: a view model exposing one immutable state flow and one effect channel; screens are stateless composables receiving state and callbacks.
7. State the complexity of every hot path in a short comment and verify bounds on every queue, cache, and buffer.
8. Write tests: JVM unit tests with fakes, plus property tests for pure logic.
9. Run the verify task; fix all warnings.

## Checklist
- Typed errors, timeouts, cancellation handled; no swallowed exceptions.
- No unbounded collections; back-pressure at producer and consumer boundaries.
- Dependency injection used; no global mutable state.
- Strings externalized; accessibility labels present.
- Secure flag applied to screens with private content.

## Pitfalls
Business logic in composables; catching the broadest exception; launching coroutines in global scope; exposing mutable state; features reaching into storage directly instead of repositories.
