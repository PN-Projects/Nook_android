package nook.feature.call

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.rtc.LocationMailbox
import nook.core.rtc.LocationTransport
import nook.core.signaling.mailbox.Mailbox
import nook.feature.call.companion.MailboxLocationLink
import javax.inject.Singleton

/**
 * Live location's two paths out of this feature (ADR-106, ADR-117), kept apart from [CallModule] so each module stays
 * within the function bound. feature:location takes them from here without importing this feature.
 */
@Module
@InstallIn(SingletonComponent::class)
object CallLocationModule {
    /** Live location's pipe, the same session's location channel (ADR-106). */
    @Provides
    fun locationTransport(coordinator: CallCoordinator): LocationTransport = coordinator

    /** Location's mailbox path (ADR-117): fed by the Companion Link's inbox; feature:location publishes on it. */
    @Provides
    @Singleton
    fun mailboxLocationLink(mailbox: Mailbox): MailboxLocationLink = MailboxLocationLink(mailbox)

    @Provides
    fun locationMailbox(link: MailboxLocationLink): LocationMailbox = link
}
