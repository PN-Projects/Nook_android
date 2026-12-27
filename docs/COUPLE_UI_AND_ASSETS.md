# COUPLE UI AND ASSETS — Visual System, Assets and Pipeline

This extends UX_SPEC.md with the couple-specific visual identity and the full asset catalog. Quality bar from the owner: the app must look crafted and specific to two people in love, never generic or machine-made. No stock gradient backgrounds, no clip-art hearts, no filler imagery.

## 1. The Couple Identity System

### 1.1 "Us" motif
Two overlapping circles (a soft lens shape where they meet) are the visual signature: avatar pair in the header, the loading indicator, the empty-state ornament, the app icon family and the connection indicator. When the partners are connected the circles slide together; when apart they sit separated by a thin dotted line that shortens as the countdown to the next visit approaches.

### 1.2 Two colors, one blend
Each partner chooses a personal accent from a curated set of twelve harmonized hues. Messages, reactions and cursors use the author's accent. Shared surfaces (the Room hero, countdown ring, call controls, sealed envelopes) use a smooth blend of both accents. All combinations must pass contrast checks automatically; the system adjusts lightness to keep text accessible: each accent and the blend reach 4.5:1 (WCAG 2.1 AA for normal text) on the background, surface and raised surface of every theme, since they are drawn as text as well as fills (ADR-122).

### 1.3 Themes
Ember Night (default dark), Moonlit (cool dark), Rose Dawn (light), Sunset (warm dark with golden accents), and Midnight Black (true black for OLED and sleep call). A Time-aware theme (P2) shifts warmth by the user's local evening.

### 1.4 Two Skies hero
The signature element of the Room screen: two side-by-side procedural skies for the two places, with sun, moon, stars and soft clouds, colors driven by each person's local time. When both are in daylight the skies lighten together; when one sleeps the scene hints at quiet (a small crescent and a "sleeping" tone). Drawn entirely with vector paths and shaders in the UI toolkit: zero image weight, 60 frames per second, reduced to a still image under reduce-motion.

### 1.5 Backgrounds
Chat backgrounds: subtle procedural patterns (constellation, soft grain, drifting petals) plus the option to set a vault image as the background (local). Backgrounds never reduce text contrast below AA; a dim overlay slider is provided.

### 1.6 Avatars
Each partner has an avatar: initials on a blended gradient, or a photo cropped from the vault. The avatar is sent to the partner as a small sealed image on pairing and when changed; it is never stored outside the vault.

## 2. Components Specific to Couple Features

| Component | Description |
|-----------|-------------|
| Couple header | Overlapping avatars, partner name, presence line, distance and time strip |
| Presence pill | Online, In a call, Watching, Asleep, Free to talk, with the mood sticker |
| Countdown ring | Circular progress in the blended gradient with days in serif display type and a small heart that travels around the ring |
| Sealed envelope | A wax-seal envelope card with a countdown or an "open when" label, opening animation on reveal |
| Check-in card | Compact card with icon, time and optional note |
| Timeline | Vertical timeline with milestone nodes, photos and notes |
| Sticker tray | Bottom sheet with Recents, Favorites, pack tabs, search, create button and a locked-pack tab |
| Sticker editor | Full-screen editor with tool rail, canvas, timeline strip for animation, size estimate chip |
| Pack manager | Grid with drag reorder, multi-select action bar and storage chips |
| Hold-hands pad | Large glowing hand outline that responds to both touches |
| Touch canvas | Full-screen soft-glow trails that fade |
| Date card | Event card with two clocks, type icon and accept or propose actions |
| Deck card | Large card with question, flip animation and reveal animation for commit-reveal answers |

## 3. Asset Catalog

All assets are original or under licenses compatible with distribution and recorded in assets/LICENSES. No copyrighted characters or logos.

### 3.1 Icon set (about 90 icons)
Custom line icon family with rounded caps and joins, 24 dp grid, 1.75 dp stroke, optional filled variants for active states. Includes: navigation (room, chat, vault, settings), call (mic, mic off, camera, flip, speaker, earbuds, cover, end), watch (play, pause, seek, audio track, subtitles, speed, reaction tray, bubble, sync), chat (attach, camera, voice, sticker, gif, timer, view once, sensitive, reply, pin, star), couple (heart, two hearts, kiss, hug, hand, envelope, moon, sun, countdown, calendar-heart, cake, ring, plane, suitcase, home), safety (lock, shield, eye off, wipe, verified), games and decks, status and mood.

