package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.result.Outcome
import nook.core.storage.db.ChatSettingKeys
import nook.feature.chat.ChatStore
import nook.feature.intimacy.media.IntimacyMediaPort
import javax.inject.Singleton

/**
 * The Just us gallery honours "Pause incoming media" (FR-MEDIA-6, ADR-121 item 2): feature:intimacy asks through
 * [IntimacyMediaPort] and the app answers from the chat's stored setting, so neither feature imports the other.
 */
@Module
@InstallIn(SingletonComponent::class)
object IntimacyMediaWiring {
    @Provides
    @Singleton
    fun intimacyMediaPort(store: ChatStore): IntimacyMediaPort = ChatMediaPause(store)
}

/** One setting read per question, O(1). The stored setting is the truth; unreadable (locked, I/O) counts as paused. */
private class ChatMediaPause(private val store: ChatStore) : IntimacyMediaPort {
    override suspend fun incomingPaused(): Boolean =
        when (val read = store.transaction { it.setting(ChatSettingKeys.MEDIA_PAUSED) }) {
            // Fail closed: a setting that cannot be read holds incoming photos rather than letting them in.
            is Outcome.Failure -> true
            is Outcome.Success -> read.value == ON
        }

    private companion object {
        const val ON = "1"
    }
}
