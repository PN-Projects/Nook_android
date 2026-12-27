package nook.core.storage

import android.content.Context
import android.database.SQLException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.KeyWrapper
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.storage.db.BuddyKeys
import nook.core.storage.db.DatabaseOpener
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SqlCipherKey
import nook.core.storage.keys.StorageKey
import nook.core.storage.keys.WrappedKeyFile
import nook.core.storage.vault.AttachmentVault
import nook.core.storage.vault.HandleRegistry
import nook.core.storage.vault.PartialTransfers
import nook.core.storage.vault.Revocable
import nook.core.storage.vault.RevocableChannel
import nook.core.storage.vault.RevocableInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.SeekableByteChannel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Where storage lives. Everything is under app-private, non-backed-up directories (FR-SEC-4, leak path 8). */
class StorageLayout(
    val keyDirectory: File,
    val vaultDirectory: File,
    val temporaryDirectory: File,
    val databaseName: String = NookDatabase.FILE_NAME,
) {
    val databaseKeyFile: File get() = File(keyDirectory, "database.key")
    val vaultKeyFile: File get() = File(keyDirectory, "vault.key")

    /** Partial incoming transfers, inside the vault directory (its sweep skips directories). */
    val partialDirectory: File get() = File(vaultDirectory, "partial")

    companion object {
        fun of(context: Context): StorageLayout {
            val root = context.noBackupFilesDir
            return StorageLayout(File(root, "keys"), File(root, "vault"), File(root, "tmp"))
        }
    }
}

/**
 * The wrapping keys (ADR-036, ADR-045 item 5). The database key needs no user presence, so the M5B Companion Link can
 * persist incoming items while the UI is locked; the vault key requires an unlocked device, so private media keys
 * cannot be unwrapped while the phone itself is locked. The identity key wraps the identity private keys, the
 * relationship secret and pending pairing state; like the database key it needs no user presence, because signaling
 * keeps working while the UI is locked (M5B).
 */
class StorageWrappers(val database: KeyWrapper, val vault: KeyWrapper, val identity: KeyWrapper) {
    companion object {
        fun keystore(): StorageWrappers = StorageWrappers(
            database = AndroidKeystoreKeyWrapper("database", WrappingPolicy()),
            vault = AndroidKeystoreKeyWrapper("vault", WrappingPolicy(unlockedDeviceRequired = true)),
            identity = AndroidKeystoreKeyWrapper("identity", WrappingPolicy()),
        )
    }
}

/**
 * The vault bound to its key for the lifetime of one unlocked session; never outlives the session. Every stream and
 * channel it hands out is registered and revoked at lock (SECURITY_AND_THREAT_MODEL.md section 4.5).
 */
class UnlockedVault internal constructor(private val vault: AttachmentVault, private val key: SecretBytes) {
    private val handles = HandleRegistry(MAX_OPEN_HANDLES)

    fun write(attachmentId: String, source: InputStream, maxBytes: Long): Outcome<AttachmentVault.StoredFile> =
        vault.write(key, attachmentId, source, maxBytes)

    /** [AttachmentVault.writeWith]: the producer writes the plaintext straight into the encrypting stream. */
    fun writeWith(
        attachmentId: String,
        maxBytes: Long,
        producer: (OutputStream) -> Outcome<Unit>,
    ): Outcome<AttachmentVault.StoredFile> = vault.writeWith(key, attachmentId, maxBytes, producer)

