package nook.app

/** Debug builds keep the platform crash output for developers; release replaces it (see the release source set). */
internal object CrashPolicy {
    fun install() = Unit
}
