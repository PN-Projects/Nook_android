package nook.core.crypto.buddy

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.archive.ArchiveCipher
import java.text.Normalizer

/**
 * The stricter passphrase rule of buddy backup (ADR-104 item 2). The blob sits on the partner's phone, held by the one
 * person most likely to guess a chosen passphrase, who may try offline for as long as they like (Argon2id at 64 MiB per
 * guess slows each try, it does not stop a guessable phrase). So a buddy passphrase needs at least [MIN_WORDS] words
 * of at least [MIN_WORD_CHARS] letters or digits, at least [MIN_DISTINCT_WORDS] of them different, on top of the
 * archive's own length rule. This is a floor, not an entropy guarantee: the recovery code (130 random bits) is the
 * recommended choice, and the screen says so.
 *
 * O(n) for n characters, bounded by [ArchiveCipher.MAX_PASSPHRASE_CHARS].
 */
object BuddyPassphrase {
    const val MIN_WORDS = 5
    const val MIN_DISTINCT_WORDS = 4
    const val MIN_WORD_CHARS = 3

    /** True when [text] meets the rule. Nothing is kept. */
    fun strongEnough(text: CharSequence): Boolean {
        if (text.length > ArchiveCipher.MAX_PASSPHRASE_CHARS) return false
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFC).lowercase()
        val words = normalized.split(SEPARATORS).filter { word ->
            word.codePointCount(0, word.length) >= MIN_WORD_CHARS
        }
        return words.size >= MIN_WORDS && words.toHashSet().size >= MIN_DISTINCT_WORDS
    }

    /**
     * The passphrase as Argon2id input ([ArchiveCipher.passphrase]) when it meets the rule;
     * CRYPTO_INVALID_KEY_MATERIAL otherwise. Used only when turning buddy backup on, never when opening one.
     */
    fun derive(text: CharSequence): Outcome<SecretBytes> =
        if (strongEnough(text)) ArchiveCipher.passphrase(text) else failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)

    /** Anything that is not a letter or a digit separates words. */
    private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")
}
