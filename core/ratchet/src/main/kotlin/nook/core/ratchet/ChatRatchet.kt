package nook.core.ratchet

import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.WireBytes
import nook.core.protocol.chat.ChatEnvelope
import nook.core.protocol.chat.EnvelopeKind
import nook.core.protocol.chat.RatchetBundle
import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyException
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.CiphertextMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.nio.ByteBuffer
import java.time.Instant
import java.util.UUID

/** A decrypted chat ratchet message. [firstContact]: it came as a pre-key message (the sender's session is new). */
class Decrypted(plaintext: ByteArray, val firstContact: Boolean) {
    val plaintext: ByteArray = plaintext.copyOf()

    override fun toString(): String = "Decrypted(redacted)"
}

/**
 * The chat ratchet (ADR-020, ADR-064): the Signal protocol library's session with the one partner. A session starts
 * with PQXDH (X25519 plus ML-KEM-1024, "Kyber") and then runs the Double Ratchet together with Signal's sparse
 * post-quantum ratchet, giving forward secrecy and post-compromise recovery for messages produced offline.
 *
 * - **Trust:** the partner's ratchet identity key is pinned the first time it arrives, and it only ever arrives inside
 *   a Nook session that pairing keys authenticated (ADR-060), so the pin inherits pairing's verification. A different
 *   identity later fails closed (CRYPTO_IDENTITY_CHANGED); a new pairing clears everything ([bind]).
 * - **Pre-keys:** every bundle carries a fresh one-time X25519 pre-key and a fresh one-time ML-KEM-1024 pre-key, signed
 *   by the identity key; a used one-time key is deleted at once, so a replayed first message cannot start a session
 *   twice. The signed X25519 pre-key rotates weekly. Every kind is capped ([MAX_ONE_TIME], [MAX_SIGNED]).
 * - **Post-quantum only:** a session below version 4 (PQXDH) is refused and deleted.
 *
 * Not thread-safe by design beyond its own monitor: call it from the chat engine's single writer, inside the
 * caller's database transaction when a decryption and the message it carried must commit together. Every libsignal
 * failure becomes a typed error; nothing escapes as an exception. Records are written through [records] as libsignal
 * updates them. Cost: one session operation is O(1) apart from libsignal's bounded skipped-key search.
 */
