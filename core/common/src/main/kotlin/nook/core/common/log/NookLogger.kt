package nook.core.common.log

import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import javax.inject.Inject

/**
 * The only logging API in the app (CLAUDE.md rule 2), redacting by construction:
 * - an event (two segments, see [LogEvent]), a tag and every field key are constants checked against strict
 *   patterns; every segment starts with a letter, so no dotted number such as an IP fits;
 * - field values can only be numbers, flags, enum names, error codes or an [AddressKind].
 * There is no free-text value anywhere, so message bodies, secrets, file names and addresses cannot be logged by
 * accident. An identifier that fails its pattern is replaced, never thrown: logging must not crash the app.
 * Release builds bind [NoOpLogger].
 */
interface NookLogger {
    fun isEnabled(level: LogLevel): Boolean

    fun log(level: LogLevel, tag: LogTag, event: LogEvent, fields: List<LogField> = emptyList())
}

enum class LogLevel { Debug, Info, Warn, Error }

/**
 * Event identifier of exactly two segments, `area.event`, such as "session.transition". Pass a constant: the pattern
 * rejects dotted numbers and most host names (three or more labels), but a two-label host would still fit, so a
 * runtime string must never be used as an event. Debug builds only; release logs nothing.
 */
@JvmInline
value class LogEvent private constructor(val name: String) {
    companion object {
        private val PATTERN = Regex("[a-z][a-zA-Z0-9]{0,23}\\.[a-z][a-zA-Z0-9]{0,23}")
        const val INVALID = "invalid.event"

        fun of(name: String): LogEvent = LogEvent(if (PATTERN.matches(name)) name else INVALID)
    }
}

/** Module or component name such as "PeerSession". */
@JvmInline
value class LogTag private constructor(val name: String) {
    companion object {
        private val PATTERN = Regex("[A-Z][A-Za-z0-9]{0,23}")
        const val INVALID = "Invalid"

        fun of(name: String): LogTag = LogTag(if (PATTERN.matches(name)) name else INVALID)
    }
}

/** Coarse class of a network address; the only form in which an address may reach a log or diagnostics. */
enum class AddressKind { None, Ipv4, Ipv6, Hostname, Relay }

sealed interface LogField {
    val key: String

    data class Number(override val key: String, val value: Long) : LogField

    data class Flag(override val key: String, val value: Boolean) : LogField

    data class Name(override val key: String, val value: Enum<*>) : LogField

    data class Code(override val key: String, val value: ErrorCode) : LogField

    data class Address(override val key: String, val value: AddressKind) : LogField

    companion object {
        /** Classifies [raw] immediately; the raw text is never stored. */
        fun address(key: String, raw: String): LogField = Address(key, Redact.addressKind(raw))
    }
}

/** Redaction helpers used wherever network details reach diagnostics or logs. */
object Redact {
    private val ipv4 = Regex("""^\d{1,3}(\.\d{1,3}){3}(:\d+)?$""")

    /** Reduces any address to a coarse class. Never returns any part of the address itself. */
    fun addressKind(raw: String): AddressKind = when {
        raw.isBlank() -> AddressKind.None
        ipv4.matches(raw) -> AddressKind.Ipv4
        raw.count { it == ':' } >= 2 -> AddressKind.Ipv6
        else -> AddressKind.Hostname
    }
}

/** Release logger: drops everything. */
class NoOpLogger @Inject constructor() : NookLogger {
    override fun isEnabled(level: LogLevel): Boolean = false

    override fun log(level: LogLevel, tag: LogTag, event: LogEvent, fields: List<LogField>) = Unit
}

/** Convenience extensions that skip field construction when the level is disabled. */
inline fun NookLogger.debug(tag: LogTag, event: LogEvent, fields: () -> List<LogField> = { emptyList() }) {
    if (isEnabled(LogLevel.Debug)) log(LogLevel.Debug, tag, event, fields())
}

inline fun NookLogger.info(tag: LogTag, event: LogEvent, fields: () -> List<LogField> = { emptyList() }) {
    if (isEnabled(LogLevel.Info)) log(LogLevel.Info, tag, event, fields())
}

fun NookLogger.warn(tag: LogTag, event: LogEvent, error: NookError) {
    if (isEnabled(LogLevel.Warn)) log(LogLevel.Warn, tag, event, listOf(LogField.Code("code", error.code)))
}

fun NookLogger.error(tag: LogTag, event: LogEvent, error: NookError) {
    if (isEnabled(LogLevel.Error)) log(LogLevel.Error, tag, event, listOf(LogField.Code("code", error.code)))
}

private val KEY_PATTERN = Regex("[a-z][a-zA-Z0-9]{0,23}")
private const val INVALID_KEY = "invalidKey"

/** Formats a line for debug sinks. Values are safe by type; keys are checked here. O(number of fields). */
fun formatLogLine(event: LogEvent, fields: List<LogField>): String = buildString {
    append(event.name)
    fields.forEach { field ->
        append(' ').append(if (KEY_PATTERN.matches(field.key)) field.key else INVALID_KEY).append('=')
        when (field) {
            is LogField.Number -> append(field.value)
            is LogField.Flag -> append(field.value)
            is LogField.Name -> append(field.value.name)
            is LogField.Code -> append(field.value.displayCode)
            is LogField.Address -> append(field.value.name)
        }
    }
}
