package nook.feature.watch

import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.watch.TogetherMessage
import nook.core.protocol.watch.WatchMessage

/**
 * Whether the bit-34 watch types (listen tracks, listen skips and photo viewing; PROTOCOL.md section 5.1, ADR-118)
 * may go to, or be read from, a partner that announced [partnerFeatures] in the current session. Both WATCH (control
 * type 7 itself) and LISTEN_VIEW are needed; this build always announces both (feature:call's capabilities). A partner
 * without bit 34 is never sent one of these messages, and one it sends is read as an unknown type. O(1).
 */
internal object TogetherGate {
    fun allows(partnerFeatures: Long?): Boolean = partnerFeatures != null &&
        ProtocolFeatures.has(partnerFeatures, ProtocolFeatures.WATCH) &&
        ProtocolFeatures.has(partnerFeatures, ProtocolFeatures.LISTEN_VIEW)

    /**
     * Whether [message] may go to a partner that announced [partnerFeatures] on the link it would go on (ADR-118 item
     * 6, security review M): a bit-34 message (a listen track's Propose, type 12, or any [TogetherMessage]) only when
     * [allows]; a listen track streamed from this phone also needs WATCH_STREAM. Every other watch message is not
     * gated here. Checked before every send. O(1).
     */
    fun mayGo(message: WatchMessage, partnerFeatures: Long?): Boolean = when {
        message is TogetherMessage -> allows(partnerFeatures)
        message is WatchMessage.Propose && message.listen != null -> allows(partnerFeatures) &&
            (!message.stream || ProtocolFeatures.has(partnerFeatures ?: 0, ProtocolFeatures.WATCH_STREAM))
        else -> true
    }
}
