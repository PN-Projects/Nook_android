package nook.core.common.error

/**
 * A typed error value that crosses module boundaries instead of an exception.
 *
 * Privacy rule: an error never carries content, secrets, file names or addresses. [context] accepts only
 * [SafeValue]s, and [toString] never includes the [cause] message (exception messages from libraries can contain
 * paths or hosts). The cause is kept only for debugging in debug builds and is never persisted.
 */
class NookError(
    val code: ErrorCode,
    val context: SafeContext = SafeContext.EMPTY,
    val cause: Throwable? = null,
) {
    val family: ErrorFamily get() = code.family
    val retryable: Boolean get() = code.retryable

    override fun equals(other: Any?): Boolean =
        other is NookError && other.code == code && other.context == context

    override fun hashCode(): Int = 31 * code.hashCode() + context.hashCode()

    override fun toString(): String = "NookError(${code.name} ${code.displayCode}$context)"
}

/** Values that are safe to attach to errors and log lines: numbers, flags and enum names, never free text. */
sealed interface SafeValue {
    data class IntValue(val value: Long) : SafeValue {
        override fun toString(): String = value.toString()
    }

    data class BoolValue(val value: Boolean) : SafeValue {
        override fun toString(): String = value.toString()
    }

    data class EnumValue(val name: String) : SafeValue {
        override fun toString(): String = name
    }

    data class Code(val code: ErrorCode) : SafeValue {
        override fun toString(): String = code.displayCode
    }
}

/** An immutable, ordered set of safe key-value pairs. Keys are compile-time identifiers chosen by developers. */
class SafeContext private constructor(private val entries: List<Pair<String, SafeValue>>) {

    operator fun get(key: String): SafeValue? = entries.firstOrNull { it.first == key }?.second

    val size: Int get() = entries.size

    override fun equals(other: Any?): Boolean = other is SafeContext && other.entries == entries

    override fun hashCode(): Int = entries.hashCode()

    override fun toString(): String =
        if (entries.isEmpty()) "" else entries.joinToString(prefix = " {", postfix = "}") { "${it.first}=${it.second}" }

    class Builder {
        private val entries = ArrayList<Pair<String, SafeValue>>(MAX_ENTRIES)

        fun int(key: String, value: Long) = put(key, SafeValue.IntValue(value))

        fun int(key: String, value: Int) = put(key, SafeValue.IntValue(value.toLong()))

        fun bool(key: String, value: Boolean) = put(key, SafeValue.BoolValue(value))

        fun enum(key: String, value: Enum<*>) = put(key, SafeValue.EnumValue(value.name))

        fun code(key: String, value: ErrorCode) = put(key, SafeValue.Code(value))

        private fun put(key: String, value: SafeValue): Builder {
            require(KEY_PATTERN.matches(key)) { "Invariant: safe context keys are short identifiers" }
            // Bounded by construction: extra entries are dropped rather than growing without limit.
            if (entries.size < MAX_ENTRIES) entries += key to value
            return this
        }

        fun build(): SafeContext = if (entries.isEmpty()) EMPTY else SafeContext(entries.toList())
    }

    companion object {
        const val MAX_ENTRIES = 8
        private val KEY_PATTERN = Regex("[a-zA-Z][a-zA-Z0-9_]{0,31}")
        val EMPTY = SafeContext(emptyList())
    }
}

/** Builds a [SafeContext] with a small DSL: `safeContext { int("attempt", 3) }`. */
inline fun safeContext(block: SafeContext.Builder.() -> Unit): SafeContext = SafeContext.Builder().apply(block).build()

/** Convenience constructor: `ErrorCode.STORAGE_IO.toError(cause = e)`. */
fun ErrorCode.toError(context: SafeContext = SafeContext.EMPTY, cause: Throwable? = null): NookError =
    NookError(this, context, cause)
