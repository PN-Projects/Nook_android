# STICKERS — Static and Animated Sticker System

Stickers are a first-class chat citizen in Nook: the couple can make stickers from their own images, GIFs and short video clips, organize them into packs, share and co-edit packs, and use them in chat, during calls and over movies. Everything stays on the two phones and follows INTIMATE_MEDIA_PROTECTION.md, because couples often turn private photos into stickers.

## 1. Product Behavior

### 1.1 Ways to get a sticker

| Source | Result |
|--------|--------|
| Any photo (picked, captured in-app, or already in the vault or chat) | Static sticker |
| Any GIF file (picked from the device or already received) | Animated sticker |
| A short video clip (up to a few seconds after trimming) | Animated sticker |
| A text sticker (typed words, chosen font, color, outline, background shape) | Static sticker |
| A drawing made in the sticker editor | Static sticker |
| A sticker received from the partner | Saved copy in a chosen pack |
| Built-in starter packs shipped with the app | Read-only packs the couple can copy from |

### 1.2 "Send as sticker" entry points

1. **Attachment preview screen.** After choosing or capturing an image, the preview offers a mode switch: Photo or Sticker. After choosing a GIF it offers: Send as GIF, or Send as animated sticker. After choosing a video: Send as video, or Make animated sticker (with trimming).
2. **Long-press on any image, GIF or video in chat or vault:** "Make sticker".
3. **Sticker tray:** a plus button opens "Create sticker" with the same sources.
4. **Received sticker:** long-press shows "Save to pack".

Choosing sticker mode opens the Sticker Editor. The editor ends with three actions: Send, Save to pack, and Send and save. Save to pack opens a pack picker listing existing packs (with a Create new pack row at the top, plus the last used pack preselected).

### 1.3 Sticker Editor

Common tools: crop with shape masks (free, square, circle, rounded square, heart, star), pinch to move and scale, eraser and lasso cut-out, restore brush, outline stroke with color and thickness (the classic white sticker border), text overlay, emoji overlay, doodle brush, undo and redo with a bounded history, tag entry (up to three emoji or keywords used for local search), and a sensitive toggle (see section 5).

Optional background removal (P1) runs only on-device using a bundled segmentation model, never through any online service. A manual lasso and eraser must remain fully usable without it.

Animated stickers add a timeline strip: trim start and end, maximum duration indicator, speed control, loop, reverse and boomerang modes, frame rate selector, and a live estimate of the final file size with a warning when close to the limit. Overlays (outline, text, emoji) apply across all frames. Preview plays in a loop exactly as the receiver will see it.

### 1.4 Pack management

- Create, rename, set cover, reorder stickers by dragging, reorder packs, delete stickers, delete packs (with confirmation and undo for ten seconds).
- Move or copy stickers between packs; multi-select supported.
- Merge two packs.
- Duplicate a pack.
- A pack is Static, Animated, or Mixed (derived automatically).
- Pack kinds by origin: **Mine**, **From [partner]** (received pack), **Ours** (collaborative: both can add, rename and reorder), **Built-in** (read-only).
- Locked packs: hidden from the tray and from recents until the user authenticates (see section 5).
- Favorites row and Recents row (most recent and most used) in the tray.
- Limits: 120 stickers per pack, 100 packs, and a soft storage budget displayed in Settings with a cleanup helper (unused for a long time, duplicates).

### 1.5 Receiving and saving

- A sticker arrives like any chat item and displays without a bubble at about 160 dp.
- Tap opens a viewer with the pack name, a Save button, and More from this pack when it belongs to a shared pack.
- Save to pack lets the user choose an existing pack or create "From [partner]" automatically. Saving is idempotent: if the same content already exists in the target pack the app says so; if it exists in another pack it offers to add a reference there.
- Pack share: either partner can send a whole pack. The recipient sees a card with the pack name, cover, count and animated preview, and can Accept (all stickers fetched, missing only), Accept selected, or Decline.

### 1.6 Using stickers elsewhere

- **Reactions:** long-press a message, choose a sticker as the reaction (P1).
- **Watch Together:** send a sticker as a floating reaction over the movie (P1). To make this instant, the app automatically pre-shares the sender's favorite stickers (a small bounded set) with the partner at the start of a watch session.
- **Calls:** place a sticker on one's own video tile for the partner to see as an overlay event (P1); not burned into the video stream.
- **Good morning and good night rituals** can include a sticker (see COUPLE_FEATURES.md).

## 2. Formats and Limits

