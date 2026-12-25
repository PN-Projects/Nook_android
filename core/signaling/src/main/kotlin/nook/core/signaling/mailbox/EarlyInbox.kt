package nook.core.signaling.mailbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NoOpLogger
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.protocol.mailbox.SmallChatCodec
import nook.core.protocol.mailbox.SmallText
import java.nio.ByteBuffer

/** A short message that reached this closed Nook early (ADR-086), with its sender's clock; never in toString. */
class EarlyText(val text: SmallText, val sentAt: Long) {
    override fun equals(other: Any?): Boolean = other is EarlyText && other.text == text && other.sentAt == sentAt

    override fun hashCode(): Int = text.hashCode()

    override fun toString(): String = "EarlyText(redacted)"
}

/** What became of one SmallChat part (ADR-086). */
enum class EarlyResult {
    /** More parts to come (or the joined parts did not form a message). */
    Partial,

    /** A complete message, now kept for the chat. */
    Kept,

    /** A complete message that is not kept: the switch is off, the box is not ready or full, or storage failed. */
    NotKept,

    /** A message already kept. */
    Duplicate,
}

/**
 * Joins SmallChat parts into messages (ADR-086). At most [capacity] messages wait for parts, each for at most
 * [ttlMillis] on the boot clock; the oldest goes first when full. A part that repeats is ignored; a part count that
 * disagrees with its message's drops the message, a single-part message included. O(1) amortized per part; memory
 * at most [capacity] × [SmallChatCodec.MAX_PAYLOAD] bytes of chunks, zeroed when dropped. Not thread-safe:
 * [EarlyInbox] confines it.
 */
internal class SmallChatAssembler(
    private val capacity: Int = MAX_PARTIAL,
    private val ttlMillis: Long = PARTIAL_TTL_MILLIS,
) {
    private class Partial(val parts: Int, val started: Long, val sentAt: Long) {
        val chunks = arrayOfNulls<ByteArray>(parts)
        var have = 0

        fun wipe() = chunks.forEach { it?.fill(0) }
    }

    /** Insertion order is age order: expiry and eviction look at the head only. */
    private val partials = LinkedHashMap<ByteBuffer, Partial>()

    /** The message [part] completes, or null (more parts to come, refused or malformed). */
    fun accept(part: MailboxMessage.SmallChat, nowMillis: Long): EarlyText? {
        expire(nowMillis)
        val key = ByteBuffer.wrap(part.id)
        val known = partials[key]
        if (known != null && known.parts != part.parts) {
            partials.remove(key)?.wipe()
            part.wipe()
            return null
        }
        if (part.parts == 1) return join(part.id, listOf(part.chunk), part.sentAt).also { part.wipe() }
        val partial = known ?: Partial(part.parts, nowMillis, part.sentAt).also { fresh ->
            if (partials.size >= capacity) evictOldest()
            partials[key] = fresh
        }
        val held = partial.chunks[part.part]
        // A repeat is zeroed, unless it is the very array already held.
        if (held != null) return null.also { if (held !== part.chunk) part.wipe() }
        partial.chunks[part.part] = part.chunk
        partial.have++
        if (partial.have < partial.parts) return null
        partials.remove(key)
        val chunks = partial.chunks.map { it ?: return null }
        return join(part.id, chunks, partial.sentAt).also { partial.wipe() }
    }

    fun clear() {
        partials.values.forEach(Partial::wipe)
        partials.clear()
    }

    private fun join(id: ByteArray, chunks: List<ByteArray>, sentAt: Long): EarlyText? =
        (SmallChatCodec.join(id, chunks) as? Outcome.Success)?.value?.let { EarlyText(it, sentAt) }

    private fun expire(nowMillis: Long) {
        val iterator = partials.values.iterator()
        while (iterator.hasNext()) {
            val oldest = iterator.next()
            // A boot clock never goes back; a negative age is treated as fresh.
            if (nowMillis - oldest.started <= ttlMillis) break
            oldest.wipe()
            iterator.remove()
        }
    }

    private fun evictOldest() {
        val iterator = partials.values.iterator()
        if (iterator.hasNext()) {
            iterator.next().wipe()
            iterator.remove()
        }
    }

    companion object {
        const val MAX_PARTIAL = 16
        const val PARTIAL_TTL_MILLIS = 5L * 60 * 1000
    }
}

