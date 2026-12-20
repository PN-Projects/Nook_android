---
description: Compare implementation with the docs and report drift
---

Audit the repository against the documents in /docs.

1. For each requirement identifier in docs/PRD.md, locate the implementing code and tests, and mark it Implemented, Partial, Missing, or Deferred with file references.
2. Check module dependencies against docs/ARCHITECTURE.md; report any forbidden imports or cycles.
3. Check wire messages in code against docs/PROTOCOL.md and the entities and indexes against docs/DATA_MODEL.md.
4. Check hot paths against the complexity table in docs/ENGINEERING_STANDARDS.md and list any violations.
5. Report drift in both directions. For each drift decide whether the code or the document should change, explain why, and (after listing them) apply the fixes, recording any deviations as ADRs.
6. End with a table of requirement status and a list of open risks.
