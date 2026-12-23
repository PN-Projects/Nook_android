package nook.core.ratchet

/** What a stored ratchet record is. Identifiers are part of the stored key, so values must never change. */
enum class RecordKind(val id: Int) {
    /** This phone's ratchet identity key pair (id 0). Secret. */
    LocalIdentity(1),

    /** This phone's registration identifier (id 0), 4 bytes. */
    Registration(2),

    /** The partner's ratchet identity key, pinned at first contact inside an authenticated session (id 0). */
    PartnerIdentity(3),

    /** The session with the partner (id 0): the ratchet's whole state. Secret. */
    Session(4),

    /** One-time X25519 pre-keys by pre-key id. Secret. */
    PreKey(5),

    /** Signed X25519 pre-keys by id. Secret. */
    SignedPreKey(6),

    /** One-time ML-KEM-1024 pre-keys by id. Secret. */
    KyberPreKey(7),

    /** Next identifiers and rotation times (id = counter index), 8 bytes each. */
    Counter(8),

    /** Which pairing these records belong to (id 0): a hash of the partner's pinned pairing identity. */
    Binding(9),
}

/**
 * Where the ratchet keeps its records (core:storage's encrypted database in the app). Blocking and **not**
 * thread-safe: [ChatRatchet] calls it from one thread at a time, inside the caller's transaction when the caller
 * needs a decryption and the message it carried to commit together. Every kind is bounded by [ChatRatchet]
 * (identity, session and counters are single rows; pre-keys are capped), so [ids] is small.
 */
interface RatchetRecords {
    fun get(kind: RecordKind, id: Int): ByteArray?

    fun put(kind: RecordKind, id: Int, record: ByteArray)

    fun delete(kind: RecordKind, id: Int)

    /** Identifiers of [kind], ascending. */
    fun ids(kind: RecordKind): List<Int>

    /** Removes every record (a new pairing, or wiping the phone). */
    fun clear()
}

/** Records in memory, for tests and for previews. Not for production: nothing survives the process. */
class MemoryRatchetRecords : RatchetRecords {
    private val records = sortedMapOf<Pair<Int, Int>, ByteArray>(compareBy({ it.first }, { it.second }))

    @Synchronized
    override fun get(kind: RecordKind, id: Int): ByteArray? = records[kind.id to id]?.copyOf()

    @Synchronized
    override fun put(kind: RecordKind, id: Int, record: ByteArray) {
        records[kind.id to id] = record.copyOf()
    }

    @Synchronized
    override fun delete(kind: RecordKind, id: Int) {
        records.remove(kind.id to id)
    }

    @Synchronized
    override fun ids(kind: RecordKind): List<Int> = records.keys.filter { it.first == kind.id }.map { it.second }

    @Synchronized
    override fun clear() = records.clear()

    /** A deep copy, standing in for "the process died and the database was reopened". */
    @Synchronized
    fun snapshot(): MemoryRatchetRecords = MemoryRatchetRecords().also { copy ->
        records.forEach { (key, value) -> copy.records[key] = value.copyOf() }
    }

    @get:Synchronized
    val size: Int get() = records.size
}
