---
name: intimacy-mode
description: Implement or modify Nook's separate Intimacy Mode: enabling and locking, separate key tier and store, mutual enablement, consent tools, boundaries map, heat levels, games, Intimacy Call Mode, gallery and identity-protection tools. Use for feature:intimacy and anything that routes intimacy-class data.
---

# Intimacy Mode Playbook

## Read first
docs/INTIMACY_MODE.md, docs/INTIMATE_MEDIA_PROTECTION.md, docs/SECURITY_AND_THREAT_MODEL.md.

## Procedure
1. Keep the feature physically separate: its own navigation graph, dependency injection scope created only when unlocked, its own database and file area under a separate key wrapped with required authentication.
2. Enabling: off by default, adult confirmation, lock policy, relock rules; disabling offers keep or crypto-shred.
3. Mutual features appear only when both have enabled; invitations are neutral cards the recipient can ignore silently; an unavailable response must reveal nothing.
4. Consent tools are mandatory on every activity: mutual heat level, Pause and Stop honored within one second on both phones, safe word, check-ins, aftercare, graceful decline.
5. Boundaries map uses commit-reveal so only mutual matches are revealed.
6. Built-in content stays non-graphic; provide authoring tools for custom cards and local deck import; never inspect or upload custom content.
7. Intimacy Call Mode: mutual consent check, cover, pause, no snapshots, notifications suppressed, end-and-lock gesture.
8. Isolation: exclude from notifications, search, statistics, widgets, suggestions, diagnostics and logs; test it.
9. Devices are P2 and only if every safety requirement in INTIMACY_MODE.md section 3.8 is met.

## Checklist
- Locked means unreadable, not merely hidden.
- Secure windows and blank recents everywhere in the section.
- Tests listed in INTIMACY_MODE.md section 6.

## Pitfalls
Sharing a database or cache with other features; neutral notification text that still hints at content; letting any feature query intimacy data; auto-starting any activity without both partners confirming.