| Property | Static sticker | Animated sticker |
|----------|----------------|------------------|
| Canonical format | WebP with alpha | Animated WebP with alpha |
| Canvas | Fits within 512 by 512, original aspect preserved, transparent padding allowed | Same |
| Target size | 100 KB or less | 500 KB or less |
| Hard cap | 300 KB | 1.5 MB |
| Duration | n/a | At most 6 seconds |
| Frame rate | n/a | At most 20 frames per second |
| Frames | n/a | At most 120 |
| Loop | n/a | Infinite, with optional boomerang |

A sticker's identity is the hash of its canonical bytes. Metadata (EXIF, location, device, timestamps) is stripped at creation; the canonical container carries no personal metadata.

Playback uses the platform's native animated image decoding. GIF imports are converted to the canonical animated format; the original GIF may optionally be kept in the vault as the source ("Keep original GIF"), off by default.

Compatibility decision: native animated image decoding exists from Android 9 (API 28). See ADR-013 for raising the minimum API level, and ADR-014 for the encoder choice.

## 3. Conversion Pipeline

Described for static first, then animated. All steps are streaming and bounded.

**Static:** decode with downsampling to the target canvas (never decode full-resolution into memory when the source is large), apply editor operations, encode WebP, check size, and if above target reduce quality in a bounded binary search (at most six encodes, so O(log q) encodes), then metadata-free write to the vault through the encryption stream.

**Animated:**
1. Probe the source: frame count, timing, size, without decoding all frames.
2. Apply trim, speed and fps selection to compute the list of source frames to keep; subsample evenly if over the frame cap.
3. Decode frames one at a time with downsampling, apply editor operations, and push each frame into the animation encoder immediately. At most a small constant number of frames exist in memory at any time, so memory is O(1) in frame count and time is O(frames).
4. After encoding, compare size with the target. If above, re-run with a lower quality value chosen by a bounded binary search (at most five passes) and, if still above the hard cap, reduce canvas size by one step and repeat. If it cannot meet the hard cap, tell the user why and suggest a shorter trim.
5. Write into the vault through the encryption stream; compute the content hash during the write.
6. Generate the small cover frame thumbnail stored in the database.

Progress is reported and the operation is cancellable at any frame. Work runs off the main thread with a bounded worker; at most one conversion runs at a time.

## 4. Network Behavior

- A sticker travels as a chat message of kind Sticker. The message carries the content hash, format flag, dimensions, frames, duration and tags; the pack reference is never sent (ADR-070). Because stickers are tiny, they use the transfer channel with the same sealing as all attachments.
- **Hash first (deduplication):** the sender sends the offer with the hash; if the receiver already has those sticker bytes it answers Done without a Request (PROTOCOL.md section 13) and no bytes are transferred. Lookup is O(1) by hash index. The partner's tags are not indexed on arrival: a received sticker enters search only once saved.
- Pack share: PackOffer lists metadata and sticker hashes; the receiver answers with the set of hashes it lacks; only those are transferred.
- Collaborative packs use the shared collections sync engine (PROTOCOL.md section 12): sticker membership, names and ordering synchronize as small operations; sticker bytes are fetched by hash on demand.
- Sending is blocked under the same rules as other intimate media (verified partner, sealed session) when the sticker is flagged sensitive; ordinary stickers follow the standard rules.
- **Restore (M6B part 2b, ADR-073):** a restored sticker message reaches the new phone's library as an offer by hash, its sensitivity included. A sticker already there becomes sensitive if the restored one is, never less so. Its bytes come only when the person taps "Restore sticker" or "Restore photos and files", from the partner's library, under a key made for that message alone. A sensitive one is restored capture-protected.

## 5. Privacy Rules for Stickers

1. Every sticker is stored only in the encrypted vault area; no sticker is ever written to shared storage or the media index.
2. **Sensitive flag.** A sticker made from a photo or clip that was marked or detected as private (any source from the vault flagged sensitive, anything captured in private-call mode, or anything the user marks) is Sensitive. Sensitive stickers appear blurred in lists until tapped, are excluded from recents and from notification content, and cannot be placed into non-locked packs unless the user confirms.
3. **Locked packs.** A pack can be locked: hidden from the tray, search, and recents until the user authenticates with biometrics; it relocks on background. The partner is never told which packs exist; only what is sent or shared explicitly.
4. **No export to other apps.** There is no feature to export packs to other messengers or to the system keyboard sticker APIs. Exporting an individual sticker to the gallery follows the guarded export rule (re-authentication, warning, metadata stripped).
5. **No third-party GIF or sticker services.** No Giphy, Tenor or any online search; GIFs and videos are imported only from local files, and sticker search is local over tags. This protects what the couple searches for and obeys the egress allowlist.
6. **No online background removal or cloud processing** of any kind.
7. **No remote thumbnails or previews**; all previews come from the encrypted database.
8. Deleting a sticker crypto-shreds its file and thumbnail and removes it from every pack; partner copies are the partner's own.

