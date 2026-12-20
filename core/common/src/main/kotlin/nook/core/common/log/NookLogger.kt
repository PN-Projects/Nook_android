package nook.core.common.log

import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import javax.inject.Inject

/**
 * The only logging API in the app (CLAUDE.md rule 2). It is redacting by construction: a log line is an event name
 * (a developer-chosen constant such as "session.transition") plus typed [LogField]s that can only hold numbers, flags,
 * enum names, error codes and pre-redacted address classes. There is no free-text field, so message bodies, secrets,
 * file names and addresses cannot be logged by accident. Release builds bind [NoOpLogger].
 */
interface NookLogger {
    fun isEnabled(level: LogLevel): Boolean

    fun log(level: LogLevel, tag: LogTag, event: String, fields: List<LogField> = emptyList())
}

enum class LogLevel { Debug, Info, Warn, Error }

/** Module or component name, for example LogTag("PeerSession"). */
@JvmInline
value class LogTag(val name: String)

sealed interface LogField {
    val key: String

    data class Number(override val key: String, val value: Long) : LogField

    data class Flag(override val key: String, val value: Boolean) : LogField

    data class Name(override val key: String, val value: Enum<*>) : LogField

    data class Code(override val key: String, val value: ErrorCode) : LogField

    /** An address reduced to its class only ("ipv4", "ipv6", "hostname", "relay"); see [Redact.addressClass]. */
    data class AddressClass(override val key: String, val value: String) : LogField
}

/** Redaction helpers used wherever network details reach diagnostics or logs. */
object Redact {
    private val ipv4 = Regex("""^\d{1,3}(\.\d{1,3}){3}(:\d+)?$""")

    /** Reduces any address to a coarse class. Never returns any part of the address itself. */
    fun addressClass(raw: String): String = when {
        raw.isBlank() -> "none"
        ipv4.matches(raw) -> "ipv4"
        raw.contains(':') && raw.count { it == ':' } >= 2 -> "ipv6"
        else -> "hostname"
    }
}

/** Release logger: drops everything. */
class NoOpLogger @Inject constructor() : NookLogger {
    override fun isEnabled(level: LogLevel): Boolean = false

    override fun log(level: LogLevel, tag: LogTag, event: String, fields: List<LogField>) = Unit
}

/** Convenience extensions that skip field construction when the level is disabled. */
inline fun NookLogger.debug(tag: LogTag, event: String, fields: () -> List<LogField> = { emptyList() }) {
    if (isEnabled(LogLevel.Debug)) log(LogLevel.Debug, tag, event, fields())
}

inline fun NookLogger.info(tag: LogTag, event: String, fields: () -> List<LogField> = { emptyList() }) {
    if (isEnabled(LogLevel.Info)) log(LogLevel.Info, tag, event, fields())
}

fun NookLogger.warn(tag: LogTag, event: String, error: NookError) {
    if (isEnabled(LogLevel.Warn)) log(LogLevel.Warn, tag, event, listOf(LogField.Code("code", error.code)))
}

fun NookLogger.error(tag: LogTag, event: String, error: NookError) {
    if (isEnabled(LogLevel.Error)) log(LogLevel.Error, tag, event, listOf(LogField.Code("code", error.code)))
}

/** Formats a line for debug sinks. Field values are already safe by type. */
fun formatLogLine(event: String, fields: List<LogField>): String = buildString {
    append(event)
    fields.forEach { field ->
        append(' ').append(field.key).append('=')
        when (field) {
            is LogField.Number -> append(field.value)
            is LogField.Flag -> append(field.value)
            is LogField.Name -> append(field.value.name)
            is LogField.Code -> append(field.value.displayCode)
            is LogField.AddressClass -> append(field.value)
        }
    }
}
