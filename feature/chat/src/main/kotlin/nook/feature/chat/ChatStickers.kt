package nook.feature.chat

import androidx.compose.runtime.Composable
import nook.core.media.VaultRef
import nook.core.stickers.StickerHash

/** A photo or GIF in the vault that the person wants to turn into a sticker. */
class MakeStickerSource(val ref: VaultRef, val gif: Boolean, val sensitive: Boolean) {
    override fun toString(): String = "MakeStickerSource(gif=$gif)"
}

/**
 * The sticker screens chat shows. They live in feature:stickers, and features never import each other
 * (ARCHITECTURE.md section 3), so the app passes them in. Each one is drawn inside chat's own window, so chat's
 * capture protection covers it too.
 */
class ChatStickers(
    /** The tray. [onSend] gets the sticker the person tapped. */
    val tray: @Composable (onSend: (StickerHash) -> Unit, onClose: () -> Unit) -> Unit,
    /** Save to pack, for a sticker the partner sent (FR-STK-7). */
    val saveToPack: @Composable (hash: StickerHash, onDone: () -> Unit) -> Unit,
    /** The editor, started from a chat photo or GIF, or from the send preview (FR-STK-2). */
    val make: @Composable (source: MakeStickerSource, onSend: (StickerHash) -> Unit, onClose: () -> Unit) -> Unit,
)