## 6. Performance and Scalability

- Tray lists use paging and lazy loading; only visible items decode.
- A global animation budget limits simultaneous animated stickers on screen (default 6 in chat, 12 in the tray) and pauses all animation when the app is not visible or reduce-motion is on.
- Decoded frames are held in a bounded memory cache keyed by hash with size-based eviction; no disk cache of decoded content.
- Hash index and pack membership queries are indexed (O(log n) or O(1)); a pack open costs time proportional to its size only.
- Tag search uses an index over tags (prefix search O(log n + matches)).
- Duplicate detection when saving: O(1) by hash.

## 7. Requirements

| ID | Requirement | Pri |
|----|-------------|-----|
| FR-STK-1 | Create a static sticker from any image with crop, shapes, cut-out, outline, text, emoji and doodle | P0 |
| FR-STK-2 | "Send as sticker" mode on the image preview screen and "Make sticker" from long-press in chat and vault | P0 |
| FR-STK-3 | Convert a GIF to an animated sticker with trim, speed, loop and size estimate; "Send as GIF" remains available separately | P0 |
| FR-STK-4 | Save to an existing pack or create a new pack at save time; last used pack preselected | P0 |
| FR-STK-5 | Sticker tray with Recents, Favorites, packs, and local tag search; animated preview budget | P0 |
| FR-STK-6 | Pack management: create, rename, cover, reorder, move, copy, merge, duplicate, delete with undo | P0 |
| FR-STK-7 | Receive stickers, view, and save received static and animated stickers to a pack with duplicate detection | P0 |
| FR-STK-8 | Hash-first transfer deduplication | P0 |
| FR-STK-9 | Sensitive flag, blurred display, locked packs with biometric unlock | P0 |
| FR-STK-10 | Built-in starter packs (see COUPLE_UI_AND_ASSETS.md) | P0 |
| FR-STK-11 | Video clip to animated sticker | P1 |
| FR-STK-12 | Text stickers with fonts and outlines | P1 |
| FR-STK-13 | Share a pack with the partner (accept all, accept selected, decline) | P1 |
| FR-STK-14 | Collaborative packs ("Ours") through the shared collections engine | P1 |
| FR-STK-15 | On-device automatic background removal with a bundled model | P1 |
| FR-STK-16 | Sticker reactions on messages; stickers as watch overlay reactions; stickers on call video | P1 |
| FR-STK-17 | Storage manager showing usage and cleanup suggestions | P1 |

## 8. Acceptance Tests

1. A 10 MB GIF with 300 frames converts within the limits, with memory use bounded (no growth with frame count), and plays smoothly on a mid-range phone.
2. Conversion respects cancellation at any frame and leaves no temporary files.
3. A sticker sent twice or already owned by the partner transfers zero bytes the second time.
4. Saving a received sticker into a pack twice reports the duplicate and creates no second entry.
5. A locked pack is invisible in the tray, search and recents until authentication; relocks on background.
6. A sticker created from a sensitive photo is flagged, blurred in lists and excluded from notifications.
7. No sticker file, thumbnail or decoded frame exists outside the vault and bounded memory (storage scan).
8. A pack of 120 animated stickers opens with only visible items decoded and stays within the animation budget.
9. Collaborative pack edits made offline on both phones merge deterministically on reconnect.
10. Metadata sample files (location, camera model) produce stickers with none of it.

## 9. Implementation Notes (M6A, ADR-070)

- **Encoder:** frames are encoded by the platform WebP encoder and wrapped in an animated container by a small pure-Kotlin muxer (resolves ADR-014). GIF and WebP input are parsed by our own bounded decoders.
- **Hash first** uses the transfer channel's Done and Request (PROTOCOL.md section 13), not separate StickerHave and StickerNeed messages. The pack reference is never sent.
- **Built-in packs** are original vector drawings in code, rendered on the phone through the same converter on first open of the tray. They are not bitmaps from the asset pipeline. Read-only.
- **Reordering** uses Move up and Move down buttons (accessible to TalkBack and switch access) instead of dragging.
- **Below Android 9** animated stickers show their first frame.
- **"Make sticker"** comes from the chat long-press menu, the send screen and the vault viewer. Photo and GIF are supported; video (FR-STK-11) and the other P1 items are not built yet. Text stickers use the editor's blank Words canvas.
- **"Keep original GIF"** is not offered: a GIF stays in the vault only when it was sent as a GIF.
