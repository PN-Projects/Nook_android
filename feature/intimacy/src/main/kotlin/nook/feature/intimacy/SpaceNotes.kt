package nook.feature.intimacy

import kotlinx.coroutines.flow.first
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Note
import nook.feature.intimacy.wire.NoteKind
import nook.feature.intimacy.wire.Plan
import nook.feature.intimacy.wire.Reply
import nook.feature.intimacy.wire.ReplyAnswer

/**
 * Sparks, notes and sealed invitations (INTIMACY_MODE.md section 3.1, ADR-109 item 7): small sealed values in one
 * add-wins set, riding the chat ratchet with every shared operation (CLAUDE.md rule 19). A partner's note opens when
 * this person chooses; that choice stays on this phone. Bounded: each phone keeps at most [SpaceModel.MY_NOTES] of its
 * own notes and one reply per invitation; a write is O(n) for the n ≤ [SpaceModel.NOTE_READ] items read.
 */
internal class SpaceNotes(private val core: SpaceCore) {
    suspend fun sendSpark(line: Int): Outcome<Unit> = send(Note(NoteKind.Spark, line, null, ""))

    suspend fun sendText(text: String): Outcome<Unit> = send(Note(NoteKind.Note, 0, null, text.trim()))

    suspend fun sendInvitation(plan: Plan, text: String): Outcome<Unit> =
        send(Note(NoteKind.Invitation, 0, plan, text.trim()))

    /** Answers the partner's invitation [invitation]; replaces this person's earlier answer to it. */
    suspend fun reply(invitation: MessageId, answer: ReplyAnswer): Outcome<Unit> =
        core.withTogether { _, seal, content ->
            val target = content.notes.firstOrNull { (item, note) ->
                item.id == invitation && item.valueByPartner && note.kind == NoteKind.Invitation
            } ?: return@withTogether failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            val bytes = core.sealValue(seal, IntimacyCollections.NOTES, IntimacyCollections.ITEM_REPLY) {
                IntimacyWire.encodeReply(Reply(target.first.id.bytes, answer))
            } ?: return@withTogether failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            val earlier = content.replies.filter { (item, reply) ->
                !item.valueByPartner && reply.invitation.contentEquals(invitation.bytes)
            }
            val id = core.engine.newItemId()
            core.engine.change(IntimacyCollections.notes) {
                earlier.forEach { remove(it.first.id) }
                add(id, IntimacyCollections.ITEM_REPLY)
                setValue(id, bytes)
            }
        }

    /** Opens a partner note on this phone only (kept for at most [LocalRecord.MAX_OPENED] notes). */
    suspend fun open(id: MessageId): Outcome<Unit> = core.withOpen { u ->
        val record = u.record.value
        if (record.opened.any { it.contentEquals(id.bytes) }) return@withOpen Outcome.Unit
        val opened = (record.opened + id.bytes).takeLast(LocalRecord.MAX_OPENED)
        core.save(u, record.copy(opened = opened))
    }

    private suspend fun send(note: Note): Outcome<Unit> = core.withTogether { _, seal, _ ->
        if (!note.isValid()) return@withTogether failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val bytes = core.sealValue(seal, IntimacyCollections.NOTES, IntimacyCollections.ITEM_NOTE) {
            IntimacyWire.encodeNote(note)
        } ?: return@withTogether failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        val present = core.engine.items(IntimacyCollections.notes, SpaceModel.NOTE_READ).first()
        val own = present.filter { !it.valueByPartner && it.type == IntimacyCollections.ITEM_NOTE }.sortedBy { it.id }
        val id = core.engine.newItemId()
        core.engine.change(IntimacyCollections.notes) {
            own.take((own.size + 1 - SpaceModel.MY_NOTES).coerceAtLeast(0)).forEach { remove(it.id) }
            add(id, IntimacyCollections.ITEM_NOTE)
            setValue(id, bytes)
        }
    }
}
