---
name: sticker-pipeline
description: Implement or modify sticker creation, conversion (image, GIF, video to static or animated sticker), the sticker editor, packs, tray, locked packs, sticker transfer and deduplication in Nook. Use for core:stickers and feature:stickers.
---

# Sticker Pipeline Playbook

## Read first
docs/STICKERS.md, docs/INTIMATE_MEDIA_PROTECTION.md, docs/PROTOCOL.md section 13.

## Procedure
1. Treat every sticker as intimate media: vault storage only, per-file keys, metadata stripped, crypto-shred on delete.
2. Conversion is streaming: probe first, decode one frame at a time with downsampling, apply editor operations per frame, feed the encoder immediately. Memory must stay constant regardless of frame count; prove it with a test.
3. Fit to size using bounded binary search on quality, then bounded canvas reduction; never loop unboundedly; report why if the hard cap cannot be met.
4. Cancellation works at every frame boundary and deletes partial output.
5. Identity is the hash of canonical bytes, computed while writing. Dedupe by unique hash index; sharing across packs is by reference with reference counting for deletion.
6. Transfer is hash-first: send offer with hash, skip bytes if the partner already has it.
7. Tray and lists decode only visible items; enforce the global animation budget; pause when not visible or when reduce-motion is on.
8. Locked packs and sensitive stickers never appear in recents, search, notifications or caches while locked.
9. Never call an online GIF, sticker, background removal or search service.

## Checklist
- Limits enforced (size, duration, frames, fps, pack counts).
- Typed errors for unsupported or corrupted sources; no crashes on malformed GIFs.
- Tests: corpus-based conversion, memory growth, cancellation, dedupe, pack invariants, storage scan.

## Pitfalls
Decoding all frames into memory; writing temporary plaintext frames to disk; keeping decoded bitmaps in an unbounded cache; exposing sticker files through share intents.