/**
 * Short messages kept for the chat while Nook is closed (ADR-086), **write-only while locked**:
 *
 * - **The box** ([box], a record under a Keystore key with no user authentication, so the Companion Link can add to
 *   it on a locked phone) holds an X25519 public key, a tag key and the kept messages, each sealed to that public
 *   key: an ephemeral X25519 agreement, HKDF-SHA256 and XChaCha20-Poly1305. A message is named by a keyed tag, never
 *   its id. Nothing in the box opens a kept message.
 * - **The private key** ([keys], a record under a Keystore key that needs an unlocked device) is created by the chat
 *   after an unlock ([prepare]), bound to the pairing, and read only to move kept messages in ([take]).
 * - **Rotation.** Once everything kept was moved in, both records are crypto-shredded; the next unlock makes new
 *   keys, so a message moved in cannot be opened from an old copy of the box.
 * - **Shredding.** Both records go whenever [enabled] turns off, on [wipe] (the Mailbox's receiving tier shreds with
 *   it: the Companion Link turned off, unpairing, trust loss, restore), on a pairing that does not match, and on a
 *   record that does not parse. A failed shred is tried again.
 *
 * Bounded: at most [MAX_MESSAGES] messages (a full box refuses the newest, which the chat ratchet delivers anyway).
 * Keeping one rewrites the box: O(n) with n ≤ [MAX_MESSAGES] (at most [MAX_BOX] bytes) and one X25519 agreement.
 * Every access is confined by one mutex and not cancellable. Thread-safe.
 */
