---
description: Run the full Nook security review against the threat model and release checklist
---

Run a full security audit of the repository.

1. Use the security-reviewer subagent with the security-review skill across the entire codebase, not just the latest diff.
2. Independently run the automated checks available: manifest assertions, egress allowlist test, log redaction scan, secure flag tests, encrypted storage inspection test, fuzz suite, dependency verification, and dependency list comparison with the allow-list in docs/DECISIONS.md.
3. Walk through the pre-release checklist in docs/SECURITY_AND_THREAT_MODEL.md section 10 item by item with evidence for each.
4. Produce a report saved at docs/release-reports with the current date: findings by severity, evidence per checklist item, items not verifiable without hardware, and a final pass or fail.
5. Fix all Critical and High findings, rerun, and update the report.
