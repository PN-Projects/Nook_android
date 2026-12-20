---
description: Implement a roadmap milestone end to end (for example M3)
argument-hint: [milestone id like M3]
---

Implement milestone $ARGUMENTS from docs/ROADMAP.md.

1. Read CLAUDE.md and every document in /docs that the milestone touches. Read the skills in .claude/skills whose descriptions match the work.
2. Restate the milestone's deliverables and acceptance criteria. Confirm that all earlier milestones pass their gates; if not, stop and report.
3. Write a short plan listing modules, public interfaces, error codes, complexity targets, and tests. Resolve ambiguity using the principle: more private, then more robust, then simpler. Record decisions in docs/DECISIONS.md.
4. Implement in small steps, writing tests alongside code, honoring docs/ENGINEERING_STANDARDS.md (typed errors, timeouts, bounded structures, modularity).
5. Run the full verification (build, unit tests, lint, static analysis, dependency verification, relevant instrumented and chaos tests). Fix everything.
6. If the milestone touches crypto, signaling, storage, manifest, or logging, run the security-reviewer subagent on the changes and fix all Critical, High and Medium findings. If it touches protocol or sessions, run the protocol-engineer subagent too.
7. Update docs where behavior or decisions changed, add a CHANGELOG entry, and commit.
8. Report: what was built, acceptance criteria status with evidence, test results, known limitations, anything that needs two physical phones, and the next milestone.
