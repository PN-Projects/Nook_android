package nook.core.history

/**
 * "Cancel restore" was asked for and the engine has not yet confirmed it (ADR-103 amendment, security review H2). Kept
 * where a locked Nook can write it, because the notice's Cancel is pressed while storage is closed: until the engine
 * ends the restore at the next unlock, it sends nothing but Cancel and starts no round (fail closed). One switch with
 * no content.
 */
interface RestoreCancelRequest {
    fun requested(): Boolean

    /** Written before this returns, so a process that dies at once still honours it. */
    fun request()

    fun clear()
}

/** In memory only: tests, and a process that never shows the notice. */
class MemoryRestoreCancelRequest : RestoreCancelRequest {
    @Volatile
    private var on = false

    override fun requested(): Boolean = on

    override fun request() {
        on = true
    }

    override fun clear() {
        on = false
    }
}
