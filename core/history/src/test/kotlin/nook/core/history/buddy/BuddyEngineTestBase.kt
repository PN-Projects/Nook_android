package nook.core.history.buddy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.buddy.RecoveryCode
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.buddy.BuddyMessage
import nook.core.protocol.chat.MessageId
import nook.core.storage.db.BuddyKeys
import nook.core.storage.db.ChatSettingKeys
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertTrue

/**
 * The two-phone harness the buddy engine tests share (ADR-104): an owner with one sticker in one pack, a keeper,
 * the wire between them and the helpers that read what each phone holds.
 */
@OptIn(ExperimentalCoroutinesApi::class) // advanceTimeBy, runCurrent
open class BuddyEngineTestBase {
    protected val sticker = BuddyStickers.bytes(60_000)
    protected val other = BuddyStickers.bytes(90_000)

    protected fun TestScope.settle(rounds: Int = 6) = repeat(rounds) {
        advanceTimeBy(SETTLE_MILLIS)
        runCurrent()
    }

    protected fun TestScope.phones(): Triple<BuddyPhone, BuddyPhone, BuddyWire> {
        val owner = BuddyPhone("o", this, 1)
        val keeper = BuddyPhone("k", this, 2)
        owner.store.pairing = BuddyPairing("keeper", PAIRED_AT)
        keeper.store.pairing = BuddyPairing("owner", PAIRED_AT)
        owner.store.settings[ChatSettingKeys.AUTO_ACCEPT_MEDIA] = "1"
        owner.store.settings["lock.pin"] = "never"
        owner.store.addSticker(BuddyStickers.record(sticker), sticker)
        owner.store.packs["P1"] = BuddyRecord.Pack("P1", "Ours", false, false, null, 5)
        owner.store.memberships += BuddyRecord.Membership("P1", MemoryBuddyStore.sha(sticker), "a", 6)
        return Triple(owner, keeper, BuddyWire(this, owner, keeper))
    }

    protected suspend fun enable(owner: BuddyPhone, seed: Long = 9): RecoveryCode {
        val code = RecoveryCode.generate(SeededRandomSource(seed))
        val result = code.secret().use { owner.engine.enable(it, BuddyLimits.ALL_PARTS) }
        assertTrue(result is Outcome.Success)
        return code
    }

    internal fun kept(keeper: BuddyPhone): StoredBlob? = StoredBlob.parse(keeper.store.settings[BuddyKeys.HELD_BLOB])

    internal fun own(owner: BuddyPhone): StoredBlob? = StoredBlob.parse(owner.store.settings[BuddyKeys.OWN_BLOB])

    protected suspend fun askBack(phone: BuddyPhone, code: RecoveryCode): Outcome<Unit> =
        code.secret().use { phone.engine.askBack(it) }

    protected fun encoded(message: BuddyMessage): ByteArray = (BuddyCodec.encode(message) as Outcome.Success).value

    /** The live Keep offer's transfer key, read from the in-memory seal (label, a zero, the key). */
    protected fun transferKey(owner: BuddyPhone): SecretBytes {
        val offer = LiveOffer.parse(owner.store.settings[BuddyKeys.OWN_OFFER])!!
        val bound = ("buddy:" + offer.id.text).toByteArray().size + 1
        return SecretBytes.copyOf(offer.sealedKey.copyOfRange(bound, offer.sealedKey.size))
    }

    protected suspend fun newLiveOffer(owner: BuddyPhone, hash: String): String {
        val id = MessageId.of(2, ByteArray(10) { 1 })
        val key = ByteArray(32) { (it * 7 + 1).toByte() }
        val sealed = (owner.store.sealTransferKey("buddy:" + id.text, key) as Outcome.Success).value
        return LiveOffer(id, sealed, hash).encode()
    }

    protected fun contains(haystack: ByteArray, needle: ByteArray): Boolean =
        (0..haystack.size - needle.size).any { i -> needle.indices.all { haystack[i + it] == needle[it] } }

    companion object {
        const val SETTLE_MILLIS = 1_000L
        const val PAIRED_AT = 1_700_000_000_000L
        const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }
}
