package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import nook.feature.call.CallCoordinator
import nook.feature.chat.ChatNotifier
import nook.feature.together.TogetherAwayNotice
import nook.feature.together.TogetherCalls
import javax.inject.Provider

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

    /**
     * ADR-093: "call me when you're free" clears on both phones once a call connects. Read through a Provider, inside
     * the flow, so the Together engine never needs the room connection while the object graph is built.
     */
    @Provides
    fun togetherCalls(coordinator: Provider<CallCoordinator>): TogetherCalls = TogetherCalls {
        flow { emitAll(coordinator.get().view.map { it.connectedAtMillis != null }) }
    }
}
