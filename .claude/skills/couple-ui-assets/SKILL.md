---
name: couple-ui-assets
description: Build couple-specific UI (Two Skies hero, countdown ring, sealed envelope, couple header, themes, per-partner accent blending) and generate or integrate icons, illustrations, reaction animations, sounds, haptics, app icons and starter sticker packs through the asset pipeline. Use for anything in core:designsystem, core:assets or couple feature screens.
---

# Couple UI and Assets Playbook

## Read first
docs/COUPLE_UI_AND_ASSETS.md, docs/UX_SPEC.md, docs/COUPLE_FEATURES.md.

## Procedure
1. Use design tokens and the two-accent system; compute blended colors centrally and verify contrast automatically for every pairing.
2. Build signature components first (couple header, Two Skies, countdown ring, sealed envelope, sticker tray) as reusable composables with previews for each theme and both accent pairs.
3. Procedural visuals (skies, particles, trails) are drawn with bounded counts, measured against the frame budget, and have reduced-motion versions.
4. Assets come from the pipeline: vector sources and parameters in the assets folder; a deterministic JVM tool renders stickers and checks budgets; icons and illustrations ship as vector drawables.
5. Every asset has a license entry; the build fails otherwise. Never use copyrighted characters, logos or unlicensed fonts and sounds.
6. Respect weight budgets and verify them in the build.
7. Review against the quality checklist at the end of COUPLE_UI_AND_ASSETS.md; redesign anything that feels generic.

## Checklist
- Landscape, 200 percent text, TalkBack labels, haptics and sounds with toggles and silent-mode respect.
- Secure window policy still applied on private screens.
- No image or font loaded from the network.

## Pitfalls
Hard-coded colors; unbounded particles; raster illustrations; forgetting reduced-motion; decorative gradients that lower contrast.
