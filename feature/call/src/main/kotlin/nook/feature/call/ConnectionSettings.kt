package nook.feature.call

import nook.core.common.egress.EgressPolicy
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.rtc.IceConfig
import nook.core.rtc.IceConfigs
import nook.core.rtc.TurnServer
import nook.core.rtc.TurnUri
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity

/**
 * The person's connection choices (UX_SPEC.md section 3.8 "Connection"): an optional TURN server and relay-only
 * mode. Relay-only needs a TURN server, so it cannot be on without one.
 */
data class ConnectionSettings(val turn: TurnServer? = null, val relayOnly: Boolean = false) {
    init {
        require(!relayOnly || turn != null) { "Invariant: relay-only needs a TURN server" }
    }

    override fun toString(): String = "ConnectionSettings(turn=${turn != null}, relayOnly=$relayOnly)"
}

/** Why a TURN entry was refused; shown next to the field. */
enum class TurnProblem { Address, Insecure, Username, Credential }

/**
 * Stores [ConnectionSettings] in the encrypted database's setting table (SQLCipher, ADR-008): the TURN credential
 * is a secret the person typed, so it is encrypted at rest with the rest of the database, never in preferences, and
 * never logged. Keeps the egress policy (FR-SEC-8) in step: the configured TURN host is the only TURN endpoint the
 * policy allows.
 */
class ConnectionSettingsStore(private val session: StorageSession, private val egress: EgressPolicy) {

    /** What is stored. The relay-only flag is kept on its own, so an unreadable TURN entry never clears it. */
    private class Stored(val turn: TurnServer?, val relayOnly: Boolean)

    private suspend fun read(): Outcome<Stored> = session.withStorage { storage ->
        val dao = storage.database.settingDao()
        val uri = dao.get(KEY_TURN_URI)?.let(TurnUri::parse)
        val username = dao.get(KEY_TURN_USERNAME)
        val credential = dao.get(KEY_TURN_CREDENTIAL)
        val turn = if (uri != null && username != null && credential != null) {
            TurnServer(uri, username, credential)
        } else {
            null
        }
        Stored(turn, relayOnly = dao.get(KEY_RELAY_ONLY) == TRUE)
    }.also { loaded -> if (loaded is Outcome.Success) applyEgress(loaded.value.turn) }

    /** The settings as the Connection screen shows them: relay-only shows as on only with a usable TURN server. */
    suspend fun load(): Outcome<ConnectionSettings> =
        read().map { ConnectionSettings(it.turn, relayOnly = it.turn != null && it.relayOnly) }

    /** Validates and saves a TURN server, or removes it when [address] is blank (relay-only then turns off too). */
    suspend fun saveTurn(address: String, username: String, credential: String): Outcome<TurnProblem?> {
        if (address.isBlank()) return clearTurn().map { null }
        val uri = TurnUri.parse(address) ?: return Outcome.Success(TurnProblem.Address)
        // Security (review M4): plain turn: sends the user name, realm and an MD5-keyed integrity tag in clear, so
        // anyone on the path can guess the password offline. Only TLS (turns:) is stored.
        if (!uri.secure) return Outcome.Success(TurnProblem.Insecure)
        if (username.isEmpty() || username.length > TurnServer.MAX_FIELD_LENGTH) {
            return Outcome.Success(TurnProblem.Username)
        }
        if (credential.isEmpty() || credential.length > TurnServer.MAX_FIELD_LENGTH) {
            return Outcome.Success(TurnProblem.Credential)
        }
        // One upsert, one transaction: a crash can never pair an old credential with a new host (security L-7).
        val saved = session.withStorage { storage ->
            storage.database.settingDao().putAll(
                listOf(
                    SettingEntity(KEY_TURN_URI, uri.toUrl()),
                    SettingEntity(KEY_TURN_USERNAME, username),
                    SettingEntity(KEY_TURN_CREDENTIAL, credential),
                ),
            )
        }
        if (saved is Outcome.Success) applyEgress(TurnServer(uri, username, credential))
        return saved.map { null }
    }

    /** The person removed the server: relay-only goes with it, in the same statement. */
    suspend fun clearTurn(): Outcome<Unit> = session.withStorage { storage ->
        storage.database.settingDao().removeAll(
            listOf(KEY_TURN_URI, KEY_TURN_USERNAME, KEY_TURN_CREDENTIAL, KEY_RELAY_ONLY),
        )
    }.also { if (it is Outcome.Success) applyEgress(null) }

    /** Relay-only can only be turned on with a TURN server configured. */
    suspend fun setRelayOnly(on: Boolean): Outcome<Unit> {
        if (on) {
            val current = load()
            if (current is Outcome.Failure) return current
            if ((current as Outcome.Success).value.turn == null) return failure(ErrorCode.NETWORK_EGRESS_DENIED)
        }
        return session.withStorage { storage ->
            val dao = storage.database.settingDao()
            if (on) dao.put(SettingEntity(KEY_RELAY_ONLY, TRUE)) else dao.remove(KEY_RELAY_ONLY)
        }
    }

    /**
     * The ICE configuration for the next call attempt. Fails closed (security H1): settings that cannot be read fail
     * the attempt instead of falling back to STUN, and relay-only without a usable, authorised TURN server fails
     * with NETWORK_EGRESS_DENIED. Relay-only never quietly becomes direct.
     */
    suspend fun iceConfig(): Outcome<IceConfig> {
        val stored = when (val loaded = read()) {
            is Outcome.Failure -> return loaded
            is Outcome.Success -> loaded.value
        }
        val config = IceConfigs.build(egress, stored.turn, stored.relayOnly)
        return if (stored.relayOnly && config.servers.isEmpty()) {
            failure(ErrorCode.NETWORK_EGRESS_DENIED)
        } else {
            Outcome.Success(config)
        }
    }

    private fun applyEgress(turn: TurnServer?) {
        egress.update { current -> IceConfigs.withTurn(current, turn?.uri) }
    }

    private companion object {
        const val KEY_TURN_URI = "connection.turn_uri"
        const val KEY_TURN_USERNAME = "connection.turn_username"
        const val KEY_TURN_CREDENTIAL = "connection.turn_credential"
        const val KEY_RELAY_ONLY = "connection.relay_only"
        const val TRUE = "1"
    }
}
