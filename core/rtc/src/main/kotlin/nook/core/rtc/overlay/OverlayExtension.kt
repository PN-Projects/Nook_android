package nook.core.rtc.overlay

/**
 * A reader of overlay message types beyond the reactions and texts (ADR-119: types 3 and 4, the call extras). The
 * overlay channel has one consumer, [LiveReactions], which applies the channel's checks to every payload (its session,
 * its age and PROTOCOL.md section 9's limiter of 8 a second, burst 20) before handing a payload whose type byte an
 * extension [owns] to that extension instead of decoding it as a reaction. So features that may not import each other
 * share one channel and one receive bound, and an unknown type still turns the overlay off for the session.
 *
 * An extension keeps no refusal of its own: it reads the shared [OverlayRefusal] that [LiveReactions] writes, so a
 * refusal from any path (a reaction, a text or an extra) turns it off too (ADR-119 item 3).
 */
interface OverlayExtension {
    /** O(1): whether this extension reads overlay messages of [type] (the payload's first byte, 0 to 255). */
    fun owns(type: Int): Boolean

    /**
     * One opened payload of session [epoch], already checked as above. It must not be kept: it is zeroed as soon as
     * this returns. False when it is malformed or not allowed in this session (for example a type whose feature bit
     * the partner did not announce): the overlay is then refused for that session, reactions included (ADR-090 item
     * 5). Called from one collector, in order; it must not block.
     */
    fun accept(epoch: Int, payload: ByteArray): Boolean
}