    fun openStream(attachmentId: String, fileName: String, wrappedFileKey: ByteArray): Outcome<InputStream> =
        when (val opened = vault.openStream(key, attachmentId, fileName, wrappedFileKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> register(RevocableInputStream(opened.value, handles), opened.value)
        }

    fun openSeekable(attachmentId: String, fileName: String, wrappedFileKey: ByteArray): Outcome<SeekableByteChannel> =
        when (val opened = vault.openSeekable(key, attachmentId, fileName, wrappedFileKey)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> register(RevocableChannel(opened.value, handles), opened.value)
        }

    fun shred(fileName: String): Outcome<Unit> = vault.shred(fileName)

    /** [AttachmentVault.sealTransferKey] under this session's vault key. */
    fun sealTransferKey(attachmentId: String, transferKey: ByteArray): Outcome<ByteArray> =
        vault.sealTransferKey(key, attachmentId, transferKey)

    /** [AttachmentVault.openTransferKey] under this session's vault key. */
    fun openTransferKey(attachmentId: String, sealed: ByteArray): Outcome<SecretBytes> =
        vault.openTransferKey(key, attachmentId, sealed)

    /** [AttachmentVault.sealRestoreSecret] under this session's vault key. */
    fun sealRestoreSecret(partner: String, secret: ByteArray): Outcome<ByteArray> =
        vault.sealRestoreSecret(key, partner, secret)

    /** [AttachmentVault.openRestoreSecret] under this session's vault key. */
    fun openRestoreSecret(partner: String, sealed: ByteArray): Outcome<SecretBytes> =
        vault.openRestoreSecret(key, partner, sealed)

    /** [AttachmentVault.sealBuddyKey] under this session's vault key (ADR-104). */
    fun sealBuddyKey(header: ByteArray, key: ByteArray): Outcome<ByteArray> = vault.sealBuddyKey(this.key, header, key)

    /** [AttachmentVault.openBuddyKey] under this session's vault key (ADR-104). */
    fun openBuddyKey(header: ByteArray, sealed: ByteArray): Outcome<SecretBytes> =
        vault.openBuddyKey(this.key, header, sealed)

    /** Open handles right now (diagnostics and tests). */
    val openHandles: Int get() = handles.size

    internal fun sweep(referenced: Set<String>): AttachmentVault.SweepReport = vault.sweep(referenced)

    internal fun revokeAll() = handles.revokeAll()

    private fun <T> register(handle: T, underlying: java.io.Closeable): Outcome<T> where T : Revocable {
        val registration = handles.register(handle)
        if (registration == HandleRegistry.Registration.Registered) return Outcome.Success(handle)
        underlying.close()
        // An open racing with lock is a locked vault, not a resource problem.
        return failure(
            if (registration == HandleRegistry.Registration.Revoked) {
                ErrorCode.STORAGE_LOCKED
            } else {
                ErrorCode.PLATFORM_RESOURCE_EXHAUSTED
            },
        )
    }

    private companion object {
        /** A player, a viewer and a few thumbnails need far fewer; the bound keeps leaks visible. */
        const val MAX_OPEN_HANDLES = 32
    }
}

class UnlockedStorage internal constructor(
    val database: NookDatabase,
    val vault: UnlockedVault,
    private val dispatchers: DispatcherProvider,
    /** Incoming attachments while they arrive, chunks still sealed (ADR-068). */
    val partials: PartialTransfers,
) {
    /**
     * Deletes an attachment by crypto-shredding (INTIMATE_MEDIA_PROTECTION.md leak path 16, checklist item 14): the
     * row holding the wrapped file key and thumbnail is deleted, the write-ahead log is checkpointed and truncated so
     * no old page image with that row stays in the -wal file, then the vault file is shredded. Success means all
     * three happened. A busy checkpoint (an open reader) is retried a bounded number of times, then reported as
     * STORAGE_IO (retryable); the row is gone either way. The checkpoint runs even when the file shred fails, so the
     * wrapped key never lingers in the WAL; the first failure is the one reported (a leftover file is shredded by the
     * startup sweeper).
     */
    suspend fun shredAttachment(attachmentId: String): Outcome<Unit> {
        val row = database.attachmentDao().byId(attachmentId) ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        database.attachmentDao().delete(attachmentId)
        val shredded = withContext(dispatchers.io) {
            val file = row.vaultFileName?.let { vault.shred(it) } ?: Outcome.Unit
            val partial = row.partialFileName?.let { partials.shred(it) } ?: Outcome.Unit
            if (file is Outcome.Failure) file else partial
        }
        val checkpointed = checkpointTruncate()
        return if (shredded is Outcome.Failure) shredded else checkpointed
    }

    /** `PRAGMA wal_checkpoint(TRUNCATE)` with bounded retries. O(dirty pages). */
    suspend fun checkpointTruncate(): Outcome<Unit> = withContext(dispatchers.io) {
        repeat(CHECKPOINT_ATTEMPTS) { attempt ->
            val busy = database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").use { cursor ->
                cursor.moveToFirst() && cursor.getInt(0) != 0
            }
            if (!busy) return@withContext Outcome.Unit
            if (attempt < CHECKPOINT_ATTEMPTS - 1) delay(CHECKPOINT_BACKOFF_MS * (attempt + 1))
        }
        failure(ErrorCode.STORAGE_IO)
    }

