package nook.core.designsystem.color

/**
 * The colours drawn over photos, video and the film player (ADR-085), as plain values so the contrast rule is a JVM
 * test (ADR-122): [ON_MEDIA] text on a [SCRIM_ALPHA] black scrim reaches 4.5:1 over any picture, white included.
 */
object MediaInk {
    /** Light ink over media, slightly off white so it does not glare in a dark room. */
    const val ON_MEDIA = 0xF4F1EC

    /** The scrim's opacity: black at 60 percent (56 percent reached only 4.4:1 over white, ADR-122). */
    const val SCRIM_ALPHA = 0.6f
}
