package nook.core.shared

/**
 * What feature:chat links Together signals through (ADR-087): "thinking of you" pulses and "Can you talk?", carried
 * as chat type 14 inside the chat ratchet behind Caps feature bit 26. Its own type, so injection tells it from shared
 * sync, and so feature:chat and feature:together meet here, in a core module, without importing each other
 * (ARCHITECTURE.md section 3). The [SharedLink] contract is unchanged: sends are sealed by the Double Ratchet inside
 * the session's own channel encryption, never under a static key (CLAUDE.md rule 19).
 */
interface TogetherSyncPort : SharedSyncPort
