package nook.feature.intimacy.media

/**
 * What the Just us gallery needs from the person's media settings (FR-MEDIA-6, ADR-121 item 2). The app answers it
 * from the chat's stored "Pause incoming media" setting, so feature:intimacy never imports feature:chat. The binding
 * is required: a build that forgets it does not compile, rather than silently ignoring the pause.
 */
interface IntimacyMediaPort {
    /**
     * Whether the person paused incoming media. Read again on every use (the stored setting is the truth); true when
     * it cannot be read, so a storage problem holds incoming photos rather than letting them in (fail closed).
     */
    suspend fun incomingPaused(): Boolean
}

/** No setting to honour (a test or build without the chat): incoming media is never paused, acceptance still asked. */
internal object NoMediaPause : IntimacyMediaPort {
    override suspend fun incomingPaused(): Boolean = false
}