class ChatRatchet(
    private val records: RatchetRecords,
    private val random: SecureRandomSource,
    private val clock: NookClock,
) {
    private val store = Store()

    /**
     * Ties the records to one pairing: when [pairing] (a digest of the partner's pinned pairing identity) differs
     * from the stored one, every record is erased first. O(records) only when the pairing changed.
     */
    @Synchronized
    fun bind(pairing: ByteArray) {
        val bound = records.get(RecordKind.Binding, 0)
        if (bound != null && bound.contentEquals(pairing)) return
        records.clear()
        records.put(RecordKind.Binding, 0, pairing)
    }

    /** Whether a post-quantum session with the partner exists that can send. */
    @Synchronized
    fun hasSession(): Boolean = (guarded { store.usableSession() != null } as? Outcome.Success)?.value == true

    /** A fresh bundle for the partner; [RatchetBundle.needSession] says whether this phone lacks a session. */
    @Synchronized
    fun bundle(): Outcome<RatchetBundle> = guarded {
        val identity = store.ownIdentity()
        val signed = currentSignedPreKey(identity)
        val kyber = newKyberPreKey(identity)
        val oneTime = newPreKey()
        RatchetBundle(
            needSession = store.usableSession() == null,
            registrationId = store.registration(),
            identityKey = WireBytes.of(identity.publicKey.serialize()),
            signedPreKeyId = signed.id,
            signedPreKey = WireBytes.of(signed.keyPair.publicKey.serialize()),
            signedPreKeySignature = WireBytes.of(signed.signature),
            kyberPreKeyId = kyber.id,
            kyberPreKey = WireBytes.of(kyber.keyPair.publicKey.serialize()),
            kyberPreKeySignature = WireBytes.of(kyber.signature),
            oneTimePreKeyId = oneTime.id,
            oneTimePreKey = WireBytes.of(oneTime.keyPair.publicKey.serialize()),
        )
    }

    /**
     * Starts a new session from the partner's [bundle] (PQXDH), replacing any earlier one. Signatures on both
     * pre-keys are checked by the library; a pinned identity that differs fails closed.
     */
    @Synchronized
    fun start(bundle: RatchetBundle): Outcome<Unit> {
        val started = guarded {
            val identity = IdentityKey(bundle.identityKey.toByteArray())
            val pinned = records.get(RecordKind.PartnerIdentity, 0)
            if (pinned != null && !pinned.contentEquals(identity.serialize())) return failure(IDENTITY_CHANGED)
            store.ownIdentity() // Created before the library asks for it.
            val oneTime = bundle.oneTimePreKey?.let { ECPublicKey(it.toByteArray()) }
            val preKeyBundle = PreKeyBundle(
                bundle.registrationId,
                DEVICE,
                bundle.oneTimePreKeyId ?: PreKeyBundle.NULL_PRE_KEY_ID,
                oneTime,
                bundle.signedPreKeyId,
                ECPublicKey(bundle.signedPreKey.toByteArray()),
                bundle.signedPreKeySignature.toByteArray(),
                identity,
                bundle.kyberPreKeyId,
                KEMPublicKey(bundle.kyberPreKey.toByteArray()),
                bundle.kyberPreKeySignature.toByteArray(),
            )
            SessionBuilder(store, PARTNER, SELF).process(preKeyBundle, now())
        }
        return started.flatMapUnit { requirePostQuantum() }
    }

    /** Encrypts one chat plaintext; PreKey form until the partner has answered this session. */
    @Synchronized
    fun encrypt(plaintext: ByteArray): Outcome<ChatEnvelope> {
        val envelope = guarded {
            if (store.usableSession() == null) return failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
            val message = SessionCipher(store, SELF, PARTNER).encrypt(plaintext, now())
            val kind = if (message.type == CiphertextMessage.PREKEY_TYPE) EnvelopeKind.PreKey else EnvelopeKind.Signal
            ChatEnvelope(kind, message.serialize())
        }
        if (envelope is Outcome.Success && envelope.value.encode().size > ChatEnvelope.MAX_SIZE) {
            return failure(ErrorCode.PROTOCOL_OVERSIZE)
        }
        return envelope
    }

    /**
     * Decrypts one envelope. Duplicates are CRYPTO_RATCHET_DUPLICATE (the caller drops them: a re-send is a new
     * envelope);
     * a message for a session this phone does not have is CRYPTO_RATCHET_NO_SESSION (the caller asks for a new one);
     * anything that fails authentication is CRYPTO_AUTHENTICATION_FAILED.
     */
    @Synchronized
    fun decrypt(envelope: ChatEnvelope): Outcome<Decrypted> {
        val decrypted = guarded {
            val cipher = SessionCipher(store, SELF, PARTNER)
            when (envelope.kind) {
                EnvelopeKind.PreKey -> Decrypted(cipher.decrypt(PreKeySignalMessage(envelope.ciphertext)), true)
                EnvelopeKind.Signal -> Decrypted(cipher.decrypt(SignalMessage(envelope.ciphertext)), false)
            }
        }
        if (decrypted is Outcome.Failure) return decrypted
        return requirePostQuantum().flatMapValue { decrypted }
    }

    /** Erases every record (unpairing, wiping). */
    @Synchronized
    fun clear() = records.clear()

    private fun requirePostQuantum(): Outcome<Unit> {
        val version = guarded { store.loadSession(PARTNER).sessionVersion }
        if (version is Outcome.Success && version.value >= POST_QUANTUM_VERSION) return Outcome.Success(Unit)
        records.delete(RecordKind.Session, 0)
        return failure(ErrorCode.CRYPTO_HANDSHAKE_FAILED)
    }

    private fun now(): Instant = Instant.ofEpochMilli(clock.nowEpochMillis())

    private fun counter(index: Int): Long =
        records.get(RecordKind.Counter, index)?.takeIf { it.size == Long.SIZE_BYTES }?.let { ByteBuffer.wrap(it).long }
            ?: 0L

    private fun setCounter(index: Int, value: Long) =
        records.put(RecordKind.Counter, index, ByteBuffer.allocate(Long.SIZE_BYTES).putLong(value).array())

    /** The next identifier in 1..MAX_PRE_KEY_ID (libsignal pre-key ids are 24-bit). */
    private fun nextId(index: Int): Int {
        val next = counter(index) % RatchetBundle.MAX_PRE_KEY_ID + 1
        setCounter(index, next)
        return next.toInt()
    }

    private fun currentSignedPreKey(identity: IdentityKeyPair): SignedPreKeyRecord {
        val now = clock.nowEpochMillis()
        val latest = records.ids(RecordKind.SignedPreKey).maxOrNull()
            ?.let { records.get(RecordKind.SignedPreKey, it) }
            ?.let(::SignedPreKeyRecord)
        if (latest != null && now - latest.timestamp in 0 until SIGNED_ROTATION_MILLIS) return latest
        val pair = ECKeyPair.generate()
        val record = SignedPreKeyRecord(
            nextId(SIGNED_COUNTER),
            now,
            pair,
            identity.privateKey.calculateSignature(pair.publicKey.serialize()),
        )
        records.put(RecordKind.SignedPreKey, record.id, record.serialize())
        prune(RecordKind.SignedPreKey, MAX_SIGNED)
        return record
    }

    private fun newKyberPreKey(identity: IdentityKeyPair): KyberPreKeyRecord {
        val pair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val record = KyberPreKeyRecord(
            nextId(KYBER_COUNTER),
            clock.nowEpochMillis(),
            pair,
            identity.privateKey.calculateSignature(pair.publicKey.serialize()),
        )
        records.put(RecordKind.KyberPreKey, record.id, record.serialize())
        prune(RecordKind.KyberPreKey, MAX_ONE_TIME)
        return record
    }

    private fun newPreKey(): PreKeyRecord {
        val record = PreKeyRecord(nextId(PRE_KEY_COUNTER), ECKeyPair.generate())
        records.put(RecordKind.PreKey, record.id, record.serialize())
        prune(RecordKind.PreKey, MAX_ONE_TIME)
        return record
    }

    /** Keeps the [keep] newest records of [kind] (identifiers only grow; a wrap after 16 million is accepted). */
    private fun prune(kind: RecordKind, keep: Int) {
        val ids = records.ids(kind)
        if (ids.size > keep) ids.take(ids.size - keep).forEach { records.delete(kind, it) }
    }

    /** libsignal's store over [records], for the one partner only: any other address is unknown. */
    // The library's store interface defines these functions; splitting it would only scatter one adapter.
    @Suppress("TooManyFunctions")
    private inner class Store : SignalProtocolStore {
        fun ownIdentity(): IdentityKeyPair = records.get(RecordKind.LocalIdentity, 0)?.let(::IdentityKeyPair)
            ?: IdentityKeyPair.generate().also { records.put(RecordKind.LocalIdentity, 0, it.serialize()) }

        fun registration(): Int = records.get(RecordKind.Registration, 0)?.takeIf { it.size == Int.SIZE_BYTES }
            ?.let { ByteBuffer.wrap(it).int }
            ?: (random.nextLong(RatchetBundle.MAX_REGISTRATION_ID.toLong()).toInt() + 1).also {
                records.put(RecordKind.Registration, 0, ByteBuffer.allocate(Int.SIZE_BYTES).putInt(it).array())
            }

        fun usableSession(): SessionRecord? = records.get(RecordKind.Session, 0)?.let(::SessionRecord)
            ?.takeIf { it.hasSenderChain(now()) && it.sessionVersion >= POST_QUANTUM_VERSION }

        override fun getIdentityKeyPair(): IdentityKeyPair = ownIdentity()

        override fun getLocalRegistrationId(): Int = registration()

        override fun saveIdentity(
            address: SignalProtocolAddress,
            identityKey: IdentityKey,
        ): IdentityKeyStore.IdentityChange {
            check(address == PARTNER) { "Invariant: one partner" }
            val pinned = records.get(RecordKind.PartnerIdentity, 0)
            // Never replaced: isTrustedIdentity refused any other key before the library got here (fail closed).
            check(pinned == null || pinned.contentEquals(identityKey.serialize())) { "Invariant: pinned identity" }
            if (pinned == null) records.put(RecordKind.PartnerIdentity, 0, identityKey.serialize())
            return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        }

        override fun isTrustedIdentity(
            address: SignalProtocolAddress,
            identityKey: IdentityKey,
            direction: IdentityKeyStore.Direction,
        ): Boolean {
            if (address != PARTNER) return false
            val pinned = records.get(RecordKind.PartnerIdentity, 0)
            return pinned == null || pinned.contentEquals(identityKey.serialize())
        }

        override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
            if (address == PARTNER) records.get(RecordKind.PartnerIdentity, 0)?.let(::IdentityKey) else null

        override fun loadPreKey(preKeyId: Int): PreKeyRecord =
            records.get(RecordKind.PreKey, preKeyId)?.let(::PreKeyRecord) ?: throw InvalidKeyIdException(NO_KEY)

        override fun storePreKey(preKeyId: Int, record: PreKeyRecord) =
            records.put(RecordKind.PreKey, preKeyId, record.serialize())

        override fun containsPreKey(preKeyId: Int): Boolean = records.get(RecordKind.PreKey, preKeyId) != null

        override fun removePreKey(preKeyId: Int) = records.delete(RecordKind.PreKey, preKeyId)

        override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord =
            records.get(RecordKind.SignedPreKey, signedPreKeyId)?.let(::SignedPreKeyRecord)
                ?: throw InvalidKeyIdException(NO_KEY)

        override fun loadSignedPreKeys(): List<SignedPreKeyRecord> = records.ids(RecordKind.SignedPreKey)
            .mapNotNull { records.get(RecordKind.SignedPreKey, it)?.let(::SignedPreKeyRecord) }

        override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) =
            records.put(RecordKind.SignedPreKey, signedPreKeyId, record.serialize())

        override fun containsSignedPreKey(signedPreKeyId: Int): Boolean =
            records.get(RecordKind.SignedPreKey, signedPreKeyId) != null

        override fun removeSignedPreKey(signedPreKeyId: Int) = records.delete(RecordKind.SignedPreKey, signedPreKeyId)

        override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord =
            records.get(RecordKind.KyberPreKey, kyberPreKeyId)?.let(::KyberPreKeyRecord)
                ?: throw InvalidKeyIdException(NO_KEY)

        override fun loadKyberPreKeys(): List<KyberPreKeyRecord> = records.ids(RecordKind.KyberPreKey)
            .mapNotNull { records.get(RecordKind.KyberPreKey, it)?.let(::KyberPreKeyRecord) }

        override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) =
            records.put(RecordKind.KyberPreKey, kyberPreKeyId, record.serialize())

        override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean =
            records.get(RecordKind.KyberPreKey, kyberPreKeyId) != null

        /** One-time keys: used means gone, so the same first message can never start a session again. */
        override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedPreKeyId: Int, baseKey: ECPublicKey) =
            records.delete(RecordKind.KyberPreKey, kyberPreKeyId)

        override fun loadSession(address: SignalProtocolAddress): SessionRecord =
            (if (address == PARTNER) records.get(RecordKind.Session, 0)?.let(::SessionRecord) else null)
                ?: SessionRecord()

        override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
            addresses.map { address ->
                (if (address == PARTNER) records.get(RecordKind.Session, 0)?.let(::SessionRecord) else null)
                    ?: throw NoSessionException(NO_KEY)
            }

        override fun getSubDeviceSessions(name: String): List<Int> = emptyList()

        override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
            check(address == PARTNER) { "Invariant: one partner" }
            records.put(RecordKind.Session, 0, record.serialize())
        }

        override fun containsSession(address: SignalProtocolAddress): Boolean =
            address == PARTNER && usableSession() != null

        override fun deleteSession(address: SignalProtocolAddress) {
            if (address == PARTNER) records.delete(RecordKind.Session, 0)
        }

        override fun deleteAllSessions(name: String) {
            if (name == PARTNER.name) records.delete(RecordKind.Session, 0)
        }

        /** Groups are not part of Nook: there is exactly one partner. */
        override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) =
            throw UnsupportedOperationException(NO_GROUPS)

        override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord? = null
    }

    companion object {
        private const val DEVICE = 1
        private val SELF = SignalProtocolAddress("self", DEVICE)
        private val PARTNER = SignalProtocolAddress("partner", DEVICE)
        private const val NO_KEY = "missing"
        private const val NO_GROUPS = "groups"
        private val IDENTITY_CHANGED = ErrorCode.CRYPTO_IDENTITY_CHANGED

        /** Session version 4: PQXDH (X25519 with ML-KEM-1024). */
        const val POST_QUANTUM_VERSION = 4

        /** One-time pre-keys of each kind kept for bundles not yet used (a bundle is sent on every connection). */
        const val MAX_ONE_TIME = 8

        /** Signed pre-keys kept: the current one and the one before it, for a bundle still in flight. */
        const val MAX_SIGNED = 2
        const val SIGNED_ROTATION_MILLIS = 7L * 24 * 3600 * 1000
        private const val PRE_KEY_COUNTER = 0
        private const val SIGNED_COUNTER = 1
        private const val KYBER_COUNTER = 2

        /**
         * Every libsignal failure as a typed error (CLAUDE.md rule 6). Messages from the library are never kept:
         * they can name addresses. A missing native library is PLATFORM_UNSUPPORTED.
         */
        // Deliberately broad: the library reports failures as many exception types, including unchecked ones.
        @Suppress("TooGenericExceptionCaught")
        internal inline fun <T> guarded(block: () -> T): Outcome<T> = try {
            Outcome.Success(block())
        } catch (_: DuplicateMessageException) {
            failure(ErrorCode.CRYPTO_RATCHET_DUPLICATE)
        } catch (_: NoSessionException) {
            failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
        } catch (_: InvalidKeyIdException) {
            failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
        } catch (_: UntrustedIdentityException) {
            failure(ErrorCode.CRYPTO_IDENTITY_CHANGED)
        } catch (_: InvalidKeyException) {
            failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        } catch (_: Exception) {
            failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        } catch (_: LinkageError) {
            failure(ErrorCode.PLATFORM_UNSUPPORTED)
        }

        private inline fun Outcome<Unit>.flatMapUnit(next: () -> Outcome<Unit>): Outcome<Unit> =
            if (this is Outcome.Failure) this else next()

        private inline fun <T> Outcome<Unit>.flatMapValue(next: () -> Outcome<T>): Outcome<T> =
            if (this is Outcome.Failure) this else next()
    }
}
