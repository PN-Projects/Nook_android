package nook.core.games

import java.io.File
import kotlin.random.Random

/** A test player's view of one game: the log it holds, from which it writes moves as the app does. */
class TestGame(val module: GameModule, val setup: GameSetup, private val random: Random = Random(1)) {
    val log = mutableListOf<LoggedMove>()

    fun replayed(): Replayed = requireNotNull(GameReplay.replay(module, setup, log))

    /** A move by [slot] written on this view: basis and parent from the current replay, a fresh random key. */
    fun write(slot: Int, payload: ByteArray): LoggedMove {
        val now = replayed()
        return LoggedMove(random.nextBytes(KEY), slot, now.count, now.hash, payload).also { log += it }
    }

    companion object {
        const val KEY = 16
    }
}

fun setupOf(first: Int = 0, params: ByteArray = ByteArray(0), game: ByteArray = ByteArray(16) { it.toByte() }) =
    GameSetup(game, first, params)

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/** Everything replay says, as one comparable string (state, hash, accepted keys, refusals in order). */
fun Replayed.fingerprint(): String =
    state.canonical().hex() + "|" + hash.hex() + "|" + accepted.joinToString(",") { it.hex() } + "|" +
        rejected.joinToString(",") { it.key.hex() + ":" + it.error }

/** The shipped deck file, read from core:assets (the same bytes the app bundles). */
object ShippedRatherDeck {
    val text: String by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        File(requireNotNull(dir) { "repository root" }, "core/assets/src/main/assets/${RatherDeck.ASSET}")
            .readText(Charsets.UTF_8)
    }
}