@Suppress("TooManyFunctions") // Two records, sealing, opening and shredding, kept in one confinement domain.
class EarlyInbox(
    private val box: MailboxVault,
    private val keys: MailboxVault,
    /** "Receive short messages while Nook is closed", with the Companion Link on. */
    val enabled: StateFlow<Boolean>,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val scope: CoroutineScope,
    private val logger: NookLogger = NoOpLogger(),
) {
    private class Box(val publicKey: ByteArray, val tagKey: ByteArray, val entries: List<Entry>)

    private class Entry(val tag: ByteArray, val sealed: ByteArray)

    private class Keys(val privateKey: SecretBytes, val binding: ByteArray)

    private val mutex = Mutex()
    private val assembler = SmallChatAssembler()
    private val version = MutableStateFlow(0L)

    /** Moves on whenever a message was kept: the chat then moves the box in, if it can. */
    val changed: StateFlow<Long> = version.asStateFlow()

    init {
        scope.launch {
            enabled.collect { on -> if (!on) wipe() }
        }
    }

    /** One SmallChat part from the partner; [EarlyResult] says what became of it. */
    suspend fun accept(part: MailboxMessage.SmallChat): EarlyResult = mutex.withLock {
        withContext(NonCancellable) {
            // Joined even while off (memory only), so a message counts once, never once per part (reviews L1, L5).
            val text = assembler.accept(part, clock.bootElapsedMillis()) ?: return@withContext EarlyResult.Partial
            if (!enabled.value) return@withContext EarlyResult.NotKept
            keepLocked(text).also { result ->
                if (result == EarlyResult.Kept) version.update { it + 1 }
            }
        }
    }

    /**
     * Makes the keys for [binding] (the pairing, [bindingOf]) when there are none or they belong to another pairing,
     * which is shredded first. Needs an unlocked device; does nothing while [enabled] is off.
     */
    suspend fun prepare(binding: ByteArray): Outcome<Unit> = mutex.withLock {
        withContext(NonCancellable) {
            if (!enabled.value) return@withContext Outcome.Unit
            val held = when (val read = readKeys()) {
                is Outcome.Failure -> return@withContext read
                is Outcome.Success -> read.value
            }
            val boxed = when (val read = readBox()) {
                is Outcome.Failure -> return@withContext read.also { held?.privateKey?.close() }
                is Outcome.Success -> read.value
            }
            val ready = held != null && boxed != null && held.binding.contentEquals(binding)
            held?.privateKey?.close()
            if (ready) return@withContext Outcome.Unit
            wipeLocked()
            create(binding)
        }
    }

    /**
     * What is kept for [binding], oldest first; empty when nothing is. Kept messages of another pairing are shredded,
     * never returned. A failure is temporary (a record cannot be read now, for example the device is locked).
     */
    suspend fun take(binding: ByteArray): Outcome<List<EarlyText>> = mutex.withLock {
        withContext(NonCancellable) {
            val held = when (val read = readKeys()) {
                is Outcome.Failure -> return@withContext read
                is Outcome.Success -> read.value ?: return@withContext Outcome.Success(emptyList())
            }
            held.privateKey.use { privateKey ->
                if (!held.binding.contentEquals(binding)) {
                    wipeLocked()
                    return@withContext Outcome.Success(emptyList())
                }
                val boxed = when (val read = readBox()) {
                    is Outcome.Failure -> return@withContext read
                    is Outcome.Success -> read.value ?: return@withContext Outcome.Success(emptyList())
                }
                val opened = boxed.entries.map { entry -> entry to open(privateKey, boxed.publicKey, entry.sealed) }
                // An entry that does not open never will: dropped now, so the box can still empty and rotate (L4).
                val readable = opened.filter { it.second != null }
                if (readable.size < opened.size) {
                    val saved = if (readable.isEmpty()) {
                        rotateLocked()
                    } else {
                        saveBox(Box(boxed.publicKey, boxed.tagKey, readable.map { it.first }))
                    }
                    if (saved is Outcome.Failure) return@withContext saved
                }
                Outcome.Success(readable.mapNotNull { it.second })
            }
        }
    }

    /**
     * Forgets the messages the chat took; once nothing is left, both records are shredded and fresh keys for the same
     * pairing are made at once, in this critical section, so the next spell apart is kept too (reviews H2, L9).
     */
    suspend fun remove(taken: List<EarlyText>): Outcome<Unit> = mutex.withLock {
        withContext(NonCancellable) {
            val boxed = when (val read = readBox()) {
                is Outcome.Failure -> return@withContext read
                is Outcome.Success -> read.value ?: return@withContext Outcome.Unit
            }
            val gone = taken.mapTo(HashSet()) { ByteBuffer.wrap(tagOf(boxed.tagKey, it.text.id)) }
            val left = boxed.entries.filter { ByteBuffer.wrap(it.tag) !in gone }
            if (left.isEmpty()) rotateLocked() else saveBox(Box(boxed.publicKey, boxed.tagKey, left))
        }
    }

    /**
     * Shreds both records and makes fresh keys for the pairing they were bound to; parts being joined stay. Without
     * readable keys (or with the switch off) it only shreds: the next unlock prepares again.
     */
    private suspend fun rotateLocked(): Outcome<Unit> {
        val binding = (readKeys() as? Outcome.Success)?.value?.let { held ->
            held.privateKey.close()
            held.binding
        }
        val wiped = wipeLocked(clearParts = false)
        if (wiped is Outcome.Failure || binding == null || !enabled.value) return wiped
        return create(binding)
    }

    /**
     * Crypto-shreds both records and forgets parts in memory, trying again on failure (the switch or the Companion
     * Link turned off, unpairing, trust loss, a restore).
     */
    suspend fun wipe(): Outcome<Unit> {
        var result: Outcome<Unit> = Outcome.Unit
        for (attempt in 0 until SHRED_ATTEMPTS) {
            result = mutex.withLock { withContext(NonCancellable) { wipeLocked() } }
            if (result is Outcome.Success) break
            delay(SHRED_RETRY_MILLIS * (attempt + 1))
        }
        if (result is Outcome.Failure) logger.debug(TAG, SHRED_FAILED)
        return result
    }

    /** [wipe] on this inbox's own scope, so leaving a screen cannot cancel it (protocol review M2). */
    fun shredNow() {
        scope.launch { wipe() }
    }

    private suspend fun keepLocked(text: EarlyText): EarlyResult {
        val boxed = (readBox() as? Outcome.Success)?.value ?: return EarlyResult.NotKept
        val tag = tagOf(boxed.tagKey, text.text.id)
        if (boxed.entries.any { it.tag.contentEquals(tag) }) return EarlyResult.Duplicate
        if (boxed.entries.size >= MAX_MESSAGES) return EarlyResult.NotKept
        val sealed = seal(boxed.publicKey, text) ?: return EarlyResult.NotKept
        val saved = saveBox(Box(boxed.publicKey, boxed.tagKey, boxed.entries + Entry(tag, sealed)))
        return if (saved is Outcome.Success) EarlyResult.Kept else EarlyResult.NotKept
    }

    private suspend fun create(binding: ByteArray): Outcome<Unit> {
        val pair = when (val made = X25519.generate(random)) {
            is Outcome.Failure -> return made
            is Outcome.Success -> made.value
        }
        return pair.use {
            val keyRecord = pair.privateKey.read { private -> encodeKeys(private, binding) }
            val savedKeys = SecretBytes.adopt(keyRecord).use { record -> keys.save(record) }
            if (savedKeys is Outcome.Failure) return savedKeys
            val tagKey = random.nextBytes(TAG_KEY_SIZE)
            val saved = saveBox(Box(pair.publicKey, tagKey, emptyList()))
            tagKey.fill(0)
            // Never a private key without its box: the next unlock tries again from nothing.
            if (saved is Outcome.Failure) wipeLocked()
            saved
        }
    }

    private suspend fun wipeLocked(clearParts: Boolean = true): Outcome<Unit> {
        if (clearParts) assembler.clear()
        val boxed = box.wipe()
        val keyed = keys.wipe()
        return if (boxed is Outcome.Failure) boxed else keyed
    }

    /** The box, or null when there is none; a box that does not parse is shredded with its keys. */
    private suspend fun readBox(): Outcome<Box?> = when (val read = box.load()) {
        is Outcome.Failure -> read
        is Outcome.Success -> {
            val record = read.value
            val decoded = record?.use { secret -> secret.read(::decodeBox) }
            if (record != null && decoded == null) {
                logger.debug(TAG, CORRUPT)
                wipeLocked()
            }
            Outcome.Success(decoded)
        }
    }

    /** The private key and its pairing, or null when there are none; a record that does not parse is shredded. */
    private suspend fun readKeys(): Outcome<Keys?> = when (val read = keys.load()) {
        is Outcome.Failure -> read
        is Outcome.Success -> {
            val record = read.value
            val decoded = record?.use { secret -> secret.read(::decodeKeys) }
            if (record != null && decoded == null) {
                logger.debug(TAG, CORRUPT)
                wipeLocked()
            }
            Outcome.Success(decoded)
        }
    }

    private suspend fun saveBox(boxed: Box): Outcome<Unit> =
        SecretBytes.adopt(encodeBox(boxed)).use { record -> box.save(record) }

    /** Ephemeral X25519 to [publicKey], HKDF-SHA256, XChaCha20-Poly1305; null on a primitive failure. */
    private fun seal(publicKey: ByteArray, text: EarlyText): ByteArray? {
        val payload = SmallChatCodec.payloadOf(text.text) ?: return null
        val plain = ByteBuffer.allocate(MailboxCodec.MESSAGE_ID_SIZE + Long.SIZE_BYTES + payload.size)
            .put(text.text.id).putLong(text.sentAt).put(payload).array()
        payload.fill(0)
        val ephemeral = (X25519.generate(random) as? Outcome.Success)?.value ?: return null.also { plain.fill(0) }
        return ephemeral.use {
            val ephemeralPublic = ephemeral.publicKey
            val key = entryKey(ephemeral.privateKey, publicKey, ephemeralPublic, publicKey)
                ?: return@use null.also { plain.fill(0) }
            val sealed = key.use {
                XChaCha20Poly1305.seal(key, plain, entryAd(ephemeralPublic, publicKey), random)
            }
            plain.fill(0)
            (sealed as? Outcome.Success)?.value?.let { ephemeralPublic + it }
        }
    }

    /** The kept message in [sealed], or null when it does not open (a damaged or foreign entry is skipped). */
    private fun open(privateKey: SecretBytes, publicKey: ByteArray, sealed: ByteArray): EarlyText? {
        if (sealed.size !in X25519.KEY_SIZE + XChaCha20Poly1305.OVERHEAD + ENTRY_HEADER + 2..MAX_SEALED) return null
        val ephemeralPublic = sealed.copyOfRange(0, X25519.KEY_SIZE)
        val key = entryKey(privateKey, ephemeralPublic, ephemeralPublic, publicKey) ?: return null
        val body = sealed.copyOfRange(X25519.KEY_SIZE, sealed.size)
        val plain = key.use { XChaCha20Poly1305.open(key, body, entryAd(ephemeralPublic, publicKey)) }
        val bytes = (plain as? Outcome.Success)?.value ?: return null
        return try {
            val buffer = ByteBuffer.wrap(bytes)
            val id = ByteArray(MailboxCodec.MESSAGE_ID_SIZE).also { buffer.get(it) }
            val sentAt = buffer.getLong()
            val payload = ByteArray(buffer.remaining()).also { buffer.get(it) }
            val text = SmallChatCodec.textOf(id, payload)
            payload.fill(0)
            (text as? Outcome.Success)?.value?.let { EarlyText(it, sentAt) }
        } finally {
            bytes.fill(0)
        }
    }

    /** HKDF over the X25519 agreement of [privateKey] with [peer], salted with both public keys. */
    private fun entryKey(
        privateKey: SecretBytes,
        peer: ByteArray,
        ephemeralPublic: ByteArray,
        boxPublic: ByteArray,
    ): SecretBytes? {
        val shared = (X25519.agree(privateKey, peer) as? Outcome.Success)?.value ?: return null
        return shared.use {
            val derived = Hkdf.sha256(
                shared,
                ephemeralPublic + boxPublic,
                DomainLabel.EarlyInboxEntry.associatedData(),
                XChaCha20Poly1305.KEY_SIZE,
            )
            (derived as? Outcome.Success)?.value
        }
    }

    companion object {
        /** The most messages kept at once. */
        const val MAX_MESSAGES = 64

        private const val BOX_VERSION = 2
        private const val KEYS_VERSION = 1
        private const val TAG_SIZE = 16
        private const val TAG_KEY_SIZE = 32
        private const val BINDING_SIZE = 32

        /** Inside an entry: the message id and the sender's clock, before the payload. */
        private const val ENTRY_HEADER = MailboxCodec.MESSAGE_ID_SIZE + Long.SIZE_BYTES

        /** The largest sealed entry: the ephemeral key, the AEAD's nonce and tag, and the largest message. */
        const val MAX_SEALED = X25519.KEY_SIZE + XChaCha20Poly1305.OVERHEAD + ENTRY_HEADER + SmallChatCodec.MAX_PAYLOAD

        private const val BOX_HEADER = 1 + X25519.KEY_SIZE + TAG_KEY_SIZE + 1

        /** The largest box: header and [MAX_MESSAGES] entries of the largest size, each with its tag and length. */
        const val MAX_BOX = BOX_HEADER + MAX_MESSAGES * (TAG_SIZE + 2 + MAX_SEALED)

        /** The keys record: version, private key and pairing binding. */
        const val KEYS_SIZE = 1 + X25519.KEY_SIZE + BINDING_SIZE

        private const val SHRED_ATTEMPTS = 3
        private const val SHRED_RETRY_MILLIS = 250L

        private val TAG = LogTag.of("EarlyInbox")
        private val CORRUPT = LogEvent.of("early.corrupt")
        private val SHRED_FAILED = LogEvent.of("early.shred_failed")

        /** What a box is bound to: the partner's identity fingerprint and when the pairing began. */
        fun bindingOf(fingerprint: ByteArray, pairedAtMillis: Long): ByteArray = Sha256.digest(
            DomainLabel.EarlyInboxPairing.associatedData(),
            fingerprint,
            ByteBuffer.allocate(Long.SIZE_BYTES).putLong(pairedAtMillis).array(),
        )

        /** A kept message's name in the box: a keyed hash of its id, so the box never holds the id itself. */
        internal fun tagOf(tagKey: ByteArray, id: ByteArray): ByteArray =
            Sha256.digest(DomainLabel.EarlyInboxTag.associatedData(), tagKey, id).copyOf(TAG_SIZE)

        private fun entryAd(ephemeralPublic: ByteArray, boxPublic: ByteArray): ByteArray =
            DomainLabel.EarlyInboxEntry.associatedData(ephemeralPublic + boxPublic)

        /**
         * Box: version (u8, 2), public key (32), tag key (32), count (u8), then per entry: tag (16), length (u16) and
         * the sealed entry.
         */
        private fun encodeBox(boxed: Box): ByteArray {
            val buffer = ByteBuffer.allocate(BOX_HEADER + boxed.entries.sumOf { TAG_SIZE + 2 + it.sealed.size })
            buffer.put(BOX_VERSION.toByte()).put(boxed.publicKey).put(boxed.tagKey).put(boxed.entries.size.toByte())
            boxed.entries.forEach { entry ->
                buffer.put(entry.tag).putShort(entry.sealed.size.toShort()).put(entry.sealed)
            }
            return buffer.array()
        }

        /** Total: null for any record that is not exactly a valid encoding. */
        @Suppress("ReturnCount") // A total parser: each bound is its own refusal.
        private fun decodeBox(bytes: ByteArray): Box? {
            if (bytes.size !in BOX_HEADER..MAX_BOX || bytes[0].toInt() != BOX_VERSION) return null
            val buffer = ByteBuffer.wrap(bytes)
            buffer.position(1)
            val publicKey = ByteArray(X25519.KEY_SIZE).also { buffer.get(it) }
            val tagKey = ByteArray(TAG_KEY_SIZE).also { buffer.get(it) }
            val count = buffer.get().toInt() and BYTE_MASK
            if (count > MAX_MESSAGES) return null
            val entries = ArrayList<Entry>(count)
            repeat(count) {
                if (buffer.remaining() < TAG_SIZE + 2) return null
                val tag = ByteArray(TAG_SIZE).also { buffer.get(it) }
                val length = buffer.getShort().toInt() and SHORT_MASK
                if (length > MAX_SEALED || length > buffer.remaining()) return null
                entries += Entry(tag, ByteArray(length).also { buffer.get(it) })
            }
            return if (buffer.hasRemaining()) null else Box(publicKey, tagKey, entries)
        }

        private fun encodeKeys(privateKey: ByteArray, binding: ByteArray): ByteArray =
            ByteBuffer.allocate(KEYS_SIZE).put(KEYS_VERSION.toByte()).put(privateKey).put(binding).array()

        private fun decodeKeys(bytes: ByteArray): Keys? {
            if (bytes.size != KEYS_SIZE || bytes[0].toInt() != KEYS_VERSION) return null
            val privateKey = SecretBytes.adopt(bytes.copyOfRange(1, 1 + X25519.KEY_SIZE))
            return Keys(privateKey, bytes.copyOfRange(1 + X25519.KEY_SIZE, KEYS_SIZE))
        }

        /** For the record parser's fuzz test: any input yields a count of entries or null, never an exception. */
        internal fun parsedEntries(bytes: ByteArray): Int? = decodeBox(bytes)?.entries?.size

        private const val BYTE_MASK = 0xFF
        private const val SHORT_MASK = 0xFFFF
    }
}
