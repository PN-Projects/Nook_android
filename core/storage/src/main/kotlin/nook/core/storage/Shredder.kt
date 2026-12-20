package nook.core.storage

import nook.core.common.platform.SecureRandomSource
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Overwrite-then-delete for files whose keys are already destroyed (INTIMATE_MEDIA_PROTECTION.md leak path 16).
 * Key destruction is what makes content unreadable; the overwrite is defense in depth, because flash wear levelling
 * means an overwrite is not guaranteed to reach the original cells.
 */
internal class Shredder(private val random: SecureRandomSource) {

    /** O(size) time, O(buffer) memory. Throws IOException when the file cannot be overwritten or deleted. */
    fun shred(file: File) {
        // "rw" plus one sync at the end: "rws" would force a synchronous write per buffer.
        RandomAccessFile(file, "rw").use { access ->
            val buffer = ByteArray(BUFFER_SIZE)
            var remaining = access.length()
            access.seek(0)
            while (remaining > 0) {
                random.fill(buffer)
                val chunk = minOf(remaining, buffer.size.toLong()).toInt()
                access.write(buffer, 0, chunk)
                remaining -= chunk
            }
            access.fd.sync()
        }
        if (!file.delete()) throw IOException("delete failed")
    }

    /** Shreds, falling back to a plain delete; true when the file is gone. */
    fun shredQuietly(file: File): Boolean = try {
        shred(file)
        true
    } catch (_: IOException) {
        file.delete() || !file.exists()
    }

    /**
     * Shreds every file below [root] and removes the directories (iterative, so deep trees cannot overflow the
     * stack; symbolic links are deleted, never followed). Returns the number of entries that could not be removed.
     * O(entries + bytes).
     */
    fun shredTree(root: File, keepRoot: Boolean = false): Int {
        if (!root.exists()) return 0
        val directories = ArrayDeque<File>()
        val pending = ArrayDeque<File>().apply { add(root) }
        var failures = 0
        while (pending.isNotEmpty()) {
            val entry = pending.removeLast()
            when {
                isSymbolicLink(entry) -> if (!entry.delete()) failures++
                entry.isDirectory -> {
                    directories.addLast(entry)
                    entry.listFiles().orEmpty().forEach(pending::addLast)
                }
                else -> if (!shredQuietly(entry)) failures++
            }
        }
        // Children were pushed after parents, so deleting in reverse removes leaves first.
        while (directories.isNotEmpty()) {
            val directory = directories.removeLast()
            if (keepRoot && directory == root) continue
            if (!directory.delete()) failures++
        }
        return failures
    }

    private fun isSymbolicLink(file: File): Boolean = java.nio.file.Files.isSymbolicLink(file.toPath())

    companion object {
        const val BUFFER_SIZE = 64 * 1024
    }
}