    private companion object {
        const val CHECKPOINT_ATTEMPTS = 4
        const val CHECKPOINT_BACKOFF_MS = 50L
    }
}

/**
 * Owns the open database and the vault key between unlock and lock (SECURITY_AND_THREAT_MODEL.md section 4.5).
 *
 * - Work runs inside [withStorage], which holds a lease; [lock] refuses new leases, waits up to [lockGrace] for
 *   in-flight work, revokes open vault handles, closes the database and only then zeroes the SQLCipher key
 *   (SQLCipher keeps a reference to it for pooled connections) and the vault key.
 * - Work still running after the grace period loses its database and ends as STORAGE_LOCKED: locking promptly is
 *   a security property and wins over finishing slow work. A connection Room tries to reopen afterwards is refused
 *   by the session's connection guard.
 * - unlock, lock and wipe are serialized and non-cancellable: a cancelled caller can never leave keys in memory or
 *   an open database behind. Unlock and lock are idempotent.
 * - After [wipe] nothing can reopen or recreate storage in this process (STORAGE_WIPED).
 */
class StorageSession(
    private val context: Context,
    private val random: SecureRandomSource,
    private val dispatchers: DispatcherProvider,
    private val layout: StorageLayout = StorageLayout.of(context),
    private val wrappers: StorageWrappers = StorageWrappers.keystore(),
    private val lockGrace: Duration = DEFAULT_LOCK_GRACE,
) {
    private class Open(val storage: UnlockedStorage, val databaseKey: SqlCipherKey, val vaultKey: SecretBytes)

    private val transitions = Mutex()
    private val leases = MutableStateFlow(0)
    private val stateFlow = MutableStateFlow(false)

    @Volatile
    private var open: Open? = null

    @Volatile
    private var accepting = false

    @Volatile
    private var wiped = false

    /** Wraps identity keys, the relationship secret and pairing state (ADR-045 item 5). */
    val identityWrapper: KeyWrapper get() = wrappers.identity

    /** True while unlocked. Observed by the lock screen and by features that must hide content when locked. */
    val isUnlocked: StateFlow<Boolean> = stateFlow.asStateFlow()

    private val shownFlow = MutableStateFlow(false)
    private val heldFlow = MutableStateFlow(false)
    private val inUse: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * True from the moment storage opened until its database is closed and its keys dropped (ADR-084). [isUnlocked]
     * goes false first, at the start of a lock; this goes false only after open work drained and the close ran, so a
     * wake lock held until then never lets a sleeping phone keep keys (security review round 3, L1).
     */
    val keysHeld: StateFlow<Boolean> = heldFlow.asStateFlow()

    @Volatile
    private var veiled = false

    /**
     * True while content may be shown: storage is open and the screen is not locked over a delivery hold (ADR-084).
     * Every flow that hands decrypted content to the UI or a memory cache follows this, not [isUnlocked], so nothing
     * decrypted stays in the heap behind the lock screen (INTIMATE_MEDIA_PROTECTION.md row 7). Engines that only move
     * sealed bytes or store what arrives may keep working on [isUnlocked].
     */
    val contentShown: StateFlow<Boolean> = shownFlow.asStateFlow()

    private val shownUntilFlow = MutableStateFlow<Long?>(null)
    private val wipedFlow = MutableStateFlow(false)

    /**
     * The boot-elapsed time (SystemClock.elapsedRealtime) after which [contentShown] must be read as false even if
     * the lock has not run yet; null while Nook is in front (ADR-114). The app lock sets it when Nook leaves with a
     * lock delay (the departure plus the delay, or what is left of a picker trip) and clears it on return. A coroutine
     * delay counts neither deep sleep nor a frozen process, so a surface drawn outside Nook (the home screen widget)
     * checks this bound itself on the boot clock and arms its own alarm for it. Feature-neutral: a time, no content.
     */
    val contentShownUntil: StateFlow<Long?> = shownUntilFlow.asStateFlow()

    /** Sets or clears [contentShownUntil]; called by the app lock only. O(1). */
    fun showUntil(bootElapsedMillis: Long?) {
        shownUntilFlow.value = bootElapsedMillis
    }

    /**
     * True once "Wipe this phone" started in this process (never false again): a surface drawn outside Nook redraws
     * its neutral form and stops reading anything it kept, so no trace of Nook stays on the home screen (ADR-114).
     */
    val isWiped: StateFlow<Boolean> = wipedFlow.asStateFlow()

    /** ADR-084: the screen locked while storage stays open for a delivery hold; [contentShown] goes false. */
    @Synchronized
    fun veil(on: Boolean) {
        veiled = on
        shownFlow.value = stateFlow.value && !on
    }

    @Synchronized
    private fun publish(unlocked: Boolean) {
        if (!unlocked) veiled = false
        stateFlow.value = unlocked
        shownFlow.value = unlocked && !veiled
    }

    /**
     * A new, empty file with a random name in the private no-backup temporary directory, for a video or voice
     * recording that is stripped into the vault straight after and then shredded (FR-MEDIA-1). Every start shreds
     * whatever is left there (FR-MEDIA-18). Refused while locked: nothing is recorded that could not be sealed.
     * [suffix] is a short lower-case extension such as "mp4".
     */
    fun newTemporaryFile(suffix: String): Outcome<File> {
        // Behind the lock screen of a delivery hold no new plaintext file starts (protocol review round 3, M4).
        if (open == null || veiled) return failure(ErrorCode.STORAGE_LOCKED)
        if (!TEMP_SUFFIX.matches(suffix)) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return try {
            layout.temporaryDirectory.mkdirs()
            val name = random.nextBytes(TEMP_NAME_BYTES).joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }
            val file = File(layout.temporaryDirectory, "$name.$suffix")
            if (file.createNewFile()) Outcome.Success(file) else failure(ErrorCode.STORAGE_IO)
        } catch (io: IOException) {
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    /** Overwrites and removes a temporary file; anything outside the temporary directory is refused. */
    fun shredTemporaryFile(file: File): Boolean {
        val inside = file.canonicalFile.parentFile == layout.temporaryDirectory.canonicalFile
        return inside && Shredder(random).shredQuietly(file)
    }

    /**
     * Non-cancellable: if the caller is cancelled while keys are being unwrapped, the session still ends up
     * consistently open (and the next lock closes it) instead of dropping an open database with live keys.
     */
    suspend fun unlock(): Outcome<Unit> = withContext(NonCancellable) {
        transitions.withLock {
            when {
                wiped -> failure(ErrorCode.STORAGE_WIPED)
                open != null -> Outcome.Unit
                else -> withContext(dispatchers.io) { openStorage() }.map { opened ->
                    open = opened
                    heldFlow.value = true
                    accepting = true
                    publish(true)
                }
            }
        }
    }

    /**
     * Non-cancellable: a lock interrupted half-way could leave keys in memory. Plaintext of an import or recording
     * cut short by the lock goes right after, outside this session's transition lock (security review M7, re-review
     * L5). The screen is already locked by then. The app lock waits for the whole call, so an unlock that follows at
     * once waits for the shred too; it can never overlap a new import.
     */
    suspend fun lock() = withContext(NonCancellable) {
        if (transitions.withLock { lockLocked() }) shredTemporary()
    }

    /**
     * The lock screen covers a delivery hold (ADR-084): plaintext temporary files (a recording cut short by leaving)
     * are shredded now, as a lock would, instead of when the hold ends (protocol review round 3, M4). Nothing that a
     * hold keeps working on uses them: transfers write sealed bytes only.
     */
    suspend fun shredWhileVeiled() {
        if (!veiled) return
        // A recording being imported into the vault is skipped: its import shreds it as it ends (round 4, M2).
        withContext(dispatchers.io) {
            val shredder = Shredder(random)
            layout.temporaryDirectory.listFiles()?.forEach { child ->
                when {
                    child.isDirectory -> shredder.shredTree(child)
                    child.name !in inUse -> shredder.shredQuietly(child)
                }
            }
        }
    }

    /** A temporary file read by an import now: [shredWhileVeiled] leaves it to the import. O(1). */
    fun useTemporary(file: File, using: Boolean) {
        if (using) inUse += file.name else inUse -= file.name
    }

    private suspend fun shredTemporary() {
        withContext(dispatchers.io) { Shredder(random).shredTree(layout.temporaryDirectory, keepRoot = true) }
    }

    /**
     * Locks, marks the session wiped for the rest of the process, then runs [block] while still holding the
     * transition lock, so no unlock can recreate keys or a database in the middle of a wipe.
     */
    internal suspend fun <T> wipe(block: suspend () -> T): T = withContext(NonCancellable) {
        transitions.withLock {
            wiped = true
            wipedFlow.value = true
            shownUntilFlow.value = null
            if (lockLocked()) shredTemporary()
            block()
        }
    }

    /** Runs [block] with the unlocked storage, or fails with STORAGE_LOCKED. Never runs after lock completes. */
    suspend fun <T> withStorage(block: suspend (UnlockedStorage) -> T): Outcome<T> {
        val current = acquire() ?: return failure(if (wiped) ErrorCode.STORAGE_WIPED else ErrorCode.STORAGE_LOCKED)
        return try {
            Outcome.Success(block(current.storage))
        } catch (closed: IllegalStateException) {
            // Room, SQLCipher and the connection guard raise IllegalStateException when the database was closed under
            // the caller by a lock that outlived its grace period; any other IllegalStateException is a bug.
            if (open === current) throw closed
            failure(ErrorCode.STORAGE_LOCKED, cause = closed)
        } catch (closed: SQLException) {
            if (open === current) throw closed
            failure(ErrorCode.STORAGE_LOCKED, cause = closed)
        } finally {
            leases.update { it - 1 }
        }
    }

    /**
     * Startup sweeper (FR-MEDIA-18, INTIMATE_MEDIA_PROTECTION.md leak path 8 and test 10): shreds every temporary
     * file, shreds vault files no row refers to, and marks rows whose file is missing as Failed. Run once after the
     * first unlock of a process, before any transfer starts. O(attachments + files); the referenced-name set is the
     * only allocation proportional to the library (32 characters per attachment).
     */
    suspend fun sweepOnStart(): Outcome<AttachmentVault.SweepReport> = withStorage { storage ->
        // Sticker files belong to the sticker library, not to a message (ADR-070): both lists name live files.
        val referenced = storage.database.attachmentDao().allVaultFileNames().toHashSet()
        referenced += storage.database.stickerDao().allVaultFileNames()
        val partial = storage.database.attachmentDao().allPartialFileNames().toHashSet()
        // Buddy backup (ADR-104): the blobs it keeps and the partial files of blobs on their way.
        val settings = storage.database.settingDao()
        BuddyKeys.VAULT_FILES.forEach { key -> settings.get(key)?.let(referenced::add) }
        BuddyKeys.PARTIAL_FILES.forEach { key -> settings.get(key)?.let(partial::add) }
        val report = withContext(dispatchers.io) {
            Shredder(random).shredTree(layout.temporaryDirectory, keepRoot = true)
            // Unfinished transfers keep their partial file (it resumes); one no row names is shredded (ADR-068).
            storage.partials.sweep(partial)
            storage.vault.sweep(referenced)
        }
        // Bounded IN lists: SQLite caps bound variables (999 on older engines).
        report.missing.chunked(SQL_VARIABLE_CHUNK).forEach {
            storage.database.attachmentDao().markFailed(it)
            // A sticker whose file is gone no longer counts as held, so hash first never answers Done for bytes this
            // phone cannot show (security review M6A L7); a later offer fetches it again.
            storage.database.stickerDao().forgetFiles(it)
        }
        report
    }

    /**
     * After every unlock (security review H2 and M7): view-once items consumed but not yet shredded are
     * crypto-shredded, and temporary plaintext an interrupted import or recording left behind is shredded. Nothing is
     * on screen yet, so nothing in use is removed. O(attachments + temporary files); at most [SWEEP_PAGES] pages of
     * shreds.
     */
    suspend fun sweepAfterUnlock(): Outcome<Int> = withStorage { storage ->
        shredTemporary()
        var shredded = 0
        var pages = 0
        var ids = storage.database.attachmentDao().consumedViewOnce(SWEEP_PAGE)
        while (ids.isNotEmpty() && pages++ < SWEEP_PAGES) {
            ids.forEach { if (storage.shredAttachment(it) is Outcome.Success) shredded++ }
            ids = storage.database.attachmentDao().consumedViewOnce(SWEEP_PAGE)
        }
        shredded
    }

    /** Caller holds [transitions] in a non-cancellable context. True when storage was open and is now closed. */
    private suspend fun lockLocked(): Boolean {
        val current = open ?: return false
        accepting = false
        publish(false)
        try {
            withTimeoutOrNull(lockGrace) { leases.first { it == 0 } }
        } finally {
            open = null
            try {
                withContext(dispatchers.io) { closeQuietly(current) }
            } finally {
                heldFlow.value = false
            }
        }
        return true
    }

    private fun acquire(): Open? {
        // Increment first, then check: a concurrent lock either sees the lease or this call sees accepting = false.
        leases.update { it + 1 }
        val current = open
        if (!accepting || current == null) {
            leases.update { it - 1 }
            return null
        }
        return current
    }

    private fun openStorage(): Outcome<Open> {
        layout.keyDirectory.mkdirs()
        // Keys are created only when nothing can be encrypted under them yet; a missing blob next to existing data
        // is STORAGE_CORRUPT, never a reason to make a new key (which would orphan the data).
        val databaseExists = context.getDatabasePath(layout.databaseName).exists()
        val vaultEmpty = layout.vaultDirectory.listFiles().isNullOrEmpty()
        // The reverse case: a missing database next to an existing key or vault files would open an empty database,
        // and the startup sweeper would then shred every vault file as unreferenced. Fail closed instead.
        if (!databaseExists && (layout.databaseKeyFile.exists() || !vaultEmpty)) {
            return failure(ErrorCode.STORAGE_CORRUPT)
        }
        val databaseSecret = when (
            val key = databaseKeyStore().getOrCreate(allowCreate = !databaseExists)
        ) {
            is Outcome.Failure -> return key
            is Outcome.Success -> key.value
        }
        // The hex form is all SQLCipher needs; the raw secret is zeroed immediately.
        val databaseKey = databaseSecret.use { SqlCipherKey.from(it) }
        val vaultKey = when (
            val key = vaultKeyStore().getOrCreate(allowCreate = !databaseExists && vaultEmpty)
        ) {
            is Outcome.Failure -> {
                databaseKey.close()
                return key
            }
            is Outcome.Success -> key.value
        }
        return when (val database = DatabaseOpener.openVerified(context, databaseKey, layout.databaseName)) {
            is Outcome.Failure -> {
                databaseKey.close()
                vaultKey.close()
                database
            }
            is Outcome.Success -> {
                val vault = UnlockedVault(AttachmentVault(layout.vaultDirectory, random), vaultKey)
                val partials = PartialTransfers(layout.partialDirectory, random, TRANSFER_CHUNK_SIZE)
                val storage = UnlockedStorage(database.value, vault, dispatchers, partials)
                Outcome.Success(Open(storage, databaseKey, vaultKey))
            }
        }
    }

    private fun databaseKeyStore() =
        StorageKey(WrappedKeyFile(layout.databaseKeyFile), wrappers.database, DomainLabel.WrapDatabaseKey, random)

    private fun vaultKeyStore() =
        StorageKey(WrappedKeyFile(layout.vaultKeyFile), wrappers.vault, DomainLabel.WrapVaultKey, random)

    /**
     * Order matters: refuse new connections, revoke vault handles, close the database (closing the last connection
     * checkpoints and removes the WAL), and only then zero the key array SQLCipher still references. Keys are zeroed
     * even if a close throws.
     */
    private fun closeQuietly(current: Open) {
        try {
            current.databaseKey.refuse()
            current.storage.vault.revokeAll()
            current.storage.database.close()
        } finally {
            current.databaseKey.close()
            current.vaultKey.close()
        }
    }

    companion object {
        val DEFAULT_LOCK_GRACE: Duration = 2.seconds
        private const val SQL_VARIABLE_CHUNK = 500
        private const val SWEEP_PAGE = 64
        private const val SWEEP_PAGES = 16
        private const val TEMP_NAME_BYTES = 16
        private const val BYTE_MASK = 0xFF
        private val TEMP_SUFFIX = Regex("[a-z0-9]{1,8}")

        /** Plaintext bytes per transfer chunk; must equal TransferCodec.CHUNK_SIZE (checked by feature:chat tests). */
        const val TRANSFER_CHUNK_SIZE = 16_000
    }
}