### 3.2 Illustrations (empty and onboarding states)
Twelve illustrations in one consistent style (soft flat shapes, warm palette, a recurring pair of silhouettes and shared sky): welcome, pairing invitation, waiting for partner, verified, no messages yet, empty vault, empty sticker pack, first countdown, sealed envelope, connection problem, relay explanation, wipe confirmation. Authored as vector drawables; no raster images.

### 3.3 Reaction and ambient animations (procedural, Compose-drawn)
Heart burst, floating hearts, kiss mark, lips-blown kiss, laugh bubbles, fire, tear drop, blush, sparkles, confetti, falling petals, fireworks, shooting star, candle flame, rain on window, heartbeat pulse. Each defined by parameters (particle count, lifespan, gravity, wobble, color roles) so they follow the two-color system. Particle counts are bounded and reduce-motion replaces them with a single fade.

### 3.4 Sounds and haptics
Original short sounds (synthesized or CC0-licensed with license kept): message tick, sticker pop, partner kiss, heart pulse, connect chime, disconnect softly, countdown ticks, sealed reveal, soft alarm, call ringtone "heartbeat" for local use. Haptic patterns: tick, double-tick, heartbeat (lub-dub), kiss (soft pulse), knock (three taps), hug (slow rising), hold hands (sustained gentle). Every sound and haptic has a settings toggle and respects system silent and Do Not Disturb.

### 3.5 App icons
Primary icon (overlapping circles over a night sky), alternate icons (rose, moon, minimal), and discreet-mode aliases with neutral labels and icons (for example a calculator-style or notes-style icon). *Status (ADR-098): not built. An alias must not make Nook pass for another app, so it needs a neutral label and a Nook-owned icon that imitate none; the Quick Settings tile's Lock glyph is the only new icon so far.* Adaptive and monochrome themed variants included.

### 3.6 Fonts
A bundled humanist sans for UI and a soft display serif for numerals and moments; plus a handwritten-style font used only for sealed letters and text stickers. Licenses stored with the assets.

### 3.7 Built-in sticker packs
Each sticker has tags. Static and animated stickers are generated from vector sources by the asset pipeline.

| Pack | Contents |
|------|----------|
| Hearts and Kisses | 24 static (hearts in varied styles, kiss marks, love letters, rings) |
| Cuddles | 12 animated (hug, snuggle, head pat, holding hands, forehead kiss silhouettes) |
| Good Morning and Good Night | 16 (8 static, 8 animated: rising sun, moon with stars, coffee, sleepy) |
| Miss You | 12 (6 static, 6 animated: waiting window, countdown hearts, long-distance plane, heartbeat) |
| Typographic Love Notes | 16 static text stickers in the handwritten font ("thinking of you", "mine", "come here") |
| Together Apart | 12 about long distance (two skies, video call heart, time zones, mailbox, miles apart) |

## 4. Asset Pipeline

- Vector sources and parameter files live in an assets source folder in the repository, separate from the app module.
- A deterministic build-time tool (JVM-based, no network, no external services) renders vectors to the canonical sticker formats, runs the same conversion limits as the in-app pipeline, and fails the build if any asset exceeds its budget.
- Icons and illustrations are shipped as vector drawables; no raster images except where a photograph is impossible to avoid (none planned).
- A license manifest is generated and verified at build time: every asset is original or listed with its license and attribution text; the build fails on any asset without an entry.

## 5. Budgets

| Item | Budget |
|------|--------|
| Total asset weight in the APK | 8 MB or less |
| Fonts | 1.5 MB or less |
| Built-in stickers | 3 MB or less |
| Animations | 60 frames per second on a mid-range phone; no more than 150 live particles at once |
| Two Skies hero | Under 2 ms average frame cost |

## 6. Accessibility and Motion

Every animation has a reduced version; reactions announce a text description for screen readers; color pair contrast verified automatically; haptic and sound intensity adjustable; all couple components have semantic labels.

## 7. Quality Review Checklist for UI Work

1. Does it feel specific to two people, or could it be any app? If generic, redesign.
2. Do both partners' colors appear naturally?
3. Are shared moments (connection, reveal, countdown) given a small, meaningful animation?
4. Is the information density calm, with generous spacing and consistent radii?
5. Does it still work at 200 percent text size and in landscape?
6. Does the copy sound like a person, not a product?
