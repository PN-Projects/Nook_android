package nook.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.feature.call.notes.CallNoteLines
import nook.feature.chat.ChatEngine
import javax.inject.Provider

/**
 * Call notes (ADR-114) are written in the call and opened from the chat's "Call note" line, which the chat engine
 * writes as a local line (never sent). Wired here because features never import each other. The engine is read through
 * a Provider, at each pass, so building the call notes never builds the chat engine early.
 */
@Module
@InstallIn(SingletonComponent::class)
object CallNotesWiring {
    @Provides
    fun callNoteLines(chat: Provider<ChatEngine>): CallNoteLines = CallNoteLines { chat.get().lineCallNotes() }
}
