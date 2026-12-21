# Nook Spec Pack — Build a Private Couples App with Claude Code

This pack contains everything Claude Code needs to build an Android app for two people: private calls, chat, encrypted media sharing, and synchronized movie watching from local files, with no backend and no server costs.

## Contents

| Path | Purpose |
|------|---------|
| CLAUDE.md | Project memory loaded automatically by Claude Code |
| docs/PRD.md | Product requirements with identifiers and acceptance criteria |
| docs/ARCHITECTURE.md | Modules, peer session, data channels, watch architecture |
| docs/SECURITY_AND_THREAT_MODEL.md | Threat model, crypto design, hardening, release checklist |
| docs/INTIMATE_MEDIA_PROTECTION.md | Highest-priority rules for private photos, videos and chat: leak paths, controls, tests |
| docs/STICKERS.md | Static and animated stickers, packs, editor, conversion pipeline, privacy |
| docs/COUPLE_FEATURES.md | Long-distance couple features: time zones, sealed deliveries, shared spaces, games, date modes |
| docs/COUPLE_UI_AND_ASSETS.md | Couple identity system, themes, components, full asset catalog and generation pipeline |
| docs/CALL_QUALITY.md | Audio and video quality targets, tuning, adaptation, Quality Lab, verification |
| docs/LOCATION_SHARING.md | Live location, find each other, safe walk, SOS, Companion Link |
| docs/HISTORY_AND_RESTORE.md | Full local history, partner-assisted restore, buddy backup, encrypted export |
| docs/FUN_ACTIVITIES.md | Game engine, games, virtual dates, challenges |
| docs/INTIMACY_MODE.md | Separate optional intimacy section with consent tools and its own key tier |
| docs/PROTOCOL.md | Signaling, channel and range-streaming wire specification |
| docs/DATA_MODEL.md | Encrypted storage entities and complexity targets |
| docs/UX_SPEC.md | Design language, screens, interaction details, copy tone |
| docs/ENGINEERING_STANDARDS.md | Robustness, Big-O, error handling, modularity rules |
| docs/TESTING_STRATEGY.md | Test pyramid, fakes, chaos matrix, release plan |
| docs/ROADMAP.md | Milestones M0 to M11 with acceptance criteria |
| docs/DECISIONS.md | ADRs and pending decisions |
| docs/RISKS_AND_LIMITATIONS.md | Honest limits (NAT, uplink, privacy edges) |
| docs/KICKOFF_PROMPTS.md | Ready-to-paste prompts for each stage |
| .claude/skills/ | Sixteen reusable playbooks Claude Code loads on demand |
| .claude/agents/ | Three review and test subagents |
| .claude/commands/ | Three slash commands |

## Building

Requirements: JDK 17 or newer (21 recommended; Android Studio's bundled JBR works), the Android SDK with platform 37.1, and `sdk.dir` in a git-ignored `local.properties` (or `ANDROID_HOME`). Gradle itself is fetched by the wrapper and checked against the SHA-256 pinned in gradle/wrapper/gradle-wrapper.properties.

| Command | What it does |
|---------|--------------|
| `./gradlew verify` | Milestone gate: debug and release (R8) builds, all unit tests, Android lint with warnings as errors, Detekt, manifest and security-XML hardening (debug and release), release dependency allowlist, forbidden API scan, module boundaries, hard-coded endpoint scan, asset licence check |
| `./gradlew :app:assembleDebug` | Debug APK (application id suffix `.debug`) |
| `./gradlew detekt -Pnook.detektAutoCorrect` | Apply formatting fixes |
| `./gradlew --write-verification-metadata sha256 verify` | Regenerate dependency checksums after a reviewed dependency change (ADR-011) |

Every resolved dependency is checked against gradle/verification-metadata.xml; an unknown artifact or changed checksum fails the build. Release signing keys are never committed. The release build is signed only when all four of `NOOK_RELEASE_KEYSTORE` (path to the keystore), `NOOK_RELEASE_KEYSTORE_PASSWORD`, `NOOK_RELEASE_KEY_ALIAS` and `NOOK_RELEASE_KEY_PASSWORD` are set in the environment (in CI, inject them from a secret store such as AWS Secrets Manager); otherwise the release APK is left unsigned and cannot be installed (ADR-052). Keep the keystore outside the repository.

On Windows, keeping the project inside a OneDrive folder can lock build or cache files mid-build (`AccessDeniedException`); pause syncing or move the project outside OneDrive if that happens.

## How to Use

1. Create an empty project folder and extract this zip into it so that CLAUDE.md sits at the root and the .claude folder is preserved (hidden folders must be included).
2. Initialize a git repository and commit the pack as the first commit.
3. Open Claude Code in that folder.
4. Paste the first prompt from docs/KICKOFF_PROMPTS.md (Stage 0), let Claude resolve the pending decisions in docs/DECISIONS.md (library versions, default brokers and STUN servers), and review its choices.
5. Run /implement-milestone M0, then M1, and so on. Commit after each milestone and review the verification summary.
6. After any change that touches crypto, signaling, storage, manifest or logging, run the security-reviewer subagent.
7. Before sharing the APK with your partner, run /security-audit and complete the release plan.

## New in This Revision
Stickers (including image to sticker, GIF to animated sticker, packs, collaborative packs), a long-distance couple feature set, and a couple visual identity with a complete asset plan. Roadmap gained milestones M5A, M6A and M9A to M9D.

## Latest Revision
Live location with safety features, a call-quality engineering plan with measurable targets, a layered encryption stack with a Double Ratchet, a complete local history mirror with partner-assisted restore, a game and activity engine, and a separate optional Intimacy Mode. Roadmap added M4A, M5B, M6B, M9E, M9F and M9G.

## Decisions to Make Early (owner)
1. ADR-020: the preferred ratchet library has a copyleft license; decide whether you are comfortable sharing the source with your partner (or publishing it), or prefer a custom ratchet plus a paid external review.
2. Keep Companion Link enabled on both phones if you want call ringing and safety alerts; it costs some battery.
3. Plan an independent security review before relying on the app for the most sensitive content.

## Four Things To Decide Before You Start

1. **A TURN relay.** Without one, some network pairs will not connect (common on mobile carriers). Plan to configure a small relay on at least one phone; see ADR-007 and R1.
2. **Which films mode.** Large high-bitrate films work best in Sync mode (both phones have the file). Stream mode needs the host's upload speed to exceed the film's bitrate.
3. **Minimum Android version.** Raising the minimum to Android 9 simplifies animated stickers (ADR-013). Check both phones.
4. **The name.** "Nook" is a placeholder; change it in the build identity configuration during M0.

## Honest Summary of Privacy

Nobody running a server can read your messages, photos, calls or films, and nothing is stored anywhere but your two phones. Helpers on the network can see that two IP addresses are talking, and either of you could still capture the other's screen with a separate device. The app is designed so that it never claims more than that.
