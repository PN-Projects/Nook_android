---
name: compose-ui-system
description: Build or modify Jetpack Compose screens, the Nook design system, motion, haptics, accessibility and the watch overlay UI following docs/UX_SPEC.md. Use for any UI work.
---

# Compose UI System Playbook

## Read first
docs/UX_SPEC.md in full.

## Procedure
1. Use design tokens from core:designsystem only; never hard-code colors, radii, or text styles in feature code. Add new tokens centrally with contrast tested.
2. Screens are stateless composables fed by one immutable UI state and callbacks; side effects collected from the effect channel.
3. Build components for reuse (primary button, pill, card, bubble, sheet, banner, quality indicator); keep them in the design system module.
4. Lists use stable keys and keyset-paged data; avoid recomposition storms; conflate high-frequency state (stats, drift, buffer).
5. Motion follows the durations and easing in the spec; honor reduce-motion; reactions use bounded particle counts.
6. Apply the secure window policy to private screens and dialogs.
7. Accessibility: labels, focus order, 48 dp targets, text scaling to 200 percent, no color-only signals; add screenshot-free tests with semantics.
8. Copy follows the tone guidelines; all strings externalized.

## Quality bar
The result should feel crafted and specific to this product: warm dark palette, soft serif display moments, calm motion. Reject generic Material defaults, stock gradients, and filler illustration.

## Pitfalls
Business logic in UI; unbounded animation objects; blocking the main thread; forgetting landscape layouts for call and player.
