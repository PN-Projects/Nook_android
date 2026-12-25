package nook.feature.call

import nook.core.designsystem.reaction.ReactionGlyph
import nook.core.protocol.overlay.ReactionKind
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ADR-090: the tray (core:designsystem) and the wire (core:protocol) name the same six reactions by the same codes.
 * The two modules do not depend on each other, so this module, which uses both, holds them together.
 */
class ReactionCodesTest {

    @Test
    fun everyWireReactionHasTheGlyphOfTheSameNameAndCode() {
        assertEquals(
            ReactionKind.entries.map { it.name to it.id },
            ReactionGlyph.entries.map { it.name to it.code },
        )
    }

    @Test
    fun anUnknownCodeShowsAsAHeartRatherThanFailing() {
        assertEquals(ReactionGlyph.Heart, ReactionGlyph.of(0))
        assertEquals(ReactionGlyph.Heart, ReactionGlyph.of(Int.MAX_VALUE))
        ReactionKind.entries.forEach { kind -> assertEquals(kind.name, ReactionGlyph.of(kind.id).name) }
    }
}
