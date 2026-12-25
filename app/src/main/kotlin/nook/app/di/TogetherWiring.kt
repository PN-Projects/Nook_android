package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.feature.chat.ChatNotifier
import nook.feature.together.TogetherAwayNotice

/**
 * Together (ADR-087) borrows the chat's neutral notification for what arrives while Nook is not in front: the same
 * words, "New message", never a name or what it was, under the person's hide choice and the chat's own spacing.
 * Wired here because features never import each other.
 */
@Module
@InstallIn(SingletonComponent::class)
object TogetherWiring {
    @Provides
    fun togetherAwayNotice(notifier: ChatNotifier): TogetherAwayNotice = TogetherAwayNotice { notifier.onWaiting() }
}
